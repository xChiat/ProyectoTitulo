package com.example.haptivoice.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext

import com.example.haptivoice.data.SaveGestureResult
import com.example.haptivoice.data.VocabularyRepository
import com.example.haptivoice.model.GestureTemplate
import com.example.haptivoice.model.Hand
import com.example.haptivoice.utils.BluetoothManager
import com.example.haptivoice.utils.CalibrationStore
import com.example.haptivoice.utils.CapturedMotion
import com.example.haptivoice.utils.GestureRules
import com.example.haptivoice.utils.ImuNormalizer
import com.example.haptivoice.utils.MotionSignature
import com.example.haptivoice.utils.MultiHandMotionSegmenter
import com.example.haptivoice.utils.SubscriptionManager

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlin.math.sqrt
import java.util.UUID

import com.example.haptivoice.utils.ImuMotionMatch

private const val DYNAMIC_TARGET_REPS = 5
private const val ADMIN_TARGET_REPS = 8
private const val DYNAMIC_MIN_REPS = 3

@Composable
fun DynamicGestureRecordScreen(
    bluetoothManager: BluetoothManager,
    isPremium: Boolean,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    initialGlosa: String = "",
    adminSave: (
    suspend (
        glosa: String,
        template: GestureTemplate
    ) -> String
    )? = null
) {

    val isAdminMode = adminSave != null
    val targetReps =
        if (isAdminMode) ADMIN_TARGET_REPS else DYNAMIC_TARGET_REPS
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val repository = remember {
        VocabularyRepository(context.applicationContext)
    }

    val calibrationStore = remember {
        CalibrationStore(context.applicationContext)
    }

    val vocabularyFlow = remember(repository, isPremium) {
        repository.observe(flowOf(isPremium))
    }

    val vocabulary by vocabularyFlow.collectAsState(
        initial = null
    )

    val handsByAddress by
    bluetoothManager.handsByAddress.collectAsState()

    val connectedHands = handsByAddress.values.toSet()

    val calibrations by
    calibrationStore.calibrations.collectAsState()

    var glosa by remember(initialGlosa) {
        mutableStateOf(initialGlosa)
    }

    var useLeft by remember {
        mutableStateOf(true)
    }

    var useRight by remember {
        mutableStateOf(false)
    }

    var isRecording by remember {
        mutableStateOf(false)
    }

    var repetitions by remember {
        mutableStateOf<List<List<Float>>>(emptyList())
    }

    var movementSummaries by remember {
        mutableStateOf<List<String>>(emptyList())
    }

    var message by remember {
        mutableStateOf("")
    }

    // Diagnóstico del guante mientras se graba.
    var liveInfo by remember { mutableStateOf("") }

    val repQuality = remember(repetitions) {
        RepQuality.of(repetitions)
    }

    BackHandler(onBack = onNavigateBack)

    // =====================================================
    // SELECCIÓN DE MANOS
    // =====================================================

    val selectedHands = Hand.entries.filter { hand ->

        when (hand) {
            Hand.LEFT -> useLeft
            Hand.RIGHT -> useRight
        }
    }

    // Seleccionar los guantes conectados inicialmente.
    LaunchedEffect(connectedHands) {

        if (
            !isRecording &&
            repetitions.isEmpty() &&
            connectedHands.isNotEmpty()
        ) {

            useLeft = Hand.LEFT in connectedHands
            useRight = Hand.RIGHT in connectedHands
        }
    }

    val missing = selectedHands.filterNot {
        it in connectedHands
    }

    val uncalibrated = selectedHands.filterNot {
        it in calibrations.keys
    }

    val canUseGloves =
        selectedHands.isNotEmpty() &&
                missing.isEmpty() &&
                uncalibrated.isEmpty()

    val savePlan = vocabulary?.let { state ->

        GestureRules.plan(
            glosa = glosa,
            isPremium = isPremium,
            baseLemmas = state.baseLemmas,
            overrides = state.overrides,
            customGestures = state.customGestures,
            freeLimit = SubscriptionManager.FREE_GESTURE_LIMIT
        )
    }

    val canRecordWord = if (isAdminMode) {
        glosa.isNotBlank()
    } else {
        savePlan?.canRecord == true
    }

    // =====================================================
    // CAPTURA DINÁMICA
    // =====================================================

    LaunchedEffect(isRecording, useLeft, useRight) {

        if (!isRecording) {
            return@LaunchedEffect
        }

        val detector = MultiHandMotionSegmenter(
            selectedHands.toSet()
        )

        liveInfo = "Sin tramas del guante todavía..."

        var windowStart = 0L
        var windowFrames = 0
        var sameMsFrames = 0
        var lastArrival = 0L
        var peakGyro = 0.0

        bluetoothManager.sensorFrames.collect { frame ->

            if (frame.hand !in selectedHands) {
                return@collect
            }

            val normalized = ImuNormalizer.normalize(
                frame,
                calibrationStore.get(frame.hand)
            )

            // ---- Diagnóstico (1 vez por segundo) ----
            val arrival = normalized.receivedAtMillis
            if (arrival == lastArrival) sameMsFrames++
            lastArrival = arrival
            windowFrames++
            peakGyro = maxOf(
                peakGyro,
                sqrt(normalized.gyroDps.sumOf { (it * it).toDouble() })
            )
            if (windowStart == 0L) windowStart = arrival

            val span = arrival - windowStart
            if (span >= 1000L) {
                liveInfo =
                    "${frame.hand.label}: ${windowFrames * 1000 / span} tramas/s" +
                            " · $sameMsFrames en el mismo ms" +
                            " · giro máx ${"%.0f".format(peakGyro)} °/s" +
                            " · |a| ${"%.2f".format(normalized.accelMagnitudeG)} g" +
                            if (!normalized.isGyroCalibrated) " · SIN CALIBRAR" else ""
                windowStart = arrival
                windowFrames = 0
                sameMsFrames = 0
                peakGyro = 0.0
            }
            // ---- Fin diagnóstico ----

            val captured =
                detector.process(normalized)
                    ?: return@collect

            // Una mano: 144 valores.
            // Ambas manos: 288 valores.
            val signature =
                captured.hands.flatMap { hand ->

                    MotionSignature.encode(
                        captured.windows.getValue(hand)
                    )
                }

            val expectedSize =
                MotionSignature.VECTOR_SIZE *
                        selectedHands.size

            if (
                signature.size != expectedSize ||
                signature.any { !it.isFinite() }
            ) {
                return@collect
            }

            if (
                repetitions.size >= targetReps
            ) {
                return@collect
            }

            repetitions = repetitions +
                    listOf(signature)

            movementSummaries =
                movementSummaries +
                        summarizeCapture(captured)

            if (
                repetitions.size >= targetReps
            ) {
                isRecording = false
            }
        }
    }

    // =====================================================
    // INTERFAZ
    // =====================================================

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp)
    ) {

        Text(
            text = if (isAdminMode) {
                "Grabar seña dinámica del diccionario"
            } else {
                "Grabar seña dinámica"
            },
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )

        Spacer(Modifier.height(8.dp))

        Text(
            text = "Puedes utilizar la mano izquierda, " +
                    "la derecha o ambas manos. " +
                    "Para una seña de dos manos, " +
                    "muévelas simultáneamente y deténlas " +
                    "al terminar."
        )

        Spacer(Modifier.height(16.dp))

        OutlinedTextField(
            value = glosa,
            onValueChange = {
                glosa = it
                message = ""
            },
            label = {
                Text("Palabra o frase")
            },
            singleLine = true,
            enabled =
                !isRecording && repetitions.isEmpty(),
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = "Manos que participan",
            style = MaterialTheme.typography.titleMedium
        )

        Row(
            modifier = Modifier.fillMaxWidth()
        ) {

            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment =
                    androidx.compose.ui.Alignment.CenterVertically
            ) {

                Checkbox(
                    checked = useLeft,
                    onCheckedChange = {
                        useLeft = it
                    },
                    enabled =
                        !isRecording && repetitions.isEmpty()
                )

                Text("Izquierda")
            }

            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment =
                    androidx.compose.ui.Alignment.CenterVertically
            ) {

                Checkbox(
                    checked = useRight,
                    onCheckedChange = {
                        useRight = it
                    },
                    enabled =
                        !isRecording && repetitions.isEmpty()
                )

                Text("Derecha")
            }
        }

        if (selectedHands.isEmpty()) {

            Text(
                text = "Selecciona al menos una mano.",
                color = MaterialTheme.colorScheme.error
            )
        }

        if (missing.isNotEmpty()) {

            Text(
                text = "Guantes no conectados: " +
                        missing.joinToString { it.label },
                color = MaterialTheme.colorScheme.error
            )
        }

        if (uncalibrated.isNotEmpty()) {

            Text(
                text = "Calibra antes de grabar: " +
                        uncalibrated.joinToString { it.label },
                color = MaterialTheme.colorScheme.error
            )
        }

        if (
            !isAdminMode &&
            !canRecordWord &&
            glosa.isNotBlank()
        ) {

            Text(
                text = "Esta palabra no se puede grabar " +
                        "con el plan actual o tiene restricciones.",
                color = MaterialTheme.colorScheme.error
            )
        }

        Spacer(Modifier.height(12.dp))

        Row(
            horizontalArrangement =
                Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {

            Button(
                onClick = {
                    message = ""
                    isRecording = !isRecording
                },
                enabled =
                    isRecording ||
                            (
                                    canUseGloves &&
                                            canRecordWord &&
                                            repetitions.size < targetReps
                                    ),
                modifier = Modifier.weight(1f)
            ) {

                Text(
                    if (isRecording) {
                        "Pausar"
                    } else {
                        "Comenzar"
                    }
                )
            }

            OutlinedButton(
                onClick = {

                    repetitions =
                        repetitions.dropLast(1)

                    movementSummaries =
                        movementSummaries.dropLast(1)
                },
                enabled =
                    !isRecording && repetitions.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) {

                Text("Descartar última")
            }
        }

        Spacer(Modifier.height(12.dp))

        Text(
            text = "Repeticiones: " +
                    "${repetitions.size} de $targetReps",
            style = MaterialTheme.typography.titleMedium
        )

        if (isRecording) {
            Text(
                text = if (selectedHands.size == 2) {
                    "Esperando movimientos simultáneos " +
                            "de ambas manos..."
                } else {
                    "Esperando el movimiento completo..."
                },
                color = MaterialTheme.colorScheme.primary
            )
            if (liveInfo.isNotBlank()) {
                Text(
                    text = liveInfo,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        movementSummaries.forEachIndexed { index, summary ->

            Spacer(Modifier.height(6.dp))

            val nearest = repQuality.nearest.getOrNull(index)
            val isOutlier = index in repQuality.outliers

            Row(
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {

                Text(
                    text = "Rep ${index + 1}: $summary" +
                            (nearest?.let { " · dist ${"%.3f".format(it)}" } ?: "") +
                            if (isOutlier) " · DISTINTA" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isOutlier) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.weight(1f)
                )

                TextButton(
                    onClick = {
                        repetitions =
                            repetitions.filterIndexed { i, _ -> i != index }
                        movementSummaries =
                            movementSummaries.filterIndexed { i, _ -> i != index }
                    },
                    enabled = !isRecording
                ) {
                    Text("Quitar")
                }
            }
        }

        repQuality.limit?.let { limit ->

            Spacer(Modifier.height(8.dp))

            Text(
                text = "Tolerancia de la seña: ${"%.3f".format(limit)}" +
                        when {
                            limit <= 0.40f -> " · repeticiones muy parecidas"
                            limit >= 0.53f -> " · repeticiones dispersas, revisa las marcadas"
                            else -> ""
                        },
                style = MaterialTheme.typography.bodySmall,
                color = if (limit >= 0.53f) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }

        Spacer(Modifier.height(16.dp))

        // =====================================================
        // GUARDAR
        // =====================================================

        Row(
            horizontalArrangement =
                Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {

            Button(
                onClick = {

                    val template = GestureTemplate(
                        id = UUID.randomUUID().toString(),
                        glosa = glosa.trim(),
                        hands = selectedHands.toList(),
                        isRest = false,
                        repetitions = repetitions,
                        createdAtEpochMillis =
                            System.currentTimeMillis(),
                        templateVersion = 2,
                        featureSet =
                            if (selectedHands.size == 2) {
                                MotionSignature.DUAL_FEATURE_SET
                            } else {
                                MotionSignature.FEATURE_SET
                            },
                        kind = MotionSignature.KIND
                    )

                    scope.launch {

                        try {

                            if (adminSave != null) {

                                // Diccionario base del administrador.
                                message = adminSave(
                                    template.glosa,
                                    template
                                )

                            } else {

                                // Gestos personales.
                                when (
                                    val result =
                                        repository.saveRecordedGesture(
                                            glosa = template.glosa,
                                            template = template,
                                            isPremium = isPremium
                                        )
                                ) {

                                    is SaveGestureResult.Saved -> {
                                        message =
                                            "Movimiento " +
                                                    "\"${result.glosa}\" guardado."
                                    }

                                    is SaveGestureResult.Rejected -> {
                                        message = result.reason
                                        return@launch
                                    }
                                }
                            }

                            repetitions = emptyList()
                            movementSummaries = emptyList()

                            if (!isAdminMode) {
                                glosa = ""
                            }

                        } catch (error: Exception) {

                            message =
                                "Error al guardar: " +
                                        (
                                                error.localizedMessage
                                                    ?: "desconocido"
                                                )
                        }
                    }
                },
                enabled =
                    !isRecording &&
                            canRecordWord &&
                            repetitions.size >= DYNAMIC_MIN_REPS,
                modifier = Modifier.weight(1f)
            ) {

                Text("Guardar seña")
            }

            OutlinedButton(
                onClick = {

                    isRecording = false
                    repetitions = emptyList()
                    movementSummaries = emptyList()
                    message = ""
                },
                modifier = Modifier.weight(1f)
            ) {

                Text("Reiniciar")
            }
        }

        if (message.isNotBlank()) {

            Spacer(Modifier.height(12.dp))

            Text(
                text = message,
                color = MaterialTheme.colorScheme.primary
            )
        }

        Spacer(Modifier.height(20.dp))

        HorizontalDivider()

        Spacer(Modifier.height(12.dp))

        Text(
            text = "Gestos dinámicos guardados",
            style = MaterialTheme.typography.titleMedium
        )

        if (isAdminMode) {

            Text(
                "Estos lemas se guardan en el " +
                        "borrador del diccionario del administrador."
            )

        } else {

            vocabulary?.customGestures
                .orEmpty()
                .filter {
                    it.template.kind == MotionSignature.KIND
                }
                .forEach { gesture ->

                    Spacer(Modifier.height(8.dp))

                    OutlinedCard(
                        modifier = Modifier.fillMaxWidth()
                    ) {

                        Text(
                            text = "${gesture.glosa} · " +
                                    gesture.template.hands.joinToString {
                                        it.label
                                    } +
                                    " · ${gesture.template.repetitions.size} " +
                                    "repeticiones",
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
        }

        Spacer(Modifier.height(24.dp))
    }
}

private fun summarizeCapture(
    captured: CapturedMotion
): String {

    return captured.hands.joinToString(" | ") { hand ->

        val window =
            captured.windows.getValue(hand)

        "${hand.code}: ${window.durationMillis} ms, " +
                "${"%.0f".format(window.angularRangeDeg)}°, " +
                "${window.directionChanges} cambios"
    }
}

// =====================================================
// CALIDAD DE LAS REPETICIONES
// =====================================================

/*
 * nearest[i]: distancia de la repetición i a su repetición
 * más parecida (la misma medida que usa el clasificador).
 * outliers: repeticiones que se alejan claramente del resto
 * (por ejemplo, subir o bajar la mano capturado por error).
 * limit: tolerancia que tendrá la seña al reconocerla.
 *
 * Umbrales experimentales: los ajustaremos con datos reales.
 */
private data class RepQuality(
    val nearest: List<Float>,
    val outliers: Set<Int>,
    val limit: Float?
) {

    companion object {

        private const val OUTLIER_MIN = 0.20f
        private const val OUTLIER_FACTOR = 1.8f

        fun of(reps: List<List<Float>>): RepQuality {

            if (reps.size < 2) {
                return RepQuality(emptyList(), emptySet(), null)
            }

            val nearest = reps.indices.map { i ->
                reps.indices
                    .filter { it != i }
                    .minOf { j -> repDistance(reps[i], reps[j]) }
            }

            if (reps.size < 3) {
                return RepQuality(nearest, emptySet(), null)
            }

            val median = nearest.sorted()[nearest.size / 2]
            val threshold = maxOf(OUTLIER_MIN, median * OUTLIER_FACTOR)

            return RepQuality(
                nearest = nearest,
                outliers = nearest.indices
                    .filter { nearest[it] > threshold }
                    .toSet(),
                limit = ImuMotionMatch.adaptiveLimit(
                    reps,
                    maxAllowed = 0.56f,
                    distance = ::repDistance
                )
            )
        }
    }
}

// Misma distancia que usan los clasificadores de una y dos manos.
private fun repDistance(a: List<Float>, b: List<Float>): Float {

    val single = MotionSignature.VECTOR_SIZE

    return when {

        a.size == single && b.size == single ->
            ImuMotionMatch.distance(a, b)

        a.size == 2 * single && b.size == 2 * single -> {

            val left = ImuMotionMatch.distance(
                a.subList(0, single), b.subList(0, single)
            )
            val right = ImuMotionMatch.distance(
                a.subList(single, 2 * single), b.subList(single, 2 * single)
            )

            0.35f * minOf(left, right) + 0.65f * maxOf(left, right)
        }

        else -> Float.POSITIVE_INFINITY
    }
}