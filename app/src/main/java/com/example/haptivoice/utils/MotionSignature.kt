
package com.example.haptivoice.utils

import kotlin.math.max
import kotlin.math.min

/**
 * Convierte un movimiento del MPU6050 en una firma
 * temporal de longitud fija.
 *
 * Cada punto contiene:
 * gx, gy, gz, ax, ay, az.
 *
 * Los valores se normalizan para poder comparar
 * repeticiones con duraciones diferentes.
 */
object MotionSignature {

    const val FEATURE_SET = "imu_motion_24_v1"
    const val KIND = "dynamic"

    const val POINT_COUNT = 24
    const val CHANNEL_COUNT = 6
    const val VECTOR_SIZE = POINT_COUNT * CHANNEL_COUNT

    // Dos manos, orden izquierda y derecha.
    const val DUAL_FEATURE_SET = "imu_motion_24_dual_v1"

    const val DUAL_VECTOR_SIZE = VECTOR_SIZE * 2

    fun encode(window: MotionWindow): List<Float> {

        val points = window.points

        if (points.size < 2) {
            return emptyList()
        }

        val startTime = points.first().timeMillis
        val endTime = points.last().timeMillis

        if (endTime <= startTime) {
            return emptyList()
        }

        val initialAccel = points.first().accelG

        val result = ArrayList<Float>(VECTOR_SIZE)
        var cursor = 0

        for (sampleIndex in 0 until POINT_COUNT) {

            val fraction =
                sampleIndex.toFloat() / (POINT_COUNT - 1)

            val targetTime =
                startTime + (endTime - startTime) * fraction

            while (
                cursor < points.size - 2 &&
                points[cursor + 1].timeMillis < targetTime
            ) {
                cursor++
            }

            val previous = points[cursor]
            val next = points[cursor + 1]

            val interval =
                (next.timeMillis - previous.timeMillis)
                    .toFloat()

            val alpha = if (interval > 0f) {
                ((targetTime - previous.timeMillis) /
                        interval).coerceIn(0f, 1f)
            } else {
                0f
            }

            // Velocidad de giro en los tres ejes.
            for (axis in 0..2) {

                val value = interpolate(
                    previous.gyroDps[axis],
                    next.gyroDps[axis],
                    alpha
                )

                result.add(
                    (value / 120f).coerceIn(-2f, 2f)
                )
            }

            // Aceleración relativa al comienzo.
            for (axis in 0..2) {

                val value = interpolate(
                    previous.accelG[axis],
                    next.accelG[axis],
                    alpha
                )

                result.add(
                    ((value - initialAccel[axis]) * 2f)
                        .coerceIn(-2f, 2f)
                )
            }
        }

        return result
    }

    private fun interpolate(
        a: Float,
        b: Float,
        alpha: Float
    ): Float {

        return a + (b - a) *
                max(0f, min(1f, alpha))
    }
}
