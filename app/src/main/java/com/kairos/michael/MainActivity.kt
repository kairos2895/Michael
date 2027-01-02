package com.kairos.michael

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.speech.RecognizerIntent
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.kairos.michael.crypto.CryptoEnvelope
import com.kairos.michael.crypto.KeystoreManager
import com.kairos.michael.data.InputValidator
import com.kairos.michael.notifications.LocalNotificationScheduler
import com.kairos.michael.state.AppScreen
import com.kairos.michael.ui.components.MichaelBottomBar
import com.kairos.michael.ui.components.withClearedPassphrase
import com.kairos.michael.ui.screens.CloneScreen
import com.kairos.michael.ui.screens.DeckScreen
import com.kairos.michael.ui.screens.DpoScreen
import com.kairos.michael.ui.screens.ExportImportScreen
import com.kairos.michael.ui.screens.HomeScreen
import com.kairos.michael.ui.screens.LockScreen
import com.kairos.michael.ui.screens.SettingsScreen
import com.kairos.michael.ui.theme.MichaelTheme

class MainActivity : ComponentActivity() {

    private val controller get() = (application as MichaelApplication).controller

    private var pendingExportPassphrase: CharArray? = null
    private var pendingImportPassphrase: CharArray? = null
    private var pendingSyncConfigPassphrase: CharArray? = null
    private var onVoiceResult: ((String) -> Unit)? = null
    private var authCancellation: CancellationSignal? = null
    private var pendingPreparedCipher: KeystoreManager.PreparedCipher? = null

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Local scheduler checks permission before posting. */ }

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        controller.endSystemPickerGrace()
        val pass = pendingExportPassphrase
        pendingExportPassphrase = null
        if (uri != null && pass != null) {
            controller.exportEncryptedToUri(uri, pass)
        } else {
            CryptoEnvelope.zeroize(pass)
        }
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        controller.endSystemPickerGrace()
        val pass = pendingImportPassphrase
        pendingImportPassphrase = null
        if (uri != null && pass != null) {
            controller.importEncryptedFromUri(uri, pass)
        } else {
            CryptoEnvelope.zeroize(pass)
        }
    }

    private val syncConfigImportLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        controller.endSystemPickerGrace()
        val pass = pendingSyncConfigPassphrase
        pendingSyncConfigPassphrase = null
        if (uri != null && pass != null) {
            controller.importSyncConfigFromUri(uri, pass)
        } else {
            CryptoEnvelope.zeroize(pass)
        }
    }

    private val deviceCredentialLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            controller.unlockUnauthenticated()
        }
    }

    private val voiceInputLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        controller.endSystemPickerGrace()
        val cb = onVoiceResult
        onVoiceResult = null
        if (result.resultCode == Activity.RESULT_OK && cb != null) {
            val matches = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val text = matches?.firstOrNull().orEmpty().trim().take(InputValidator.MAX_ANSWER_LEN)
            if (text.isNotEmpty()) cb(text)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Block screenshots, screen recording, and recents thumbnails.
        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        // Hide non-system overlay windows (tapjacking defense) on Android 12+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            window.setHideOverlayWindows(true)
        }
        window.decorView.findViewById<View>(android.R.id.content)?.filterTouchesWhenObscured = true

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        consumeDeckIntent(intent)
        requestNotificationPermissionIfNeeded()

        setContent {
            MichaelTheme {
                val state by controller.uiState.collectAsState()

                // Wipe any pending SAF passphrases or voice callback the instant the vault locks.
                LaunchedEffect(state.isLocked) {
                    if (state.isLocked) {
                        clearPendingPassphrases()
                        onVoiceResult = null
                    }
                }

                // Navigate back to Home from subscreens instead of exiting the app.
                BackHandler(enabled = !state.isLocked && state.screen != AppScreen.HOME) {
                    controller.navigate(AppScreen.HOME)
                }

                val showBottomBar = !state.isLocked && state.screen != AppScreen.DECK

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    bottomBar = {
                        if (showBottomBar) {
                            MichaelBottomBar(
                                activeScreen = state.screen,
                                onNavigate = { controller.navigate(it) }
                            )
                        }
                    }
                ) { innerPadding ->
                    val mod = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding)
                        .imePadding()

                    val viewKey = if (state.isLocked) "LOCK" else state.screen.name
                    AnimatedContent(
                        targetState = viewKey,
                        transitionSpec = {
                            if (targetState == "LOCK") {
                                // Instant transition on lock so zeroed unlocked UI never flashes.
                                EnterTransition.None togetherWith ExitTransition.None
                            } else {
                                (fadeIn(tween(240)) + slideInVertically(
                                    animationSpec = tween(280, easing = FastOutSlowInEasing)
                                ) { it / 28 }) togetherWith
                                    (fadeOut(tween(170)) + slideOutVertically(tween(170)) { -it / 40 })
                            }
                        },
                        label = "screenTransition"
                    ) { target ->
                        if (target == "LOCK") {
                            LockScreen(
                                modifier = mod,
                                isBusy = state.isBusy,
                                errorMessage = state.errorMessage,
                                isDeviceSecure = isDeviceSecure(),
                                onUnlockClick = { requestDeviceUnlock() },
                                onBypassWhenNoDeviceLock = {
                                    if (!isDeviceSecure()) {
                                        controller.unlockUnauthenticated()
                                    }
                                }
                            )
                        } else {
                            when (AppScreen.valueOf(target)) {
                                AppScreen.HOME -> HomeScreen(
                                    modifier = mod,
                                    state = state,
                                    onStartOne = { controller.startDeck(1) },
                                    onStartTen = { controller.startDeck(10) },
                                    onOpenDpo = { controller.navigate(AppScreen.DPO) },
                                    onOpenClone = { controller.navigate(AppScreen.CLONE) },
                                    onOpenExport = { controller.navigate(AppScreen.EXPORT_IMPORT) },
                                    onOpenSettings = { controller.navigate(AppScreen.SETTINGS) },
                                    onSwitchPersona = { controller.switchPersona(it) },
                                    onLockNow = { controller.lockNow() },
                                    onDismissMessage = { controller.clearMessages() }
                                )

                                AppScreen.DECK -> DeckScreen(
                                    modifier = mod,
                                    state = state,
                                    onSubmit = { prompt, text, opts, conf ->
                                        controller.submitAnswer(prompt, text, opts, conf)
                                    },
                                    onSubmitFollowUp = { controller.submitFollowUp(it) },
                                    onSkipFollowUp = { controller.skipFollowUp() },
                                    onSkipPrompt = { controller.skipCurrentPrompt() },
                                    onVoiceInput = { cb -> launchVoiceInput(cb) },
                                    onDismissMessage = { controller.clearMessages() },
                                    onBack = { controller.navigate(AppScreen.HOME) },
                                    onRunAnotherTen = { controller.startDeck(10) }
                                )

                                AppScreen.DPO -> DpoScreen(
                                    modifier = mod,
                                    state = state,
                                    onSavePair = { p, a, b, chosen, rejected, onSaved ->
                                        controller.saveDpoPair(p, a, b, chosen, rejected, onSaved)
                                    },
                                    onDismissMessage = { controller.clearMessages() },
                                    onBack = { controller.navigate(AppScreen.HOME) }
                                )

                                AppScreen.CLONE -> CloneScreen(
                                    modifier = mod,
                                    state = state,
                                    onSaveAdapterMeta = { ver, hash ->
                                        controller.updateAdapterMetadata(ver, hash)
                                    },
                                    onDismissMessage = { controller.clearMessages() },
                                    onBack = { controller.navigate(AppScreen.HOME) }
                                )

                                AppScreen.EXPORT_IMPORT -> ExportImportScreen(
                                    modifier = mod,
                                    state = state,
                                    onConfigureAutoSync = { cid, csecHandle, rtHandle, pubKeyB64, hour, passHandle, onOk ->
                                        withClearedPassphrase(csecHandle) { csec ->
                                            withClearedPassphrase(rtHandle) { rt ->
                                                withClearedPassphrase(passHandle) { pass ->
                                                    controller.configureAutoSync(cid, csec, rt, pubKeyB64, hour, pass, onOk)
                                                }
                                            }
                                        }
                                    },
                                    onStageAndSyncNow = { handle ->
                                        withClearedPassphrase(handle) { pass ->
                                            controller.stageAndSyncNow(pass)
                                        }
                                    },
                                    onImportSyncConfig = { handle ->
                                        withClearedPassphrase(handle) { pass ->
                                            try {
                                                InputValidator.validatePassphrase(pass)
                                            } catch (e: IllegalArgumentException) {
                                                controller.showError(e.message ?: "Invalid passphrase.")
                                                return@withClearedPassphrase
                                            }
                                            val copy = pass.copyOf()
                                            clearPendingPassphrases()
                                            pendingSyncConfigPassphrase = copy
                                            controller.beginSystemPickerGrace()
                                            try {
                                                syncConfigImportLauncher.launch(arrayOf("*/*"))
                                            } catch (_: Exception) {
                                                controller.endSystemPickerGrace()
                                                clearPendingPassphrases()
                                                controller.showError("No file picker available to open sync config.")
                                            }
                                        }
                                    },
                                    onDisconnectSync = { controller.disconnectAutoSync() },
                                    onRefreshSync = { controller.refreshSyncStatus(checkDriveNow = true) },
                                    onExport = { handle ->
                                        withClearedPassphrase(handle) { pass ->
                                            try {
                                                InputValidator.validatePassphrase(pass)
                                            } catch (e: IllegalArgumentException) {
                                                controller.showError(e.message ?: "Invalid passphrase.")
                                                return@withClearedPassphrase
                                            }
                                            val copy = pass.copyOf()
                                            clearPendingPassphrases()
                                            pendingExportPassphrase = copy
                                            controller.beginSystemPickerGrace()
                                            val tag = CryptoEnvelope.randomBytes(4)
                                                .joinToString("") { "%02x".format(it) }
                                            try {
                                                exportLauncher.launch("michael_export_$tag.jsonl.enc")
                                            } catch (_: Exception) {
                                                controller.endSystemPickerGrace()
                                                clearPendingPassphrases()
                                                controller.showError("No file picker available to save export.")
                                            }
                                        }
                                    },
                                    onImport = { handle ->
                                        withClearedPassphrase(handle) { pass ->
                                            try {
                                                InputValidator.validatePassphrase(pass)
                                            } catch (e: IllegalArgumentException) {
                                                controller.showError(e.message ?: "Invalid passphrase.")
                                                return@withClearedPassphrase
                                            }
                                            val copy = pass.copyOf()
                                            clearPendingPassphrases()
                                            pendingImportPassphrase = copy
                                            controller.beginSystemPickerGrace()
                                            try {
                                                importLauncher.launch(arrayOf("*/*"))
                                            } catch (_: Exception) {
                                                controller.endSystemPickerGrace()
                                                clearPendingPassphrases()
                                                controller.showError("No file picker available to open import.")
                                            }
                                        }
                                    },
                                    onDismissMessage = { controller.clearMessages() },
                                    onBack = { controller.navigate(AppScreen.HOME) }
                                )

                                AppScreen.SETTINGS -> SettingsScreen(
                                    modifier = mod,
                                    state = state,
                                    hardwareBoundLock = isHardwareBoundLockActive() && state.isKeyAuthBound,
                                    onUpdatePrefs = { controller.updatePreferences(it) },
                                    onCreatePersona = { name, id, onCreated ->
                                        controller.createPersona(name, id, onCreated)
                                    },
                                    onWipePersona = { controller.wipeActivePersona() },
                                    onTestNotification = {
                                        LocalNotificationScheduler.showReflectionNotification(applicationContext)
                                    },
                                    onDismissMessage = { controller.clearMessages() },
                                    onBack = { controller.navigate(AppScreen.HOME) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeDeckIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val canAutoUnlock = !isHardwareBoundLockActive() &&
            (!isDeviceSecure() || !controller.uiState.value.preferences.requireDeviceAuth)
        controller.onEnterForeground(canAutoUnlockWithoutAuth = canAutoUnlock)
    }

    override fun onStop() {
        super.onStop()
        authCancellation?.cancel()
        authCancellation = null
        pendingPreparedCipher = null
        controller.onEnterBackground()
    }

    override fun onDestroy() {
        clearPendingPassphrases()
        pendingPreparedCipher = null
        onVoiceResult = null
        super.onDestroy()
    }

    private fun clearPendingPassphrases() {
        CryptoEnvelope.zeroize(pendingExportPassphrase)
        pendingExportPassphrase = null
        CryptoEnvelope.zeroize(pendingImportPassphrase)
        pendingImportPassphrase = null
        CryptoEnvelope.zeroize(pendingSyncConfigPassphrase)
        pendingSyncConfigPassphrase = null
    }

    private fun consumeDeckIntent(intent: Intent?) {
        val mode = intent?.getIntExtra(LocalNotificationScheduler.EXTRA_DECK_MODE, -1) ?: -1
        if (mode == LocalNotificationScheduler.MODE_ONE || mode == LocalNotificationScheduler.MODE_TEN) {
            intent?.removeExtra(LocalNotificationScheduler.EXTRA_DECK_MODE)
            controller.setPendingDeckMode(mode)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun isDeviceSecure(): Boolean {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        return km.isDeviceSecure
    }

    private fun isHardwareBoundLockActive(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && isDeviceSecure()

    @Suppress("DEPRECATION")
    private fun requestDeviceUnlock() {
        if (!isDeviceSecure()) return
        // Ignore duplicate taps while a biometric prompt is already active.
        if (authCancellation != null) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val prepared = try {
                KeystoreManager.prepareCipherForAuth(applicationContext)
            } catch (_: Exception) {
                controller.showError("Hardware keystore could not prepare unlock cipher.")
                return
            }
            val cancel = CancellationSignal()
            authCancellation = cancel
            val prompt = BiometricPrompt.Builder(this)
                .setTitle("Unlock Michael")
                .setSubtitle("Hardware-verified decryption of your vault")
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL
                )
                .build()
            prompt.authenticate(
                BiometricPrompt.CryptoObject(prepared.cipher),
                cancel,
                ContextCompat.getMainExecutor(this),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        authCancellation = null
                        val authedCipher = result?.cryptoObject?.cipher
                        if (authedCipher == null) {
                            controller.showError("Hardware authentication cipher missing.")
                            return
                        }
                        try {
                            val dek = KeystoreManager.completeUnlockWithCipher(
                                applicationContext,
                                authedCipher,
                                prepared.isNewDek
                            )
                            controller.unlockWithAuthenticatedDek(dek)
                        } catch (e: Exception) {
                            controller.showError("Failed to unwrap master key (${e.javaClass.simpleName}).")
                        }
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        authCancellation = null
                        if (errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED &&
                            errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                        ) {
                            controller.showError(errString?.toString() ?: "Authentication failed.")
                        }
                    }

                    override fun onAuthenticationFailed() {
                        // Biometric did not match; system prompt allows retry cleanly.
                    }
                }
            )
            return
        }

        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            val cancel = CancellationSignal()
            authCancellation = cancel
            val prompt = BiometricPrompt.Builder(this)
                .setTitle("Unlock Michael")
                .setSubtitle("Your encrypted personality vault")
                .setDeviceCredentialAllowed(true)
                .build()
            prompt.authenticate(
                cancel,
                ContextCompat.getMainExecutor(this),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        authCancellation = null
                        controller.unlockUnauthenticated()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        authCancellation = null
                        if (errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED) {
                            controller.showError(errString?.toString() ?: "Authentication failed.")
                        }
                    }
                }
            )
            return
        }

        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        val intent = km.createConfirmDeviceCredentialIntent(
            "Unlock Michael",
            "Verify to decrypt your private reflection vault"
        )
        if (intent != null) {
            deviceCredentialLauncher.launch(intent)
        }
    }

    private fun launchVoiceInput(onResult: (String) -> Unit) {
        onVoiceResult = onResult
        controller.beginSystemPickerGrace()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak naturally — offline preferred")
        }
        try {
            voiceInputLauncher.launch(intent)
        } catch (_: Exception) {
            controller.endSystemPickerGrace()
            onVoiceResult = null
            controller.showError("No speech recognizer installed on this device.")
        }
    }
}
