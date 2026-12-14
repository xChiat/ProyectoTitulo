package com.example.haptivoice.ui.activities

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import com.example.haptivoice.R
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import com.example.haptivoice.model.AuthState
import com.example.haptivoice.ui.screens.DatosAdicionalesScreen
import com.example.haptivoice.ui.screens.HomeScreen
import com.example.haptivoice.ui.theme.HaptivoiceTheme
import com.example.haptivoice.ui.theme.bg
import com.example.haptivoice.ui.theme.darker_txt
import com.example.haptivoice.ui.theme.icons
import com.example.haptivoice.ui.theme.primary_btn
import com.example.haptivoice.ui.theme.pure_white
import com.example.haptivoice.ui.theme.txt
import com.example.haptivoice.utils.BluetoothManager
import com.example.haptivoice.utils.SessionManager
import com.example.haptivoice.utils.SubscriptionManager
import com.example.haptivoice.utils.TextToSpeechManager
import com.example.haptivoice.viewmodel.AuthViewModel
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.ApiException
import com.google.firebase.auth.FirebaseAuth
import android.util.Log
import com.google.firebase.firestore.FirebaseFirestore

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val auth = FirebaseAuth.getInstance()
        val sessionManager = SessionManager(this)

        val authViewModel = ViewModelProvider(this)[AuthViewModel::class.java]

        val isFirebaseUserLoggedIn = auth.currentUser != null
        val isSessionWithin90Days = sessionManager.isSessionValid()

        if (isFirebaseUserLoggedIn && !isSessionWithin90Days) {
            auth.signOut()
            sessionManager.clearSession()
        }

        val initialSessionState = isFirebaseUserLoggedIn && isSessionWithin90Days

        setContent {
            HaptivoiceTheme {
                val context = LocalContext.current
                val bluetoothManager = remember { BluetoothManager(context.applicationContext) }
                val ttsManager = remember { TextToSpeechManager(context.applicationContext) }
                val subscriptionManager = remember { SubscriptionManager(context.applicationContext) }

//
// =====================================================
// CONEXIÓN DE SUSCRIPCIÓN PREMIUM CON EL MOTOR DE VOZ
// =====================================================
//

                val premiumActive by
                subscriptionManager.isPremium.collectAsState()

                val premiumToken by
                subscriptionManager.purchaseToken.collectAsState()

                LaunchedEffect(premiumActive, premiumToken) {

                    ttsManager.setPremiumAccess(
                        active = premiumActive,
                        purchaseToken = premiumToken
                    )
                }

                DisposableEffect(Unit) {
                    subscriptionManager.start(
                        onError = { msg ->
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    )
                    onDispose {
                        subscriptionManager.close()
                        ttsManager.destroy()
                    }
                }

                val authState by authViewModel.authState.collectAsState()
                var hasOldSession by remember { mutableStateOf(initialSessionState) }


                // ==============================================
                // VOZ DEL PERFIL: FEMENINA O MASCULINA
                // ==============================================
                // Escucha los cambios de preferencias en Firestore
                // y los aplica a Android TTS y Google Cloud Neural2.

                DisposableEffect(hasOldSession, ttsManager) {

                    val uid = auth.currentUser?.uid

                    val voiceListener =
                        if (hasOldSession && uid != null) {

                            FirebaseFirestore.getInstance()
                                .collection("users")
                                .document(uid)
                                .addSnapshotListener { document, error ->

                                    if (error != null) {

                                        Log.e(
                                            "HaptiVoiceTTS",
                                            "Error al consultar la voz",
                                            error
                                        )

                                    } else {

                                        val voiceType =
                                            document?.getString("voiceType")

                                        if (!voiceType.isNullOrBlank()) {

                                            ttsManager.setVoiceFromProfile(
                                                voiceType
                                            )

                                            Log.d(
                                                "HaptiVoiceTTS",
                                                "Preferencia de voz: $voiceType"
                                            )
                                        }
                                    }
                                }

                        } else {
                            null
                        }

                    onDispose {
                        voiceListener?.remove()
                    }
                }

                val googleSignInLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    val task = GoogleSignIn.getSignedInAccountFromIntent(result.data)
                    try {
                        val account = task.getResult(ApiException::class.java)
                        account?.idToken?.let { idToken ->
                            authViewModel.signInWithGoogle(idToken)
                        }
                    } catch (e: ApiException) {
                        Toast.makeText(context, "Error de Google: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }

                when (val state = authState) {
                    is AuthState.SuccessExistingUser -> {
                        LaunchedEffect(Unit) {
                            sessionManager.saveSession()
                            hasOldSession = true
                            authViewModel.resetState()
                        }
                    }
                    is AuthState.Error -> {
                        LaunchedEffect(state.message) {
                            Toast.makeText(context, state.message, Toast.LENGTH_LONG).show()
                            authViewModel.resetState()
                        }
                    }
                    else -> {}
                }

                if (authState is AuthState.SuccessNewUser) {
                    val state = authState as AuthState.SuccessNewUser
                    DatosAdicionalesScreen(
                        onSave = { username, disability, voiceType, acceptedTerms ->

                            authViewModel.saveAdditionalUserData(
                                uid = state.uid,
                                email = state.email,
                                username = username,
                                disability = disability,
                                voiceType = voiceType,
                                acceptedTerms = acceptedTerms
                            )
                        }
                    )
                } else {
                    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                        if (hasOldSession) {
                            HomeScreen(
                                modifier = Modifier.padding(innerPadding),
                                bluetoothManager = bluetoothManager,
                                ttsManager = ttsManager,
                                subscriptionManager = subscriptionManager,
                                onLogout = {
                                    auth.signOut()
                                    sessionManager.clearSession()
                                    hasOldSession = false
                                }
                            )
                        } else {
                            AuthPromptScreen(
                                modifier = Modifier.padding(innerPadding),
                                onGoogleSignIn = { webClientId ->
                                    val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                                        .requestIdToken(webClientId)
                                        .requestEmail()
                                        .build()

                                    val googleClient = GoogleSignIn.getClient(context, gso)
                                    googleClient.signOut().addOnCompleteListener {
                                        googleSignInLauncher.launch(googleClient.signInIntent)
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AuthPromptScreen(
    modifier: Modifier = Modifier,
    onGoogleSignIn: (String) -> Unit = { _ -> }
) {
    val context = LocalContext.current
    val webClientId = stringResource(R.string.default_web_client_id)

    // Esta imagen ya existe dentro del proyecto:
    // res/mipmap-*/ic_launcher_foreground.webp
    // Es el mismo logo oficial en versión transparente.
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(bg)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Image(
            painter = painterResource(R.mipmap.ic_launcher_foreground),
            contentDescription = "Logo de HaptiVoice",
            modifier = Modifier.size(260.dp)
        )

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(30.dp),
            colors = CardDefaults.outlinedCardColors(
                containerColor = pure_white
            ),
            border = BorderStroke(
                width = 1.dp,
                color = icons
            )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Bienvenido a HaptiVoice",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = primary_btn,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "Inicia sesión o regístrate para continuar.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = txt,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(34.dp))

                Button(
                    onClick = {
                        val intent = Intent(context, LogInActivity::class.java)
                        context.startActivity(intent)
                        (context as? MainActivity)?.finish()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(50.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = primary_btn,
                        contentColor = pure_white
                    )
                ) {
                    Text(
                        text = "Iniciar sesión",
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                OutlinedButton(
                    onClick = {
                        val intent = Intent(context, SignUpActivity::class.java)
                        context.startActivity(intent)
                        (context as? MainActivity)?.finish()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(50.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = pure_white,
                        contentColor = primary_btn
                    ),
                    border = BorderStroke(1.dp, primary_btn)
                ) {
                    Text(
                        text = "Registrarse",
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))

                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    thickness = 1.dp,
                    color = icons
                )

                Spacer(modifier = Modifier.height(24.dp))

                OutlinedButton(
                    onClick = { onGoogleSignIn(webClientId) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(50.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = pure_white,
                        contentColor = primary_btn
                    ),
                    border = BorderStroke(1.dp, primary_btn)
                ) {
                    Icon(
                        imageVector = Icons.Default.AccountCircle,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = primary_btn
                    )
                    Spacer(modifier = Modifier.size(8.dp))
                    Text(
                        text = "Iniciar sesión con Google",
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
fun AuthPromptScreenPreview() {
    HaptivoiceTheme {
        AuthPromptScreen(onGoogleSignIn = { _ -> })
    }
}