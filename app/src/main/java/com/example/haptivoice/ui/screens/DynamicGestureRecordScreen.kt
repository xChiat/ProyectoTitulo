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
import java.util.UUID

private const val DYNAMIC_TARGET_REPS = 5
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

        bluetoothManager.sensorFrames.collect { frame ->

            if (frame.hand !in selectedHands) {
                return@collect
            }

            val normalized = ImuNormalizer.normalize(
                frame,
                calibrationStore.get(frame.hand)
            )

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
                repetitions.size >= DYNAMIC_TARGET_REPS
            ) {
                return@collect
            }

            repetitions = repetitions +
                    listOf(signature)

            movementSummaries =
                movementSummaries +
                        summarizeCapture(captured)

            if (
                repetitions.size >= DYNAMIC_TARGET_REPS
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
                                            repetitions.size < DYNAMIC_TARGET_REPS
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
                    "${repetitions.size} de $DYNAMIC_TARGET_REPS",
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
        }

        movementSummaries.forEachIndexed {
                index, summary ->

            Spacer(Modifier.height(6.dp))

            Text(
                text = "Rep ${index + 1}: $summary",
                style = MaterialTheme.typography.bodySmall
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