
package com.example.haptivoice.utils

import com.example.haptivoice.model.GestureTemplate
import com.example.haptivoice.model.Hand
import com.example.haptivoice.model.NormalizedFrame
import kotlin.math.abs

// =====================================================
// RESULTADOS DEL RECONOCIMIENTO DINÁMICO
// =====================================================

sealed class DynamicClassification {

    data class Recognized(
        val template: GestureTemplate,
        val distance: Float,
        val margin: Float
    ) : DynamicClassification()

    data class Unrecognized(
        val bestDistance: Float?,
        val ambiguousWith: List<String> = emptyList()
    ) : DynamicClassification()

    data object NoTemplates : DynamicClassification()
}

data class DynamicRecognitionEvent(
    val classification: DynamicClassification,
    val capturedAtMillis: Long
)

// =====================================================
// CLASIFICADOR DE TRAYECTORIAS
// =====================================================

class DynamicGestureClassifier(
    templates: List<GestureTemplate>,
    private val hand: Hand,
    private val maxDistance: Float = 0.70f,
    private val minMargin: Float = 0.04f
) {

    // Solo aceptamos plantillas dinámicas compatibles.
    private val usable = templates.filter { template ->

        template.kind == MotionSignature.KIND &&
                template.featureSet == MotionSignature.FEATURE_SET &&
                !template.isRest &&
                template.hands == listOf(hand) &&
                template.repetitions.isNotEmpty() &&
                template.repetitions.all { repetition ->

                    repetition.size == MotionSignature.VECTOR_SIZE &&
                            repetition.all { it.isFinite() }
                }
    }

    val templateCount: Int
        get() = usable.size

    fun classify(window: MotionWindow): DynamicClassification {

        if (usable.isEmpty()) {
            return DynamicClassification.NoTemplates
        }

        if (window.hand != hand) {
            return DynamicClassification.Unrecognized(null)
        }

        // Transformar el movimiento en 24 puntos
        // con seis características por punto.
        val current = MotionSignature.encode(window)

        if (
            current.size != MotionSignature.VECTOR_SIZE ||
            current.any { !it.isFinite() }
        ) {
            return DynamicClassification.Unrecognized(null)
        }

        // Comparar con las repeticiones de cada palabra.
        // Usamos las dos más cercanas para evitar
        // depender de una sola grabación.
        val ranked = usable.map { template ->

            val closest = template.repetitions
                .map { recorded ->
                    dtwDistance(current, recorded)
                }
                .sorted()
                .take(2)

            template to closest.average().toFloat()

        }.sortedBy { it.second }

        val (best, distance) = ranked.first()

        // Cuanto menor es la distancia, mayor es
        // el parecido entre las trayectorias.
        if (distance > maxDistance) {
            return DynamicClassification.Unrecognized(distance)
        }

        // Evitar confundir un vaivén con un
        // movimiento de una sola dirección.
        val observedReversals = directionChanges(current)

        val trainedReversals = best.repetitions
            .map { directionChanges(it) }
            .sorted()[best.repetitions.size / 2]

        if (
            abs(observedReversals - trainedReversals) > 1
        ) {
            return DynamicClassification.Unrecognized(distance)
        }

        val second = ranked.getOrNull(1)

        // Si dos palabras son demasiado parecidas,
        // no pronunciamos ninguna.
        if (
            second != null &&
            second.second - distance < minMargin
        ) {
            return DynamicClassification.Unrecognized(
                bestDistance = distance,
                ambiguousWith = listOf(
                    best.glosa,
                    second.first.glosa
                )
            )
        }

        return DynamicClassification.Recognized(
            template = best,
            distance = distance,
            margin =
                (second?.second ?: Float.MAX_VALUE) - distance
        )
    }

    // =====================================================
    // DISTANCIA TEMPORAL DTW
    // =====================================================

    private fun dtwDistance(
        a: List<Float>,
        b: List<Float>
    ): Float {

        val n = MotionSignature.POINT_COUNT
        val channels = MotionSignature.CHANNEL_COUNT

        // Permitir pequeñas variaciones temporales.
        val radius = 4

        var previousCost = FloatArray(n + 1) {
            Float.POSITIVE_INFINITY
        }

        var previousSteps = IntArray(n + 1)

        previousCost[0] = 0f

        for (i in 1..n) {

            val currentCost = FloatArray(n + 1) {
                Float.POSITIVE_INFINITY
            }

            val currentSteps = IntArray(n + 1)

            val start = maxOf(1, i - radius)
            val end = minOf(n, i + radius)

            for (j in start..end) {

                var local = 0f

                val offsetA = (i - 1) * channels
                val offsetB = (j - 1) * channels

                for (channel in 0 until channels) {

                    // Dar mayor peso al giroscopio.
                    val weight =
                        if (channel < 3) {
                            0.25f
                        } else {
                            0.0833333f
                        }

                    local += weight * abs(
                        a[offsetA + channel] -
                                b[offsetB + channel]
                    )
                }

                var bestCost = previousCost[j - 1]
                var bestSteps = previousSteps[j - 1]

                if (previousCost[j] < bestCost) {
                    bestCost = previousCost[j]
                    bestSteps = previousSteps[j]
                }

                if (currentCost[j - 1] < bestCost) {
                    bestCost = currentCost[j - 1]
                    bestSteps = currentSteps[j - 1]
                }

                if (bestCost.isFinite()) {
                    currentCost[j] = bestCost + local
                    currentSteps[j] = bestSteps + 1
                }
            }

            previousCost = currentCost
            previousSteps = currentSteps
        }

        val steps = previousSteps[n]

        if (steps == 0) {
            return Float.POSITIVE_INFINITY
        }

        // Combinar DTW con una comparación de
        // los puntos correspondientes, para que
        // no se fuercen coincidencias incorrectas.
        var alignedCost = 0f

        for (point in 0 until n) {

            val offset = point * channels

            for (channel in 0 until channels) {

                val weight =
                    if (channel < 3) {
                        0.25f
                    } else {
                        0.0833333f
                    }

                alignedCost += weight * abs(
                    a[offset + channel] -
                            b[offset + channel]
                )
            }
        }

        alignedCost /= n

        val warpedCost = previousCost[n] / steps

        return 0.55f * warpedCost +
                0.45f * alignedCost
    }

    // =====================================================
    // CAMBIOS DE DIRECCIÓN
    // =====================================================

    private fun directionChanges(
        vector: List<Float>
    ): Int {

        val channels = MotionSignature.CHANNEL_COUNT

        // Buscar el eje con mayor actividad angular.
        val strongestAxis = (0..2).maxByOrNull { axis ->

            (0 until MotionSignature.POINT_COUNT).sumOf { i ->
                abs(vector[i * channels + axis]).toDouble()
            }

        } ?: 0

        var previousSign = 0
        var changes = 0

        for (i in 0 until MotionSignature.POINT_COUNT) {

            val value =
                vector[i * channels + strongestAxis]

            // Ignorar variaciones pequeñas.
            if (abs(value) < 0.10f) {
                continue
            }

            val sign = if (value > 0f) 1 else -1

            if (
                previousSign != 0 &&
                sign != previousSign
            ) {
                changes++
            }

            previousSign = sign
        }

        return changes
    }

    companion object {

        // Elegir una mano que tenga gestos dinámicos
        // grabados y esté conectada.
        fun handFor(
            templates: List<GestureTemplate>,
            connected: Set<Hand>
        ): Hand? {

            val counts = templates
                .filter {
                    it.kind == MotionSignature.KIND &&
                            it.featureSet == MotionSignature.FEATURE_SET &&
                            !it.isRest &&
                            it.hands.size == 1
                }
                .groupingBy { it.hands.first() }
                .eachCount()

            return counts
                .filterKeys { it in connected }
                .maxByOrNull { it.value }
                ?.key
                ?: counts.maxByOrNull { it.value }?.key
        }
    }
}

// =====================================================
// MOTOR DE RECONOCIMIENTO DINÁMICO
// =====================================================

class DynamicRecognitionEngine(
    templates: List<GestureTemplate>,
    hand: Hand
) {

    private val segmenter = MotionWindowSegmenter(hand)

    private val classifier = DynamicGestureClassifier(
        templates = templates,
        hand = hand
    )

    private var lastRecognizedAt = Long.MIN_VALUE

    fun process(
        frame: NormalizedFrame
    ): DynamicRecognitionEvent? {

        val window =
            segmenter.process(frame) ?: return null

        val captureTime =
            window.points.lastOrNull()?.timeMillis
                ?: return null

        val result = classifier.classify(window)

        // Evitar repetir la misma palabra varias veces
        // en un intervalo demasiado corto.
        if (result is DynamicClassification.Recognized) {

            if (
                lastRecognizedAt != Long.MIN_VALUE &&
                captureTime - lastRecognizedAt in 0 until 1300L
            ) {
                return null
            }

            lastRecognizedAt = captureTime
        }

        return DynamicRecognitionEvent(
            classification = result,
            capturedAtMillis = captureTime
        )
    }
}
