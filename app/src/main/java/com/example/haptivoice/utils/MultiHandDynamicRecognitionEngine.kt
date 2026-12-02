package com.example.haptivoice.utils

import com.example.haptivoice.model.GestureTemplate
import com.example.haptivoice.model.Hand
import com.example.haptivoice.model.NormalizedFrame

/**
 * Reconocimiento dinámico:
 * - Mano izquierda
 * - Mano derecha
 * - Ambas manos
 *
 * Utiliza exclusivamente MPU6050.
 */
class MultiHandDynamicRecognitionEngine(
    templates: List<GestureTemplate>,
    connectedHands: Set<Hand>
) {

    private val detectors =
        connectedHands.associateWith { hand ->
            MotionWindowSegmenter(hand)
        }

    private val singles =
        connectedHands.associateWith { hand ->

            DynamicGestureClassifier(
                templates = templates,
                hand = hand
            )
        }

    private val pairs =
        DualDynamicGestureClassifier(templates)

    private val pending =
        mutableMapOf<Hand, MotionWindow>()

    private val lastRecognizedAt =
        mutableMapOf<String, Long>()

    fun process(
        frame: NormalizedFrame
    ): DynamicRecognitionEvent? {

        val detector =
            detectors[frame.hand] ?: return null

        val now = frame.receivedAtMillis

        detector.process(frame)?.let { finished ->
            pending[frame.hand] = finished
        }

        // =============================================
        // COMPROBAR MOVIMIENTO DE AMBAS MANOS
        // =============================================

        val left = pending[Hand.LEFT]
        val right = pending[Hand.RIGHT]

        if (
            pairs.templateCount > 0 &&
            left != null &&
            right != null &&
            MotionPairing.simultaneous(left, right)
        ) {

            pending.remove(Hand.LEFT)
            pending.remove(Hand.RIGHT)

            val at = maxOf(
                left.points.last().timeMillis,
                right.points.last().timeMillis
            )

            val pairResult =
                pairs.classify(left, right)

            // Una seña bimanual reconocida tiene
            // prioridad sobre las individuales.

            if (
                pairResult is
                        DynamicClassification.Recognized
            ) {
                return emit(pairResult, at)
            }

            // Si el gesto se parece mucho a una seña
            // bimanual, no convertirlo automáticamente
            // en otra seña individual.

            val canTrySingles =
                pairResult is
                        DynamicClassification.Unrecognized &&
                        pairResult.ambiguousWith.isEmpty() &&
                        (
                                pairResult.bestDistance == null ||
                                        pairResult.bestDistance > 0.50f
                                )

            if (!canTrySingles) {
                return emit(pairResult, at)
            }

            // Si ninguna seña de ambas manos coincide,
            // comprobar si era una seña individual.

            val independent = listOfNotNull(

                singles[Hand.LEFT]
                    ?.takeIf {
                        it.templateCount > 0
                    }
                    ?.classify(left),

                singles[Hand.RIGHT]
                    ?.takeIf {
                        it.templateCount > 0
                    }
                    ?.classify(right)
            )

            val recognized = independent
                .filterIsInstance<
                        DynamicClassification.Recognized
                        >()
                .minByOrNull {
                    it.distance
                }

            return emit(
                recognized ?: pairResult,
                at
            )
        }

        // =============================================
        // RECONOCIMIENTO INDIVIDUAL
        // =============================================

        // Si hay señas bimanuales, esperar un poco
        // por la posible segunda mano.
        //
        // Antes: 950 ms.
        // Ahora: 400 ms.
        //
        // Si no existen señas bimanuales,
        // procesar inmediatamente.

        val waitMillis =
            if (pairs.templateCount > 0) {
                400L
            } else {
                0L
            }

        val eligible = pending.entries
            .filter { (_, window) ->

                now -
                        window.points.last().timeMillis >=
                        waitMillis
            }
            .sortedBy {
                it.value.points.last().timeMillis
            }

        for ((hand, window) in eligible) {

            pending.remove(hand)

            val classifier =
                singles[hand] ?: continue

            if (classifier.templateCount == 0) {
                continue
            }

            val result =
                classifier.classify(window)

            val event = emit(
                result,
                window.points.last().timeMillis
            )

            if (event != null) {
                return event
            }
        }

        // Eliminar capturas demasiado antiguas.

        pending.entries.removeAll { (_, window) ->

            now -
                    window.points.last().timeMillis > 1400L
        }

        return null
    }

    // =============================================
    // EMITIR RESULTADO
    // =============================================

    private fun emit(
        result: DynamicClassification,
        at: Long
    ): DynamicRecognitionEvent? {

        if (
            result is DynamicClassification.NoTemplates
        ) {
            return null
        }

        if (
            result is DynamicClassification.Recognized
        ) {

            val key =
                result.template.glosa
                    .trim()
                    .lowercase()

            val last =
                lastRecognizedAt[key]

            // No pronunciar la misma palabra
            // repetidamente en un intervalo corto.

            if (
                last != null &&
                at - last in 0L until 1300L
            ) {
                return null
            }

            lastRecognizedAt[key] = at
        }

        return DynamicRecognitionEvent(
            classification = result,
            capturedAtMillis = at
        )
    }
}

// =====================================================
// CLASIFICADOR DE SEÑAS CON DOS MANOS
// =====================================================

private class DualDynamicGestureClassifier(
    templates: List<GestureTemplate>
) {

    private val usable =
        templates.filter { template ->

            template.kind == MotionSignature.KIND &&
                    template.featureSet ==
                    MotionSignature.DUAL_FEATURE_SET &&
                    !template.isRest &&
                    template.hands ==
                    listOf(Hand.LEFT, Hand.RIGHT) &&
                    template.repetitions.isNotEmpty() &&
                    template.repetitions.all { rep ->

                        rep.size ==
                                MotionSignature.DUAL_VECTOR_SIZE &&
                                rep.all { it.isFinite() }
                    }
        }

    // Calcular tolerancia por cada seña bimanual.

    private val limits =
        usable.associateWith { template ->

            ImuMotionMatch.adaptiveLimit(
                template.repetitions,
                maxAllowed = 0.56f,
                distance = ::dualDistance
            )
        }

    val templateCount: Int
        get() = usable.size

    fun classify(
        left: MotionWindow,
        right: MotionWindow
    ): DynamicClassification {

        if (usable.isEmpty()) {
            return DynamicClassification.NoTemplates
        }

        val l = MotionSignature.encode(left)
        val r = MotionSignature.encode(right)

        if (
            l.size != MotionSignature.VECTOR_SIZE ||
            r.size != MotionSignature.VECTOR_SIZE
        ) {
            return DynamicClassification.Unrecognized(null)
        }

        // Siempre izquierda seguida de derecha.

        val current = l + r

        val candidates = usable.map { template ->

            MotionCandidate(
                template = template,

                distance =
                    ImuMotionMatch.bestTwoAverage(
                        current,
                        template.repetitions,
                        ::dualDistance
                    ),

                limit = limits.getValue(template)
            )
        }

        return ImuMotionMatch.decide(
            candidates,
            minMargin = 0.030f
        )
    }

    // =============================================
    // COMPARACIÓN DE AMBAS MANOS
    // =============================================

    private fun dualDistance(
        a: List<Float>,
        b: List<Float>
    ): Float {

        if (
            a.size != MotionSignature.DUAL_VECTOR_SIZE ||
            b.size != MotionSignature.DUAL_VECTOR_SIZE
        ) {
            return Float.POSITIVE_INFINITY
        }

        val cutoff =
            MotionSignature.VECTOR_SIZE

        val left = ImuMotionMatch.distance(
            a.subList(0, cutoff),
            b.subList(0, cutoff)
        )

        val right = ImuMotionMatch.distance(
            a.subList(
                cutoff,
                MotionSignature.DUAL_VECTOR_SIZE
            ),
            b.subList(
                cutoff,
                MotionSignature.DUAL_VECTOR_SIZE
            )
        )

        // Ambas manos deben coincidir.
        // Damos más peso a la mano con peor
        // coincidencia para evitar falsos positivos.

        return 0.35f * minOf(left, right) +
                0.65f * maxOf(left, right)
    }
}