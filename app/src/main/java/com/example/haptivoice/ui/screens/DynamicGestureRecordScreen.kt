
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
import com.example.haptivoice.utils.GestureRules
import com.example.haptivoice.utils.ImuNormalizer
import com.example.haptivoice.utils.MotionSignature
import com.example.haptivoice.utils.MotionWindow
import com.example.haptivoice.utils.MotionWindowSegmenter
import com.example.haptivoice.utils.SubscriptionManager

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.util.UUID

private const val TARGET_DYNAMIC_REPETITIONS = 5
private const val MIN_DYNAMIC_REPETITIONS = 3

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

    // Cuando existe adminSave, la grabación
    // corresponde al diccionario base.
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

    var selectedHand by remember {
        mutableStateOf(Hand.LEFT)
    }

    var glosa by remember(initialGlosa) {
        mutableStateOf(initialGlosa)
    }

    var isRecording by remember {
        mutableStateOf(false)
    }

    // Cada repetición es una trayectoria completa.
    var repetitions by remember {
        mutableStateOf<List<List<Float>>>(emptyList())
    }

    // Resúmenes para mostrar al usuario.
    var movementSummaries by remember {
        mutableStateOf<List<String>>(emptyList())
    }

    var message by remember {
        mutableStateOf("")
    }

    BackHandler {
        onNavigateBack()
    }

    // Elegir automáticamente el guante conectado.
    LaunchedEffect(connectedHands) {

        if (
            !isRecording &&
            repetitions.isEmpty() &&
            selectedHand !in connectedHands &&
            connectedHands.isNotEmpty()
        ) {
            selectedHand = connectedHands.first()
        }
    }

    val handConnected = selectedHand in connectedHands

    val handCalibrated =
        selectedHand in calibrations.keys

    val canUseGlove =
        handConnected && handCalibrated

    val savePlan = vocabulary?.let { state ->

        GestureRules.plan(
            glosa = glosa,
            isPremium = isPremium,
            baseLemmas = state.baseLemmas,
            overrides = state.overrides,
            customGestures = state.customGestures,
            freeLimit =
                SubscriptionManager.FREE_GESTURE_LIMIT
        )
    }

    val canRecordWord = if (isAdminMode) {
        glosa.trim().isNotEmpty()
    } else {
        savePlan?.canRecord == true
    }

    // =====================================================
    // CAPTURA DINÁMICA
    // =====================================================

    LaunchedEffect(isRecording, selectedHand) {

        if (!isRecording) {
            return@LaunchedEffect
        }

        val detector = MotionWindowSegmenter(
            selectedHand
        )

        bluetoothManager.sensorFrames.collect { frame ->

            if (frame.hand != selectedHand) {
                return@collect
            }

            val calibration =
                calibrationStore.get(frame.hand)
                    ?: return@collect

            val normalized = ImuNormalizer.normalize(
                frame,
                calibration
            )

            val movement =
                detector.process(normalized)
                    ?: return@collect

            val signature =
                MotionSignature.encode(movement)

            if (
                signature.size !=
                MotionSignature.VECTOR_SIZE
            ) {
                return@collect
            }

            if (
                repetitions.size >=
                TARGET_DYNAMIC_REPETITIONS
            ) {
                return@collect
            }

            repetitions = repetitions + listOf(signature)

            movementSummaries =
                movementSummaries + listOf(
                    summarizeMovement(movement)
                )

            if (
                repetitions.size >=
                TARGET_DYNAMIC_REPETITIONS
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
            text = "Grabar seña dinámica",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )

        Spacer(Modifier.height(8.dp))

        Text(
            text = "Graba el movimiento completo. " +
                    "No necesitas sostener una postura " +
                    "ni alcanzar un ángulo exacto.",
            style = MaterialTheme.typography.bodyMedium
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
            placeholder = {
                Text("Ejemplo: Hola")
            },
            singleLine = true,
            enabled = !isRecording,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = "Guante que realizará el movimiento",
            style = MaterialTheme.typography.titleMedium
        )

        Spacer(Modifier.height(8.dp))

        Row(
            horizontalArrangement =
                Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {

            Hand.entries.forEach { hand ->

                val selected =
                    selectedHand == hand

                if (selected) {

                    Button(
                        onClick = {
                            selectedHand = hand
                        },
                        enabled =
                            !isRecording &&
                                    repetitions.isEmpty(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(hand.label)
                    }

                } else {

                    OutlinedButton(
                        onClick = {
                            selectedHand = hand
                        },
                        enabled =
                            !isRecording &&
                                    repetitions.isEmpty(),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(hand.label)
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        if (!handConnected) {

            Text(
                text = "Conecta el guante " +
                        selectedHand.label.lowercase() + ".",
                color = MaterialTheme.colorScheme.error
            )

        } else if (!handCalibrated) {

            Text(
                text = "Primero calibra el giroscopio " +
                        "en Sensores en vivo.",
                color = MaterialTheme.colorScheme.error
            )
        }

        if (!isAdminMode && !canRecordWord && glosa.isNotBlank()) {

            Text(
                text = "Esta palabra no se puede grabar " +
                        "con el plan o estado actual. " +
                        "Comprueba si pertenece al " +
                        "diccionario base o si alcanzaste " +
                        "el límite de gestos.",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall
            )
        }

        Spacer(Modifier.height(16.dp))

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
                                    canUseGlove &&
                                            canRecordWord &&
                                            repetitions.size <
                                            TARGET_DYNAMIC_REPETITIONS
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
                    !isRecording &&
                            repetitions.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) {

                Text("Descartar última")
            }
        }

        Spacer(Modifier.height(12.dp))

        Text(
            text = "Repeticiones dinámicas: " +
                    "${repetitions.size} de " +
                    TARGET_DYNAMIC_REPETITIONS,
            style = MaterialTheme.typography.titleMedium
        )

        if (isRecording) {

            Spacer(Modifier.height(8.dp))

            Text(
                text = "Grabando movimiento...\n" +
                        "Realiza el gesto completo y " +
                        "deja la mano quieta al terminar.",
                color = MaterialTheme.colorScheme.primary
            )
        }

        Spacer(Modifier.height(8.dp))

        movementSummaries.forEachIndexed {
                index, summary ->

            Text(
                text = "Rep ${index + 1}: $summary",
                style = MaterialTheme.typography.bodySmall
            )
        }

        Spacer(Modifier.height(16.dp))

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
                        hands = listOf(selectedHand),
                        isRest = false,
                        repetitions = repetitions,
                        createdAtEpochMillis = System.currentTimeMillis(),
                        templateVersion = 2,
                        featureSet = MotionSignature.FEATURE_SET,
                        kind = MotionSignature.KIND
                    )

                    scope.launch {

                        if (adminSave != null) {

                            // =========================================
                            // MODO ADMINISTRADOR
                            // Guardar en el borrador del diccionario base
                            // =========================================

                            try {

                                message = adminSave(
                                    template.glosa,
                                    template
                                )

                                repetitions = emptyList()
                                movementSummaries = emptyList()

                                // Conservamos la palabra para permitir
                                // nuevas grabaciones del mismo lema.

                            } catch (exception: Exception) {

                                message =
                                    "No se pudo guardar la seña del " +
                                            "diccionario base: " +
                                            (exception.localizedMessage
                                                ?: "error desconocido")
                            }

                        } else {

                            // =========================================
                            // MODO USUARIO
                            // Guardar como gesto personal
                            // =========================================

                            try {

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
                                            "Movimiento \"${result.glosa}\" " +
                                                    "guardado correctamente."

                                        repetitions = emptyList()
                                        movementSummaries = emptyList()
                                        glosa = ""
                                    }

                                    is SaveGestureResult.Rejected -> {
                                        message = result.reason
                                    }
                                }

                            } catch (exception: Exception) {

                                message =
                                    "No se pudo guardar la seña: " +
                                            (exception.localizedMessage
                                                ?: "error desconocido")
                            }
                        }
                    }
                },
                enabled =
                    !isRecording &&
                            canRecordWord &&
                            repetitions.size >=
                            MIN_DYNAMIC_REPETITIONS,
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

        Spacer(Modifier.height(16.dp))

        HorizontalDivider()

        Spacer(Modifier.height(12.dp))

        Text(
            text = "Gestos dinámicos guardados",
            style = MaterialTheme.typography.titleMedium
        )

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
                        text = gesture.glosa +
                                " · " +
                                gesture.template.repetitions.size +
                                " repeticiones",
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

        Spacer(Modifier.height(24.dp))
    }
}

private fun summarizeMovement(
    movement: MotionWindow
): String {

    val axis = listOf(
        "X", "Y", "Z"
    )[movement.dominantAxis]

    return "duración ${movement.durationMillis} ms, " +
            "rango ${"%.0f".format(movement.angularRangeDeg)}°, " +
            "eje $axis, " +
            "${movement.directionChanges} cambios de dirección, " +
            "${movement.points.size} muestras"
}
