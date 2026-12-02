package com.example.haptivoice.utils

import com.example.haptivoice.model.GestureTemplate
import com.example.haptivoice.model.Hand
import com.example.haptivoice.model.NormalizedFrame
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Mantiene las clases utilizadas por RecognitionPanel.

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
// CLASIFICADOR DINÁMICO DE UNA MANO
// =====================================================

class DynamicGestureClassifier(
    templates: List<GestureTemplate>,
    private val hand: Hand,
    private val maxDistance: Float = 0.56f,
    private val minMargin: Float = 0.030f
) {

    private val usable = templates.filter { template ->

        template.kind == MotionSignature.KIND &&
                template.featureSet == MotionSignature.FEATURE_SET &&
                !template.isRest &&
                template.hands == listOf(hand) &&
                template.repetitions.isNotEmpty() &&
                template.repetitions.all { rep ->

                    rep.size == MotionSignature.VECTOR_SIZE &&
                            rep.all { it.isFinite() }
                }
    }

    // Calcular los límites una sola vez por clasificador.

    private val limits = usable.associateWith { template ->

        ImuMotionMatch.adaptiveLimit(
            template.repetitions,
            maxAllowed = maxDistance,
            distance = ImuMotionMatch::distance
        )
    }

    val templateCount: Int
        get() = usable.size

    fun classify(
        window: MotionWindow
    ): DynamicClassification {

        if (usable.isEmpty()) {
            return DynamicClassification.NoTemplates
        }

        if (window.hand != hand) {
            return DynamicClassification.Unrecognized(null)
        }

        val current = MotionSignature.encode(window)

        if (
            current.size != MotionSignature.VECTOR_SIZE ||
            current.any { !it.isFinite() }
        ) {
            return DynamicClassification.Unrecognized(null)
        }

        val ranked = usable.map { template ->

            MotionCandidate(
                template = template,

                distance = ImuMotionMatch.bestTwoAverage(
                    current,
                    template.repetitions,
                    ImuMotionMatch::distance
                ),

                limit = limits.getValue(template)
            )
        }

        return ImuMotionMatch.decide(
            ranked,
            minMargin
        )
    }

    // Compatibilidad con el motor antiguo.

    companion object {

        fun handFor(
            templates: List<GestureTemplate>,
            connected: Set<Hand>
        ): Hand? {

            val counts = templates
                .filter {

                    it.kind == MotionSignature.KIND &&
                            it.featureSet ==
                            MotionSignature.FEATURE_SET &&
                            !it.isRest &&
                            it.hands.size == 1
                }
                .groupingBy {
                    it.hands.first()
                }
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
// MOTOR ANTIGUO, CONSERVADO POR COMPATIBILIDAD
// =====================================================

class DynamicRecognitionEngine(
    templates: List<GestureTemplate>,
    hand: Hand
) {

    private val segmenter =
        MotionWindowSegmenter(hand)

    private val classifier =
        DynamicGestureClassifier(templates, hand)

    private var lastRecognizedAt = Long.MIN_VALUE

    fun process(
        frame: NormalizedFrame
    ): DynamicRecognitionEvent? {

        val window =
            segmenter.process(frame) ?: return null

        val at =
            window.points.lastOrNull()?.timeMillis
                ?: return null

        val result = classifier.classify(window)

        if (result is DynamicClassification.Recognized) {

            if (
                lastRecognizedAt != Long.MIN_VALUE &&
                at - lastRecognizedAt in 0L until 1300L
            ) {
                return null
            }

            lastRecognizedAt = at
        }

        return DynamicRecognitionEvent(result, at)
    }
}

// =====================================================
// CANDIDATO DE RECONOCIMIENTO
// =====================================================

internal data class MotionCandidate(
    val template: GestureTemplate,
    val distance: Float,
    val limit: Float
)

// =====================================================
// COMPARACIÓN MPU6050 DE SEIS CANALES
// =====================================================

internal object ImuMotionMatch {

    private const val N = MotionSignature.POINT_COUNT
    private const val C = MotionSignature.CHANNEL_COUNT
    private const val RADIUS = 4

    // Utilizar las dos repeticiones más cercanas.

    fun bestTwoAverage(
        current: List<Float>,
        repetitions: List<List<Float>>,
        distance: (
            List<Float>,
            List<Float>
        ) -> Float
    ): Float {

        val sorted = repetitions
            .map { distance(current, it) }
            .filter { it.isFinite() }
            .sorted()
            .take(2)

        return if (sorted.isEmpty()) {
            Float.POSITIVE_INFINITY
        } else {
            sorted.average().toFloat()
        }
    }

    // =================================================
    // LÍMITE ADAPTATIVO SEGÚN CADA SEÑA
    // =================================================

    fun adaptiveLimit(
        reps: List<List<Float>>,
        maxAllowed: Float,
        distance: (
            List<Float>,
            List<Float>
        ) -> Float
    ): Float {

        val allowed =
            maxAllowed.coerceIn(0.20f, 0.70f)

        if (reps.size < 3) {
            return min(allowed, 0.43f)
        }

        // Para cada repetición, buscar su grabación
        // más parecida de esa misma seña.

        val nearest = reps.indices
            .map { i ->

                reps.indices
                    .filter { it != i }
                    .minOf { j ->
                        distance(reps[i], reps[j])
                    }
            }
            .filter { it.isFinite() }
            .sorted()

        if (nearest.isEmpty()) {
            return min(allowed, 0.43f)
        }

        val middle =
            nearest[nearest.size / 2]

        val estimated =
            (0.24f + 1.60f * middle)
                .coerceIn(0.36f, 0.56f)

        return min(allowed, estimated)
    }

    // =================================================
    // DECIDIR SI SE RECONOCE O SE RECHAZA
    // =================================================

    fun decide(
        candidates: List<MotionCandidate>,
        minMargin: Float
    ): DynamicClassification {

        // Evita que dos plantillas de la misma glosa
        // compitan entre sí.

        val ranked = candidates
            .filter { it.distance.isFinite() }
            .groupBy {
                it.template.glosa.trim().lowercase()
            }
            .values
            .map { group ->
                group.minByOrNull { it.distance }!!
            }
            .sortedBy { it.distance }

        if (ranked.isEmpty()) {
            return DynamicClassification.Unrecognized(null)
        }

        val best = ranked[0]
        val second = ranked.getOrNull(1)

        // Si la mejor seña supera su propio límite,
        // se rechaza.

        if (best.distance > best.limit) {

            return DynamicClassification.Unrecognized(
                best.distance
            )
        }

        val margin =
            if (second != null) {
                second.distance - best.distance
            } else {
                Float.MAX_VALUE
            }

        // Si la segunda palabra está muy cerca,
        // preferimos no decir una palabra equivocada.

        val requiredMargin =
            if (second != null) {
                max(
                    minMargin,
                    0.24f * second.distance
                )
            } else {
                0f
            }

        if (
            second != null &&
            margin < requiredMargin
        ) {

            return DynamicClassification.Unrecognized(
                bestDistance = best.distance,

                ambiguousWith = listOf(
                    best.template.glosa,
                    second.template.glosa
                )
            )
        }

        return DynamicClassification.Recognized(
            template = best.template,
            distance = best.distance,
            margin = margin
        )
    }

    // =================================================
    // DISTANCIA DE MOVIMIENTO
    // =================================================

    fun distance(
        a: List<Float>,
        b: List<Float>
    ): Float {

        if (
            a.size != MotionSignature.VECTOR_SIZE ||
            b.size != MotionSignature.VECTOR_SIZE
        ) {
            return Float.POSITIVE_INFINITY
        }

        // 1. Comparación temporal DTW.
        val dtw = dtwDistance(a, b)

        // 2. Comparación directa de cada instante.
        var aligned = 0f

        for (i in 0 until N) {

            for (axis in 0 until C) {

                aligned +=
                    channelWeight(axis) *
                            abs(
                                a[i * C + axis] -
                                        b[i * C + axis]
                            )
            }
        }

        aligned /= N

        // 3. Forma angular acumulada.
        // Es una integral en tiempo normalizado,
        // no una estimación de grados absolutos.

        var shape = 0f

        for (axis in 0..2) {

            var runningA = 0f
            var runningB = 0f

            for (i in 0 until N) {

                runningA +=
                    a[i * C + axis] / N

                runningB +=
                    b[i * C + axis] / N

                shape +=
                    abs(runningA - runningB) / (N * 3)
            }
        }

        // 4. Energía por eje de movimiento.

        var energy = 0f

        for (axis in 0 until C) {

            var sumA = 0f
            var sumB = 0f

            for (i in 0 until N) {

                val va = a[i * C + axis]
                val vb = b[i * C + axis]

                sumA += va * va
                sumB += vb * vb
            }

            energy +=
                abs(
                    sqrt(sumA / N) -
                            sqrt(sumB / N)
                ) / C
        }

        // 5. Cambios de dirección.
        // Ahora son una penalización gradual.

        val reversalsDifference =
            abs(reversals(a) - reversals(b))

        val reversalPenalty =
            0.022f * min(reversalsDifference, 4)

        return 0.50f * dtw +
                0.30f * aligned +
                0.12f * shape +
                0.08f * energy +
                reversalPenalty
    }

    // 60 % de peso total al giroscopio
    // y 40 % al acelerómetro.

    private fun channelWeight(
        channel: Int
    ): Float {

        return if (channel < 3) {
            0.20f
        } else {
            0.13333334f
        }
    }

    // =================================================
    // DTW CON RESTRICCIÓN TEMPORAL
    // =================================================

    private fun dtwDistance(
        a: List<Float>,
        b: List<Float>
    ): Float {

        var previous =
            FloatArray(N + 1) {
                Float.POSITIVE_INFINITY
            }

        var previousSteps =
            IntArray(N + 1)

        previous[0] = 0f

        for (i in 1..N) {

            val current =
                FloatArray(N + 1) {
                    Float.POSITIVE_INFINITY
                }

            val currentSteps =
                IntArray(N + 1)

            for (
            j in max(1, i - RADIUS)..
                    min(N, i + RADIUS)
            ) {

                var local = 0f

                for (channel in 0 until C) {

                    local +=
                        channelWeight(channel) *
                                abs(
                                    a[(i - 1) * C + channel] -
                                            b[(j - 1) * C + channel]
                                )
                }

                var bestCost =
                    previous[j - 1]

                var bestSteps =
                    previousSteps[j - 1]

                if (previous[j] < bestCost) {

                    bestCost = previous[j]
                    bestSteps = previousSteps[j]
                }

                if (current[j - 1] < bestCost) {

                    bestCost = current[j - 1]
                    bestSteps = currentSteps[j - 1]
                }

                if (bestCost.isFinite()) {

                    current[j] = bestCost + local
                    currentSteps[j] = bestSteps + 1
                }
            }

            previous = current
            previousSteps = currentSteps
        }

        return if (previousSteps[N] == 0) {

            Float.POSITIVE_INFINITY

        } else {

            previous[N] / previousSteps[N]
        }
    }

    // =================================================
    // INVERSIONES DEL GIRO
    // =================================================

    private fun reversals(
        vector: List<Float>
    ): Int {

        val dominant =
            (0..2).maxByOrNull { axis ->

                (0 until N).sumOf { i ->
                    abs(
                        vector[i * C + axis]
                    ).toDouble()
                }

            } ?: 0

        var sign = 0
        var changes = 0

        for (i in 0 until N) {

            val value =
                vector[i * C + dominant]

            // Ignorar giros demasiado pequeños.
            if (abs(value) < 0.12f) {
                continue
            }

            val current =
                if (value > 0f) 1 else -1

            if (sign != 0 && sign != current) {
                changes++
            }

            sign = current
        }

        return changes
    }
}