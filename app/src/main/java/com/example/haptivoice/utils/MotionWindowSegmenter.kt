
package com.example.haptivoice.utils

import com.example.haptivoice.model.Hand
import com.example.haptivoice.model.NormalizedFrame
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Una lectura del MPU6050 durante un movimiento.
 */
data class MotionPoint(
    val timeMillis: Long,
    val accelG: List<Float>,
    val gyroDps: List<Float>
)

/**
 * Secuencia de movimiento detectada.
 *
 * Por ahora NO representa una palabra reconocida.
 */
data class MotionWindow(
    val hand: Hand,
    val points: List<MotionPoint>,
    val durationMillis: Long,
    val dominantAxis: Int,
    val angularRangeDeg: Float,
    val directionChanges: Int,
    val peakAccelChangeG: Float
)

/**
 * Captura movimientos de un guante utilizando
 * las tramas normalizadas del MPU6050.
 */
class MotionWindowSegmenter(
    private val hand: Hand
) {

    private val points = mutableListOf<MotionPoint>()

    private var previous: NormalizedFrame? = null
    private var startedAt: Long? = null
    private var lastActivityAt = 0L
    private var consecutiveActive = 0
    private var cooldownUntil = 0L
    private var peakAccelChange = 0f

    private var lastTimeMillis = 0L

    fun reset() {
        points.clear()
        previous = null
        startedAt = null
        lastActivityAt = 0L
        consecutiveActive = 0
        cooldownUntil = 0L
        peakAccelChange = 0f
        lastTimeMillis = 0L
    }

    fun process(frame: NormalizedFrame): MotionWindow? {

        if (frame.hand != hand) {
            return null
        }

        // Exigir calibración y lecturas válidas.
        if (
            !frame.isGyroCalibrated ||
            frame.accelG.size != 3 ||
            frame.gyroDps.size != 3 ||
            frame.accelMagnitudeG < 0.1f
        ) {
            reset()
            return null
        }

        val before = previous
        var now = frame.receivedAtMillis

        if (before != null) {

            /*
             * BLE entrega varias notificaciones en un mismo evento
             * de conexión: llegan con el mismo milisegundo o apenas
             * desordenadas. No es pérdida de datos, así que se
             * separan 1 ms para conservar el orden.
             */
            if (
                now <= lastTimeMillis &&
                lastTimeMillis - now <= MAX_JITTER_MS
            ) {
                now = lastTimeMillis + 1
            }

            // Reiniciar solo ante un salto atrás real o
            // un hueco largo (tramas perdidas).
            if (
                now <= lastTimeMillis ||
                now - lastTimeMillis > MAX_GAP_MS
            ) {
                reset()
            }
        }

        lastTimeMillis = now

        val reference = previous
        previous = frame

        if (reference == null || now < cooldownUntil) {
            return null
        }

        // Cambio de aceleración entre dos lecturas.
        // No exige volver a la orientación inicial.
        val accelChange = magnitude(
            List(3) { i ->
                frame.accelG[i] - reference.accelG[i]
            }
        )

        // Velocidad total de giro.
        val gyroSpeed = magnitude(frame.gyroDps)

        val active =
            gyroSpeed >= START_GYRO_DPS ||
                    accelChange >= START_ACCEL_CHANGE_G

        val quiet =
            gyroSpeed < STOP_GYRO_DPS &&
                    accelChange < STOP_ACCEL_CHANGE_G

        // Esperar dos lecturas consecutivas con
        // actividad para evitar disparos por ruido.
        if (startedAt == null) {

            consecutiveActive =
                if (active) consecutiveActive + 1 else 0

            if (consecutiveActive < 2) {
                return null
            }

            startedAt = now
            lastActivityAt = now
            peakAccelChange = 0f
            points.clear()
        }

        // Guardar todas las muestras del movimiento.
        points.add(
            MotionPoint(
                timeMillis = now,
                accelG = frame.accelG.toList(),
                gyroDps = frame.gyroDps.toList()
            )
        )

        peakAccelChange = maxOf(
            peakAccelChange,
            accelChange
        )

        if (!quiet) {
            lastActivityAt = now
        }

        val elapsed = now - startedAt!!

        // Finalizar cuando la mano quede quieta
        // o se alcance la duración máxima.
        if (
            elapsed < MAX_DURATION_MS &&
            now - lastActivityAt < END_QUIET_MS
        ) {
            return null
        }

        val result = summarize()

        points.clear()
        startedAt = null
        consecutiveActive = 0
        peakAccelChange = 0f
        cooldownUntil = now + COOLDOWN_MS

        return result
    }

    private fun summarize(): MotionWindow? {

        if (points.size < MIN_POINTS) {
            return null
        }

        val duration =
            points.last().timeMillis -
                    points.first().timeMillis

        if (duration < MIN_DURATION_MS) {
            return null
        }

        // Integración aproximada de la velocidad
        // angular durante el movimiento.
        val angle = FloatArray(3)
        val minimum = FloatArray(3)
        val maximum = FloatArray(3)

        for (i in 1 until points.size) {

            val dt =
                (
                        points[i].timeMillis -
                                points[i - 1].timeMillis
                        ) / 1000f

            for (axis in 0..2) {

                angle[axis] +=
                    (
                            points[i - 1].gyroDps[axis] +
                                    points[i].gyroDps[axis]
                            ) * 0.5f * dt

                minimum[axis] = minOf(
                    minimum[axis],
                    angle[axis]
                )

                maximum[axis] = maxOf(
                    maximum[axis],
                    angle[axis]
                )
            }
        }

        val ranges = List(3) { axis ->
            maximum[axis] - minimum[axis]
        }

        val dominant =
            ranges.indices.maxByOrNull {
                ranges[it]
            } ?: 0

        val range = ranges[dominant]

        // Evitar registrar movimientos insignificantes.
        if (
            range < MIN_ANGLE_DEG &&
            peakAccelChange < MIN_ACCEL_PEAK_G
        ) {
            return null
        }

        return MotionWindow(
            hand = hand,
            points = points.toList(),
            durationMillis = duration,
            dominantAxis = dominant,
            angularRangeDeg = range,
            directionChanges = countDirectionChanges(
                dominant
            ),
            peakAccelChangeG = peakAccelChange
        )
    }

    private fun countDirectionChanges(
        axis: Int
    ): Int {

        val strongDirections = mutableListOf<Int>()

        var currentDirection = 0
        var sweptDegrees = 0f

        for (i in 1 until points.size) {

            val speed =
                (
                        points[i - 1].gyroDps[axis] +
                                points[i].gyroDps[axis]
                        ) * 0.5f

            if (abs(speed) < REVERSAL_DPS) {
                continue
            }

            val direction =
                if (speed > 0f) 1 else -1

            if (direction != currentDirection) {

                if (
                    currentDirection != 0 &&
                    sweptDegrees >= MIN_SWEEP_DEG
                ) {
                    strongDirections.add(
                        currentDirection
                    )
                }

                currentDirection = direction
                sweptDegrees = 0f
            }

            val dt =
                (
                        points[i].timeMillis -
                                points[i - 1].timeMillis
                        ) / 1000f

            sweptDegrees += abs(speed) * dt
        }

        if (
            currentDirection != 0 &&
            sweptDegrees >= MIN_SWEEP_DEG
        ) {
            strongDirections.add(currentDirection)
        }

        return strongDirections
            .zipWithNext()
            .count { (a, b) -> a != b }
    }

    private fun magnitude(
        values: List<Float>
    ): Float {

        return sqrt(
            values.sumOf {
                (it * it).toDouble()
            }
        ).toFloat()
    }

    companion object {

        // Umbrales experimentales.
        // Se ajustarán con los guantes reales.

        private const val START_GYRO_DPS = 16f
        private const val STOP_GYRO_DPS = 12f

        private const val START_ACCEL_CHANGE_G = 0.06f
        private const val STOP_ACCEL_CHANGE_G = 0.05f

        private const val END_QUIET_MS = 430L
        private const val MAX_DURATION_MS = 3500L
        private const val MIN_DURATION_MS = 250L

        private const val MAX_GAP_MS = 300L
        private const val MAX_JITTER_MS = 40L
        private const val COOLDOWN_MS = 250L

        private const val MIN_POINTS = 6
        private const val MIN_ANGLE_DEG = 14f
        private const val MIN_ACCEL_PEAK_G = 0.12f

        private const val REVERSAL_DPS = 16f
        private const val MIN_SWEEP_DEG = 10f
    }
}
