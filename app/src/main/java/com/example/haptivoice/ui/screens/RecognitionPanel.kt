
package com.example.haptivoice.ui.screens

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

import com.example.haptivoice.data.VocabularyRepository
import com.example.haptivoice.data.metrics.LatencyLogStore
import com.example.haptivoice.model.Hand
import com.example.haptivoice.utils.BluetoothManager
import com.example.haptivoice.utils.CalibrationStore
import com.example.haptivoice.utils.DynamicClassification
import com.example.haptivoice.utils.ImuNormalizer
import com.example.haptivoice.utils.LatencyRecord
import com.example.haptivoice.utils.MotionSignature
import com.example.haptivoice.utils.MultiHandDynamicRecognitionEngine
import com.example.haptivoice.utils.SubscriptionManager
import com.example.haptivoice.utils.TextToSpeechManager
import com.example.haptivoice.utils.TranslationManager

import kotlinx.coroutines.launch

private const val UNRECOGNIZED_ES = "Seña no reconocida"
private const val UNRECOGNIZED_EN = "Sign not recognized"

// =====================================================
// IDIOMA DE SALIDA
// =====================================================

private enum class OutputLanguage(
    val code: String
) {
    SPANISH("es"),
    ENGLISH("en")
}

// =====================================================
// PANEL DE RECONOCIMIENTO DINÁMICO MULTIMANO
// =====================================================

@Composable
fun RecognitionPanel(
    bluetoothManager: BluetoothManager,
    ttsManager: TextToSpeechManager,
    subscriptionManager: SubscriptionManager,
    modifier: Modifier = Modifier
) {

    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val calibrationStore = remember {
        CalibrationStore(context.applicationContext)
    }

    val repository = remember {
        VocabularyRepository(context.applicationContext)
    }

    val vocabularyFlow = remember(repository) {
        repository.observe(
            subscriptionManager.isPremium
        )
    }

    val vocabulary by vocabularyFlow.collectAsState(
        initial = null
    )

    val isPremium by
    subscriptionManager.isPremium.collectAsState()

    // =====================================================
    // OBTENER PLANTILLAS DEL DICCIONARIO
    // =====================================================

    // Incluye:
    // - Lemas del diccionario base publicados.
    // - Reasignaciones permitidas por el plan.
    // - Gestos personales disponibles.
    //
    // La glosa resultante es la que debe pronunciarse.

    val templates = remember(vocabulary) {

        vocabulary?.resolved?.recognizable
            .orEmpty()
            .map { entry ->

                entry.template.copy(
                    id = entry.id,
                    glosa = entry.glosa
                )
            }
    }

    // =====================================================
    // GUANTES CONECTADOS
    // =====================================================

    val handsByAddress by
    bluetoothManager.handsByAddress.collectAsState()

    val connectedHands =
        handsByAddress.values.toSet()

    // =====================================================
    // PLANTILLAS DINÁMICAS COMPATIBLES
    // =====================================================

    // Una mano:
    // imu_motion_24_v1 = 144 valores.
    //
    // Ambas manos:
    // imu_motion_24_dual_v1 = 288 valores.
    //
    // Las plantillas estáticas antiguas no se borran,
    // pero no participan en este reconocedor.

    val dynamicTemplates = remember(templates) {

        templates.filter { template ->

            val singleHand =
                template.hands == listOf(Hand.LEFT) ||
                        template.hands == listOf(Hand.RIGHT)

            val dualHand =
                template.hands ==
                        listOf(Hand.LEFT, Hand.RIGHT)

            val compatibleFormat = when {

                singleHand ->
                    template.featureSet ==
                            MotionSignature.FEATURE_SET

                dualHand ->
                    template.featureSet ==
                            MotionSignature.DUAL_FEATURE_SET

                else -> false
            }

            val expectedSize =
                if (dualHand) {
                    MotionSignature.DUAL_VECTOR_SIZE
                } else {
                    MotionSignature.VECTOR_SIZE
                }

            template.kind == MotionSignature.KIND &&
                    !template.isRest &&
                    compatibleFormat &&
                    template.repetitions.isNotEmpty() &&
                    template.repetitions.all { repetition ->

                        repetition.size == expectedSize &&
                                repetition.all { it.isFinite() }
                    }
        }
    }

    // =====================================================
    // SEÑAS DISPONIBLES CON LOS GUANTES CONECTADOS
    // =====================================================

    // Si solo está conectada la izquierda:
    // se reconocen las señas de izquierda.
    //
    // Si solo está conectada la derecha:
    // se reconocen las señas de derecha.
    //
    // Si están conectadas ambas:
    // se reconocen las señas de izquierda,
    // derecha y ambas manos.

    val availableTemplates = remember(
        dynamicTemplates,
        connectedHands
    ) {

        dynamicTemplates.filter { template ->

            template.hands.all { hand ->
                hand in connectedHands
            }
        }
    }

    val isActive = availableTemplates.isNotEmpty()

    // =====================================================
    // ESTADO DE LA INTERFAZ
    // =====================================================

    var displayText by remember {
        mutableStateOf<String?>(null)
    }

    var originalText by remember {
        mutableStateOf<String?>(null)
    }

    var isUnrecognized by remember {
        mutableStateOf(false)
    }

    var isTextVisible by remember {
        mutableStateOf(true)
    }

    var isVoiceMuted by remember {
        mutableStateOf(false)
    }

    var lastLatencyMillis by remember {
        mutableStateOf<Long?>(null)
    }

    var lastDetail by remember {
        mutableStateOf<String?>(null)
    }

    // =====================================================
    // IDIOMA Y TRADUCCIÓN
    // =====================================================

    var language by remember {
        mutableStateOf(OutputLanguage.SPANISH)
    }

    var translationNote by remember {
        mutableStateOf<String?>(null)
    }

    val translationManager = remember {
        TranslationManager()
    }

    val translationCache = remember {
        mutableMapOf<String, String>()
    }

    // Evita que una traducción antigua reemplace
    // una seña más reciente.
    var eventCounter by remember {
        mutableIntStateOf(0)
    }

    DisposableEffect(translationManager) {

        onDispose {
            translationManager.close()
        }
    }

    // Al perder Premium, regresar a español.
    LaunchedEffect(isPremium) {

        if (!isPremium) {
            language = OutputLanguage.SPANISH
            translationNote = null
        }
    }

    // Preparar la traducción cuando el usuario
    // selecciona inglés.

    LaunchedEffect(language) {

        if (language != OutputLanguage.ENGLISH) {
            return@LaunchedEffect
        }

        translationNote =
            "Preparando traducción al inglés…"

        translationManager.preloadModels(

            onReady = {
                translationNote = null
            },

            onError = {
                translationNote =
                    "El modelo de inglés se descarga " +
                            "con Wi-Fi. Mientras tanto se " +
                            "muestra en español."
            }
        )
    }

    // =====================================================
    // MÉTRICAS DE LATENCIA
    // =====================================================

    val latencyLog = remember {
        LatencyLogStore.get(context)
    }

    LaunchedEffect(latencyLog) {
        latencyLog.load()
    }

    // =====================================================
    // MOSTRAR TEXTO Y REPRODUCIR VOZ
    // =====================================================

    fun present(
        text: String,
        spanishGlosa: String,
        outputLanguage: OutputLanguage,
        recognized: Boolean,
        capturedAtMillis: Long,
        distanceDeg: Float?
    ) {

        val latency =
            (SystemClock.elapsedRealtime() -
                    capturedAtMillis).coerceAtLeast(0L)

        displayText = text

        originalText =
            if (
                recognized &&
                outputLanguage == OutputLanguage.ENGLISH
            ) {
                spanishGlosa
            } else {
                null
            }

        isUnrecognized = !recognized
        lastLatencyMillis = latency

        // Solo pronunciar cuando se reconoce una seña
        // y el usuario no ha silenciado la voz.

        if (recognized && !isVoiceMuted) {

            ttsManager.setLanguage(
                if (
                    outputLanguage ==
                    OutputLanguage.ENGLISH
                ) {
                    TextToSpeechManager
                        .SupportedLanguage.ENGLISH
                } else {
                    TextToSpeechManager
                        .SupportedLanguage.SPANISH
                }
            )

            ttsManager.speak(
                text = text
            )
        }

        // Conservar registro de latencia.
        scope.launch {

            latencyLog.add(
                LatencyRecord(
                    timestampMillis =
                        System.currentTimeMillis(),

                    result =
                        if (recognized) {
                            LatencyRecord.RESULT_RECOGNIZED
                        } else {
                            LatencyRecord.RESULT_UNRECOGNIZED
                        },

                    glosa =
                        if (recognized) spanishGlosa
                        else "",

                    latencyMillis = latency,

                    // La distancia DTW no es un ángulo,
                    // por eso no se guarda en distanceDeg.
                    distanceDeg = distanceDeg,

                    language = outputLanguage.code
                )
            )
        }
    }

    // =====================================================
    // RECONOCIMIENTO DINÁMICO MULTIMANO EN VIVO
    // =====================================================

    LaunchedEffect(
        availableTemplates,
        connectedHands,
        isActive
    ) {

        if (!isActive) {
            return@LaunchedEffect
        }

        // Reconocer:
        // 1. Izquierda
        // 2. Derecha
        // 3. Ambas manos

        val engine = MultiHandDynamicRecognitionEngine(
            templates = availableTemplates,
            connectedHands = connectedHands
        )

        bluetoothManager.sensorFrames.collect { frame ->

            val normalized = ImuNormalizer.normalize(
                frame,
                calibrationStore.get(frame.hand)
            )

            val event =
                engine.process(normalized)
                    ?: return@collect

            val capturedAt =
                event.capturedAtMillis

            when (
                val result = event.classification
            ) {

                // =====================================
                // SEÑA DINÁMICA RECONOCIDA
                // =====================================

                is DynamicClassification.Recognized -> {

                    val glosa =
                        result.template.glosa

                    val myEvent = ++eventCounter

                    lastDetail =
                        "Coincidencia dinámica. " +
                                "Distancia DTW: " +
                                "${"%.3f".format(result.distance)}."

                    // =================================
                    // MOSTRAR Y PRONUNCIAR EN ESPAÑOL
                    // =================================

                    if (
                        language !=
                        OutputLanguage.ENGLISH
                    ) {

                        present(
                            text = glosa,
                            spanishGlosa = glosa,
                            outputLanguage =
                                OutputLanguage.SPANISH,
                            recognized = true,
                            capturedAtMillis = capturedAt,
                            distanceDeg = null
                        )

                        return@collect
                    }

                    // =================================
                    // MOSTRAR Y PRONUNCIAR EN INGLÉS
                    // =================================

                    // Primero buscar en caché.

                    val cached =
                        translationCache[glosa]

                    if (cached != null) {

                        present(
                            text = cached,
                            spanishGlosa = glosa,
                            outputLanguage =
                                OutputLanguage.ENGLISH,
                            recognized = true,
                            capturedAtMillis = capturedAt,
                            distanceDeg = null
                        )

                        return@collect
                    }

                    // Traducir con ML Kit.

                    translationManager
                        .translateSpanishToEnglish(

                            text = glosa,

                            onResult = { translated ->

                                translationCache[glosa] =
                                    translated

                                if (
                                    myEvent ==
                                    eventCounter
                                ) {

                                    present(
                                        text = translated,
                                        spanishGlosa = glosa,
                                        outputLanguage =
                                            OutputLanguage.ENGLISH,
                                        recognized = true,
                                        capturedAtMillis =
                                            capturedAt,
                                        distanceDeg = null
                                    )
                                }
                            },

                            onError = {

                                translationNote =
                                    "No se pudo traducir. " +
                                            "Se muestra en español."

                                if (
                                    myEvent ==
                                    eventCounter
                                ) {

                                    present(
                                        text = glosa,
                                        spanishGlosa = glosa,
                                        outputLanguage =
                                            OutputLanguage.SPANISH,
                                        recognized = true,
                                        capturedAtMillis =
                                            capturedAt,
                                        distanceDeg = null
                                    )
                                }
                            }
                        )
                }

                // =====================================
                // MOVIMIENTO NO RECONOCIDO
                // =====================================

                is DynamicClassification.Unrecognized -> {

                    eventCounter++

                    lastDetail =
                        if (
                            result.ambiguousWith.isNotEmpty()
                        ) {

                            "Movimiento parecido a: " +
                                    result.ambiguousWith
                                        .joinToString(" y ") +
                                    "."

                        } else {

                            result.bestDistance?.let {

                                "Distancia temporal: " +
                                        "${"%.3f".format(it)}."

                            } ?: "No se encontró coincidencia."
                        }

                    present(
                        text =
                            if (
                                language ==
                                OutputLanguage.ENGLISH
                            ) {
                                UNRECOGNIZED_EN
                            } else {
                                UNRECOGNIZED_ES
                            },

                        spanishGlosa = "",
                        outputLanguage = language,
                        recognized = false,
                        capturedAtMillis = capturedAt,
                        distanceDeg = null
                    )
                }

                // =====================================
                // NO HAY PLANTILLAS COMPATIBLES
                // =====================================

                DynamicClassification.NoTemplates -> {

                    lastDetail =
                        "No hay movimientos compatibles " +
                                "con los guantes conectados."
                }
            }
        }
    }

    // =====================================================
    // INTERFAZ PRINCIPAL
    // =====================================================

    OutlinedCard(
        modifier = modifier
    ) {

        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment =
                Alignment.CenterHorizontally
        ) {

            Text(
                text = "Traducción",
                style =
                    MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            Spacer(
                modifier = Modifier.height(4.dp)
            )

            // =================================================
            // ESTADO DEL RECONOCIMIENTO
            // =================================================

            Text(
                text = when {

                    connectedHands.isEmpty() -> {
                        "Conecta al menos un guante."
                    }

                    dynamicTemplates.isEmpty() -> {
                        "Graba señas dinámicas para " +
                                "comenzar el reconocimiento."
                    }

                    availableTemplates.isEmpty() -> {
                        "No hay señas dinámicas disponibles " +
                                "para los guantes conectados."
                    }

                    else -> {

                        val names = Hand.entries
                            .filter {
                                it in connectedHands
                            }
                            .joinToString(" y ") {
                                it.label.lowercase()
                            }

                        "Reconociendo " +
                                "${availableTemplates.size} " +
                                "señas dinámicas · " +
                                "Guantes conectados: $names."
                    }
                },

                style =
                    MaterialTheme.typography.bodySmall,

                textAlign = TextAlign.Center,

                color =
                    if (isActive) {
                        MaterialTheme.colorScheme
                            .onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    }
            )

            // =================================================
            // SELECCIÓN DE IDIOMA
            // =================================================

            Spacer(
                modifier = Modifier.height(12.dp)
            )

            Row(
                horizontalArrangement =
                    Arrangement.spacedBy(8.dp),

                modifier = Modifier.fillMaxWidth()
            ) {

                LanguageButton(
                    text = "Español",
                    selected =
                        language ==
                                OutputLanguage.SPANISH,
                    enabled = true,

                    onClick = {

                        language =
                            OutputLanguage.SPANISH

                        translationNote = null
                    },

                    modifier = Modifier.weight(1f)
                )

                LanguageButton(
                    text =
                        if (isPremium) {
                            "English"
                        } else {
                            "English (Premium)"
                        },

                    selected =
                        language ==
                                OutputLanguage.ENGLISH,

                    enabled = isPremium,

                    onClick = {
                        language =
                            OutputLanguage.ENGLISH
                    },

                    modifier = Modifier.weight(1f)
                )
            }

            // =================================================
            // MENSAJE DE TRADUCCIÓN
            // =================================================

            translationNote?.let { note ->

                Spacer(
                    modifier = Modifier.height(4.dp)
                )

                Text(
                    text = note,
                    style =
                        MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    color =
                        MaterialTheme.colorScheme
                            .onSurfaceVariant
                )
            }

            // =================================================
            // TEXTO RECONOCIDO
            // =================================================

            if (isTextVisible) {

                Spacer(
                    modifier = Modifier.height(16.dp)
                )

                Text(
                    text = displayText ?: "Haz una seña…",

                    style =
                        MaterialTheme.typography.displaySmall,

                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,

                    color = when {

                        displayText == null ->
                            MaterialTheme.colorScheme
                                .onSurfaceVariant

                        isUnrecognized ->
                            MaterialTheme.colorScheme.error

                        else ->
                            MaterialTheme.colorScheme.primary
                    }
                )

                originalText?.let { original ->

                    Text(
                        text = "($original)",
                        style =
                            MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        color =
                            MaterialTheme.colorScheme
                                .onSurfaceVariant
                    )
                }

                // Mostrar latencia y distancia DTW.

                val detailLine = listOfNotNull(

                    lastLatencyMillis?.let {
                        "Procesado en $it ms."
                    },

                    lastDetail

                ).joinToString(" ")

                if (detailLine.isNotEmpty()) {

                    Spacer(
                        modifier = Modifier.height(8.dp)
                    )

                    Text(
                        text = detailLine,
                        style =
                            MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                        color =
                            MaterialTheme.colorScheme
                                .onSurfaceVariant
                    )
                }
            }

            Spacer(
                modifier = Modifier.height(16.dp)
            )

            // =================================================
            // BOTONES: TEXTO Y VOZ
            // =================================================

            Row(
                horizontalArrangement =
                    Arrangement.spacedBy(8.dp),

                modifier = Modifier.fillMaxWidth()
            ) {

                OutlinedButton(
                    onClick = {
                        isTextVisible = !isTextVisible
                    },

                    modifier = Modifier.weight(1f)
                ) {

                    Text(
                        if (isTextVisible) {
                            "Ocultar texto"
                        } else {
                            "Mostrar texto"
                        }
                    )
                }

                OutlinedButton(
                    onClick = {

                        isVoiceMuted = !isVoiceMuted

                        if (isVoiceMuted) {
                            ttsManager.stop()
                        }
                    },

                    modifier = Modifier.weight(1f)
                ) {

                    Text(
                        if (isVoiceMuted) {
                            "Activar voz"
                        } else {
                            "Silenciar voz"
                        }
                    )
                }
            }
        }
    }
}

// =====================================================
// BOTÓN DE IDIOMA
// =====================================================

@Composable
private fun LanguageButton(
    text: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {

    if (selected) {

        Button(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier
        ) {
            Text(text)
        }

    } else {

        OutlinedButton(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier
        ) {
            Text(text)
        }
    }
}