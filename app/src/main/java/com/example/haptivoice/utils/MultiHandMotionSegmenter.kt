
package com.example.haptivoice.utils

import com.example.haptivoice.model.Hand
import com.example.haptivoice.model.NormalizedFrame
import kotlin.math.abs

/**
 * Una repetición capturada con una o ambas manos.
 */
data class CapturedMotion(
    val windows: Map<Hand, MotionWindow>
) {
    // Orden obligatorio: izquierda y después derecha.
    val hands: List<Hand>
        get() = Hand.entries.filter { it in windows }

    val capturedAtMillis: Long
        get() = windows.values.maxOf {
            it.points.last().timeMillis
        }
}

/**
 * Comprueba que dos movimientos se hayan realizado
 * simultáneamente, no uno después del otro.
 */
object MotionPairing {

    fun simultaneous(
        a: MotionWindow,
        b: MotionWindow
    ): Boolean {

        if (a.points.isEmpty() || b.points.isEmpty()) {
            return false
        }

        val aStart = a.points.first().timeMillis
        val bStart = b.points.first().timeMillis
        val aEnd = a.points.last().timeMillis
        val bEnd = b.points.last().timeMillis

        val overlap =
            minOf(aEnd, bEnd) - maxOf(aStart, bStart)

        val shorter =
            minOf(aEnd - aStart, bEnd - bStart)

        return overlap >= maxOf(
            150L,
            (shorter * 0.25f).toLong()
        ) && abs(aEnd - bEnd) <= 900L
    }
}

/**
 * Segmentador dinámico para una o ambas manos.
 */
class MultiHandMotionSegmenter(
    selected: Set<Hand>
) {

    private val hands = selected.toSet()

    private val detectors = hands.associateWith { hand ->
        MotionWindowSegmenter(hand)
    }

    private val pending =
        mutableMapOf<Hand, MotionWindow>()

    fun process(
        frame: NormalizedFrame
    ): CapturedMotion? {

        val detector =
            detectors[frame.hand] ?: return null

        val now = frame.receivedAtMillis

        // Descartar capturas demasiado antiguas.
        pending.entries.removeAll { (_, window) ->
            now - window.points.last().timeMillis > 1100L
        }

        val finished =
            detector.process(frame) ?: return null

        // Grabación con un único guante.
        if (hands.size == 1) {
            return CapturedMotion(
                mapOf(frame.hand to finished)
            )
        }

        // Grabación simultánea de dos guantes.
        pending[frame.hand] = finished

        val left = pending[Hand.LEFT]
        val right = pending[Hand.RIGHT]

        if (
            left != null &&
            right != null &&
            MotionPairing.simultaneous(left, right)
        ) {

            pending.clear()

            return CapturedMotion(
                mapOf(
                    Hand.LEFT to left,
                    Hand.RIGHT to right
                )
            )
        }

        return null
    }
}