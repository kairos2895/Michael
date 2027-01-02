package com.kairos.michael.state

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.kairos.michael.crypto.CryptoEnvelope
import com.kairos.michael.crypto.KeySecurityLevel
import com.kairos.michael.crypto.KeystoreManager
import com.kairos.michael.crypto.SyncCrypto
import com.kairos.michael.sync.CredsLoadResult
import com.kairos.michael.sync.SyncCredentials
import com.kairos.michael.sync.SyncCredentialsStore
import com.kairos.michael.sync.SyncJobService
import com.kairos.michael.sync.SyncStatus
import com.kairos.michael.data.EncryptedVaultStore
import com.kairos.michael.data.InputValidator
import com.kairos.michael.data.PersonalityPromptBank
import com.kairos.michael.inference.CloneInferenceEngine
import com.kairos.michael.inference.UnpluggedInferenceEngine
import com.kairos.michael.model.AppPreferences
import com.kairos.michael.model.DpoPairRecord
import com.kairos.michael.model.PersonaProfile
import com.kairos.michael.model.PersonaRegistry
import com.kairos.michael.model.PersonalityAxis
import com.kairos.michael.model.PromptItem
import com.kairos.michael.model.ResponseRecord
import com.kairos.michael.model.VaultData
import com.kairos.michael.notifications.LocalNotificationScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

enum class AppScreen {
    HOME,
    DECK,
    DPO,
    CLONE,
    EXPORT_IMPORT,
    SETTINGS
}

data class ActiveDeckState(
    val targetCount: Int,
    val prompts: List<PromptItem>,
    val currentIndex: Int = 0,
    val answeredInSession: Int = 0,
    val followUpPrompt: String? = null,
    val lastSavedRecordId: String? = null,
    val completed: Boolean = false
)

data class MichaelUiState(
    val isLocked: Boolean = true,
    val screen: AppScreen = AppScreen.HOME,
    val isBusy: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val preferences: AppPreferences = AppPreferences(),
    val personas: List<PersonaProfile> = emptyList(),
    val activePersonaId: String = PersonaProfile.DEFAULT_ID,
    val answerCount: Int = 0,
    val dpoCount: Int = 0,
    val holdoutCount: Int = 0,
    val answersSinceExport: Int = 0,
    val axisCoverage: Map<PersonalityAxis, Int> = emptyMap(),
    val activeDeck: ActiveDeckState? = null,
    val securityLevel: KeySecurityLevel = KeySecurityLevel.TEE,
    val isKeyAuthBound: Boolean = false,
    val syncStatus: SyncStatus = SyncStatus(),
    val syncConfigured: Boolean = false,
    val pendingNotificationDeckMode: Int? = null,
    val inferenceEngineLabel: String = "Offline vault mode"
)

/**
 * Single KISS application controller backed by StateFlow.
 * Security & concurrency guarantees:
 * - Never auto-unlocks in init() (safe when woken by BroadcastReceiver / JobService).
 * - All vault/persona mutations are serialized via [vaultMutex].
 * - [sessionEpoch] + cancelled [sessionJob] guarantee no in-flight coroutine can ever restore
 *   decrypted state or reload the Master DEK after [lockNow].
 * - Uses monotonic [SystemClock.elapsedRealtime] + delayed background timer to lock/zeroize
 *   RAM even while the app remains in background.
 * - Zero dead decrypted record lists retained in UI state.
 */
class MichaelController(private val appContext: Context) {

    private val store = EncryptedVaultStore(appContext)
    private val inferenceEngine: CloneInferenceEngine = UnpluggedInferenceEngine()
    private val vaultMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var sessionEpoch: Long = 0L
    private var sessionJob: Job = SupervisorJob()
    private var sessionScope = CoroutineScope(sessionJob + Dispatchers.Main.immediate)

    private var currentVault: VaultData? = null
    private var backgroundedAtElapsedMs: Long = 0L
    private var suppressAutoLockUntilElapsedMs: Long = 0L

    private val backgroundLockRunnable = Runnable {
        if (SystemClock.elapsedRealtime() >= suppressAutoLockUntilElapsedMs) {
            lockNow()
        }
    }

    private val initialPrefs = EncryptedVaultStore.loadPreferences(appContext)
    private val _uiState = MutableStateFlow(
        MichaelUiState(
            isLocked = true,
            preferences = initialPrefs,
            inferenceEngineLabel = inferenceEngine.engineLabel
        )
    )
    val uiState: StateFlow<MichaelUiState> = _uiState.asStateFlow()

    private fun resetSessionScope(): Pair<Long, CoroutineScope> {
        sessionJob.cancel()
        val nextJob = SupervisorJob()
        sessionJob = nextJob
        sessionScope = CoroutineScope(nextJob + Dispatchers.Main.immediate)
        val epoch = ++sessionEpoch
        return epoch to sessionScope
    }

    /**
     * Temporarily suppresses background auto-lock for up to 120s while a user-initiated
     * system SAF file picker is on screen. Always cleared immediately on picker callback.
     */
    fun beginSystemPickerGrace() {
        suppressAutoLockUntilElapsedMs = SystemClock.elapsedRealtime() + 120_000L
        mainHandler.removeCallbacks(backgroundLockRunnable)
        mainHandler.postDelayed(backgroundLockRunnable, 120_000L)
    }

    fun endSystemPickerGrace() {
        suppressAutoLockUntilElapsedMs = 0L
    }

    fun setPendingDeckMode(mode: Int?) {
        val valid = when (mode) {
            LocalNotificationScheduler.MODE_ONE,
            LocalNotificationScheduler.MODE_TEN -> mode
            else -> null
        }
        if (valid == null) return
        _uiState.update { it.copy(pendingNotificationDeckMode = valid) }
        if (!_uiState.value.isLocked && currentVault != null) {
            consumePendingDeckIfAny()
        }
    }

    private fun consumePendingDeckIfAny() {
        val mode = _uiState.value.pendingNotificationDeckMode ?: return
        _uiState.update { it.copy(pendingNotificationDeckMode = null) }
        startDeck(mode)
    }

    fun onEnterBackground() {
        val now = SystemClock.elapsedRealtime()
        backgroundedAtElapsedMs = now
        val delayMs = _uiState.value.preferences.autoLockSeconds.coerceIn(0, 300) * 1000L
        val effectiveDelayMs = if (now < suppressAutoLockUntilElapsedMs) {
            maxOf(delayMs, suppressAutoLockUntilElapsedMs - now)
        } else {
            delayMs
        }
        mainHandler.removeCallbacks(backgroundLockRunnable)
        if (effectiveDelayMs == 0L) {
            lockNow()
        } else {
            mainHandler.postDelayed(backgroundLockRunnable, effectiveDelayMs)
        }
    }

    fun onEnterForeground(canAutoUnlockWithoutAuth: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now < suppressAutoLockUntilElapsedMs) {
            return
        }
        mainHandler.removeCallbacks(backgroundLockRunnable)
        if (backgroundedAtElapsedMs > 0L && !_uiState.value.isLocked) {
            val elapsedSec = (now - backgroundedAtElapsedMs) / 1000L
            if (elapsedSec >= _uiState.value.preferences.autoLockSeconds) {
                lockNow()
            }
        }
        backgroundedAtElapsedMs = 0L
        if (_uiState.value.isLocked && canAutoUnlockWithoutAuth) {
            unlockUnauthenticated()
        }
    }

    fun onAppTrimmed() {
        if (SystemClock.elapsedRealtime() < suppressAutoLockUntilElapsedMs) return
        if (!_uiState.value.isLocked) {
            lockNow()
        }
    }

    /**
     * Immediately cancels all in-flight session coroutines, clears decrypted state from RAM,
     * unloads inference buffers, and zeroizes the Master DEK.
     */
    fun lockNow() {
        mainHandler.removeCallbacks(backgroundLockRunnable)
        suppressAutoLockUntilElapsedMs = 0L
        backgroundedAtElapsedMs = 0L
        resetSessionScope()
        currentVault = null
        inferenceEngine.unload()
        store.lockAndZeroize()
        _uiState.update {
            it.copy(
                isLocked = true,
                isBusy = false,
                screen = AppScreen.HOME,
                activeDeck = null,
                activePersonaId = PersonaProfile.DEFAULT_ID,
                answerCount = 0,
                dpoCount = 0,
                holdoutCount = 0,
                answersSinceExport = 0,
                axisCoverage = emptyMap(),
                personas = emptyList(),
                statusMessage = null,
                errorMessage = null
            )
        }
    }

    /**
     * Unlocks using an already-authenticated Master DEK unwrapped via BiometricPrompt.CryptoObject
     * (API 30+). Immediately zeroizes the caller's [dek] buffer.
     */
    fun unlockWithAuthenticatedDek(dek: ByteArray) {
        val copy = dek.copyOf()
        CryptoEnvelope.zeroize(dek)
        val (epoch, scope) = resetSessionScope()
        val storeGen = store.currentLockGeneration()
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        if (!store.installMasterDekIfUnchanged(copy, storeGen)) return@withLock null
                        val registry = store.loadRegistry()
                        val vault = store.loadVault(registry.activePersonaId)
                        Triple(registry, vault, KeystoreManager.securityLevel() to KeystoreManager.isKeyAuthBound())
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                currentVault = loaded.second
                applyLoadedState(loaded.first.personas, loaded.first.activePersonaId, loaded.second, loaded.third.first, loaded.third.second)
                consumePendingDeckIfAny()
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    store.lockAndZeroize()
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            isLocked = true,
                            errorMessage = "Could not decrypt local vault. Verify device lock or restore from backup."
                        )
                    }
                }
            } finally {
                CryptoEnvelope.zeroize(copy)
            }
        }
    }

    /**
     * Legacy unlock path for API 26-29 or devices with no screen lock configured.
     */
    fun unlockUnauthenticated() {
        val (epoch, scope) = resetSessionScope()
        val storeGen = store.currentLockGeneration()
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val dek = KeystoreManager.loadOrCreateMasterDekUnauthenticated(appContext)
                        val installed = try {
                            store.installMasterDekIfUnchanged(dek, storeGen)
                        } finally {
                            CryptoEnvelope.zeroize(dek)
                        }
                        if (!installed) return@withLock null
                        val registry = store.loadRegistry()
                        val vault = store.loadVault(registry.activePersonaId)
                        Triple(registry, vault, KeystoreManager.securityLevel() to KeystoreManager.isKeyAuthBound())
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                currentVault = loaded.second
                applyLoadedState(loaded.first.personas, loaded.first.activePersonaId, loaded.second, loaded.third.first, loaded.third.second)
                consumePendingDeckIfAny()
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    store.lockAndZeroize()
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            isLocked = true,
                            errorMessage = "Could not open vault. Hardware keystore may be unavailable or reset."
                        )
                    }
                }
            }
        }
    }

    fun showError(message: String) {
        _uiState.update { it.copy(errorMessage = message, statusMessage = null) }
    }

    fun navigate(screen: AppScreen) {
        if (_uiState.value.isLocked) return
        _uiState.update { it.copy(screen = screen, errorMessage = null, statusMessage = null) }
    }

    fun clearMessages() {
        _uiState.update { it.copy(statusMessage = null, errorMessage = null) }
    }

    fun startDeck(count: Int) {
        val vault = currentVault ?: return
        val safeCount = count.coerceIn(1, 10)
        val deckPrompts = PersonalityPromptBank.pickBalancedDeck(
            existingResponses = vault.responses,
            skippedPromptIds = vault.skippedPromptIds,
            count = safeCount
        )
        _uiState.update {
            it.copy(
                screen = AppScreen.DECK,
                activeDeck = ActiveDeckState(targetCount = safeCount, prompts = deckPrompts),
                statusMessage = null,
                errorMessage = null
            )
        }
    }

    fun submitAnswer(
        prompt: PromptItem,
        answerText: String,
        selectedOptions: List<String>,
        confidence: Int
    ) {
        if (_uiState.value.isLocked || _uiState.value.isBusy) return
        val trimmed = answerText.trim().take(InputValidator.MAX_ANSWER_LEN)
        if (trimmed.isEmpty() && selectedOptions.isEmpty()) {
            _uiState.update { it.copy(errorMessage = "Type a quick reply or pick an option first.") }
            return
        }
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val vault = currentVault ?: return@withLock null
                        val deck = _uiState.value.activeDeck ?: return@withLock null
                        val record = ResponseRecord(
                            id = "ans_${UUID.randomUUID().toString().replace("-", "").take(20)}",
                            personaId = vault.personaId,
                            promptId = prompt.id,
                            axis = prompt.axis.id,
                            contextTag = prompt.contextTag,
                            format = prompt.format.id,
                            question = prompt.question,
                            answerText = trimmed,
                            selectedOptions = selectedOptions.take(InputValidator.MAX_SELECTED_OPTIONS).map { it.take(200) },
                            confidence = confidence.coerceIn(1, 5),
                            isHoldout = PersonalityPromptBank.isHoldoutPrompt(vault.personaId, prompt.id),
                            createdAtMs = System.currentTimeMillis()
                        )
                        val updated = vault.copy(
                            responses = vault.responses + record,
                            skippedPromptIds = vault.skippedPromptIds - prompt.id
                        )
                        store.saveVault(updated)
                        val triggerFollowUp = prompt.followUpIfShort != null &&
                            trimmed.isNotEmpty() &&
                            trimmed.length < 48 &&
                            selectedOptions.isEmpty()
                        val nextDeck = if (triggerFollowUp) {
                            deck.copy(
                                answeredInSession = deck.answeredInSession + 1,
                                followUpPrompt = prompt.followUpIfShort,
                                lastSavedRecordId = record.id
                            )
                        } else {
                            advanceDeck(deck.copy(answeredInSession = deck.answeredInSession + 1))
                        }
                        updated to nextDeck
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                currentVault = result.first
                applyLoadedState(_uiState.value.personas, result.first.personaId, result.first, _uiState.value.securityLevel)
                _uiState.update { it.copy(activeDeck = result.second, errorMessage = null) }
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = "Could not save response.") }
                }
            }
        }
    }

    fun submitFollowUp(followUpAnswer: String) {
        if (_uiState.value.isLocked || _uiState.value.isBusy) return
        val cleaned = followUpAnswer.trim().take(InputValidator.MAX_ANSWER_LEN)
        if (cleaned.isEmpty()) {
            skipFollowUp()
            return
        }
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val vault = currentVault ?: return@withLock null
                        val deck = _uiState.value.activeDeck ?: return@withLock null
                        val targetId = deck.lastSavedRecordId ?: return@withLock null
                        val updatedResponses = vault.responses.map { rec ->
                            if (rec.id == targetId) {
                                rec.copy(followUpQuestion = deck.followUpPrompt, followUpAnswer = cleaned)
                            } else rec
                        }
                        val updated = vault.copy(responses = updatedResponses)
                        store.saveVault(updated)
                        updated to advanceDeck(deck)
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                currentVault = result.first
                applyLoadedState(_uiState.value.personas, result.first.personaId, result.first, _uiState.value.securityLevel)
                _uiState.update { it.copy(activeDeck = result.second, errorMessage = null) }
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = "Could not save follow-up.") }
                }
            }
        }
    }

    fun skipFollowUp() {
        if (_uiState.value.isLocked || _uiState.value.isBusy) return
        val deck = _uiState.value.activeDeck ?: return
        _uiState.update { it.copy(activeDeck = advanceDeck(deck)) }
    }

    fun skipCurrentPrompt() {
        if (_uiState.value.isLocked || _uiState.value.isBusy) return
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val vault = currentVault ?: return@withLock null
                        val deck = _uiState.value.activeDeck ?: return@withLock null
                        val prompt = deck.prompts.getOrNull(deck.currentIndex) ?: return@withLock null
                        val updated = vault.copy(skippedPromptIds = vault.skippedPromptIds + prompt.id)
                        store.saveVault(updated)
                        updated to advanceDeck(deck)
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                currentVault = result.first
                applyLoadedState(_uiState.value.personas, result.first.personaId, result.first, _uiState.value.securityLevel)
                _uiState.update { it.copy(activeDeck = result.second, errorMessage = null) }
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = "Could not skip prompt.") }
                }
            }
        }
    }

    private fun advanceDeck(deck: ActiveDeckState): ActiveDeckState {
        val nextIndex = deck.currentIndex + 1
        return if (nextIndex >= deck.prompts.size) {
            deck.copy(currentIndex = nextIndex, followUpPrompt = null, lastSavedRecordId = null, completed = true)
        } else {
            deck.copy(currentIndex = nextIndex, followUpPrompt = null, lastSavedRecordId = null, completed = false)
        }
    }

    fun saveDpoPair(
        prompt: String,
        candidateA: String,
        candidateB: String,
        chosenText: String,
        rejectedText: String,
        onSaved: () -> Unit
    ) {
        if (_uiState.value.isLocked || _uiState.value.isBusy) return
        val p = prompt.trim().take(InputValidator.MAX_QUESTION_LEN)
        val c = chosenText.trim().take(InputValidator.MAX_DPO_TEXT_LEN)
        val r = rejectedText.trim().take(InputValidator.MAX_DPO_TEXT_LEN)
        if (p.isEmpty() || c.isEmpty() || r.isEmpty() || c == r) {
            _uiState.update {
                it.copy(errorMessage = "Provide a prompt and two distinct replies (chosen vs rejected).")
            }
            return
        }
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val vault = currentVault ?: return@withLock null
                        val pair = DpoPairRecord(
                            id = "dpo_${UUID.randomUUID().toString().replace("-", "").take(20)}",
                            personaId = vault.personaId,
                            prompt = p,
                            candidateA = candidateA.trim().take(InputValidator.MAX_DPO_TEXT_LEN),
                            candidateB = candidateB.trim().take(InputValidator.MAX_DPO_TEXT_LEN),
                            chosen = c,
                            rejected = r,
                            source = "mobile_manual",
                            createdAtMs = System.currentTimeMillis()
                        )
                        val next = vault.copy(dpoPairs = vault.dpoPairs + pair)
                        store.saveVault(next)
                        next
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                currentVault = updated
                applyLoadedState(_uiState.value.personas, updated.personaId, updated, _uiState.value.securityLevel)
                _uiState.update { it.copy(statusMessage = "Saved preference pair to encrypted vault.") }
                onSaved()
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = "Could not save preference pair.") }
                }
            }
        }
    }

    fun createPersona(rawName: String, rawId: String, onCreated: () -> Unit) {
        if (_uiState.value.isLocked || _uiState.value.isBusy) return
        val displayName = InputValidator.sanitizeDisplayName(rawName)
        val personaId = InputValidator.normalizePersonaId(rawId.ifBlank { displayName })
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val reg = store.loadRegistry()
                        if (reg.personas.size >= InputValidator.MAX_PERSONAS) {
                            throw IllegalArgumentException("Persona limit reached (${InputValidator.MAX_PERSONAS}).")
                        }
                        if (reg.personas.any { it.personaId == personaId }) {
                            throw IllegalArgumentException("Persona ID '$personaId' already exists.")
                        }
                        val created = PersonaProfile(
                            personaId = personaId,
                            displayName = displayName,
                            createdAtMs = System.currentTimeMillis()
                        )
                        val updatedList = reg.personas + created
                        val newVault = VaultData(personaId = personaId)
                        store.saveRegistry(PersonaRegistry(updatedList, personaId))
                        store.saveVault(newVault)
                        updatedList to newVault
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                currentVault = res.second
                applyLoadedState(res.first, personaId, res.second, _uiState.value.securityLevel)
                _uiState.update { it.copy(activeDeck = null, statusMessage = "Created isolated persona '$displayName'.") }
                onCreated()
            } catch (e: IllegalArgumentException) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = e.message) }
                }
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = "Failed to create persona.") }
                }
            }
        }
    }

    fun switchPersona(personaId: String) {
        if (_uiState.value.isLocked || _uiState.value.isBusy) return
        if (!InputValidator.isValidPersonaId(personaId)) return
        if (personaId == _uiState.value.activePersonaId) return
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val reg = store.loadRegistry()
                        if (reg.personas.none { it.personaId == personaId }) return@withLock null
                        val loaded = store.loadVault(personaId)
                        store.saveRegistry(reg.copy(activePersonaId = personaId))
                        reg.personas to loaded
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                currentVault = res.second
                applyLoadedState(res.first, personaId, res.second, _uiState.value.securityLevel)
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = "Failed to switch persona.") }
                }
            }
        }
    }

    fun wipeActivePersona() {
        if (_uiState.value.isLocked || _uiState.value.isBusy) return
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val reg = store.loadRegistry()
                        val targetId = reg.activePersonaId
                        store.deletePersonaVault(targetId)
                        val remaining = reg.personas.filterNot { it.personaId == targetId }.ifEmpty {
                            listOf(
                                PersonaProfile(
                                    personaId = PersonaProfile.DEFAULT_ID,
                                    displayName = "Me",
                                    createdAtMs = System.currentTimeMillis()
                                )
                            )
                        }
                        val nextId = remaining.first().personaId
                        val nextVault = store.loadVault(nextId)
                        store.saveRegistry(PersonaRegistry(remaining, nextId))
                        Triple(remaining, nextId, nextVault)
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                currentVault = res.third
                applyLoadedState(res.first, res.second, res.third, _uiState.value.securityLevel)
                _uiState.update { it.copy(activeDeck = null, statusMessage = "Persona data wiped.") }
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = "Failed to wipe persona.") }
                }
            }
        }
    }

    fun exportEncryptedToUri(uri: Uri, passphrase: CharArray) {
        if (_uiState.value.isLocked || currentVault == null) {
            CryptoEnvelope.zeroize(passphrase)
            _uiState.update { it.copy(errorMessage = "Vault locked before export completed. Please unlock and retry.") }
            return
        }
        val passCopy = passphrase.copyOf()
        CryptoEnvelope.zeroize(passphrase)
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null, statusMessage = null) }
        scope.launch {
            try {
                InputValidator.validatePassphrase(passCopy)
                val res = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val vault = currentVault ?: return@withLock null
                        val reg = store.loadRegistry()
                        val envelope = store.exportPersonaEnvelope(vault, passCopy)
                        try {
                            val outStream = appContext.contentResolver.openOutputStream(uri, "wt")
                                ?: throw IllegalStateException("Could not open destination.")
                            outStream.use {
                                it.write(envelope)
                                it.flush()
                            }
                        } finally {
                            CryptoEnvelope.zeroize(envelope)
                        }
                        val updatedPersonas = reg.personas.map { p ->
                            if (p.personaId == vault.personaId) {
                                p.copy(
                                    lastExportAtMs = System.currentTimeMillis(),
                                    exportedAnswerCount = vault.responses.size
                                )
                            } else p
                        }
                        store.saveRegistry(reg.copy(personas = updatedPersonas))
                        Triple(updatedPersonas, vault, vault.responses.size + vault.dpoPairs.size)
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                applyLoadedState(res.first, res.second.personaId, res.second, _uiState.value.securityLevel)
                _uiState.update {
                    it.copy(statusMessage = "Exported ${res.third} encrypted records (.jsonl.enc). Safe for Google Drive.")
                }
            } catch (e: IllegalArgumentException) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = e.message) }
                }
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = "Export failed.") }
                }
            } finally {
                CryptoEnvelope.zeroize(passCopy)
            }
        }
    }

    fun importEncryptedFromUri(uri: Uri, passphrase: CharArray) {
        if (_uiState.value.isLocked || currentVault == null) {
            CryptoEnvelope.zeroize(passphrase)
            _uiState.update { it.copy(errorMessage = "Vault locked before import completed. Please unlock and retry.") }
            return
        }
        val passCopy = passphrase.copyOf()
        CryptoEnvelope.zeroize(passphrase)
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null, statusMessage = null) }
        scope.launch {
            try {
                InputValidator.validatePassphrase(passCopy)
                val res = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val vault = currentVault ?: return@withLock null
                        val raw = readBytesBounded(uri, InputValidator.MAX_ENVELOPE_BYTES)
                        try {
                            val (importedAns, importedDpo) = store.importPersonaEnvelope(raw, passCopy, vault.personaId)
                            // Track newly accepted IDs too to block intra-import duplicate poisoning.
                            val seenAnsIds = vault.responses.mapTo(mutableSetOf()) { it.id }
                            val seenDpoIds = vault.dpoPairs.mapTo(mutableSetOf()) { it.id }
                            val newAns = importedAns.filter { seenAnsIds.add(it.id) }
                            val newDpo = importedDpo.filter { seenDpoIds.add(it.id) }
                            val totalRecords = vault.responses.size + newAns.size + vault.dpoPairs.size + newDpo.size
                            require(totalRecords <= InputValidator.MAX_RECORDS_PER_IMPORT) {
                                "Import would exceed safe vault record limit."
                            }
                            val merged = vault.copy(
                                responses = vault.responses + newAns,
                                dpoPairs = vault.dpoPairs + newDpo
                            )
                            store.saveVault(merged)
                            Triple(merged, newAns.size, newDpo.size)
                        } finally {
                            CryptoEnvelope.zeroize(raw)
                        }
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                currentVault = res.first
                applyLoadedState(_uiState.value.personas, res.first.personaId, res.first, _uiState.value.securityLevel)
                _uiState.update {
                    it.copy(statusMessage = "Imported ${res.second} new answers and ${res.third} new DPO pairs.")
                }
            } catch (e: IllegalArgumentException) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = e.message) }
                }
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update {
                        it.copy(isBusy = false, errorMessage = "Import failed (wrong passphrase or corrupted file).")
                    }
                }
            } finally {
                CryptoEnvelope.zeroize(passCopy)
            }
        }
    }

    fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        if (_uiState.value.isLocked) return
        val updated = transform(_uiState.value.preferences)
        val start = updated.windowStartHour.coerceIn(0, 22)
        val end = updated.windowEndHour.coerceAtLeast(start + 1).coerceAtMost(23)
        val safe = updated.copy(
            windowStartHour = start,
            windowEndHour = end,
            nudgesPerDay = updated.nudgesPerDay.coerceIn(1, 4),
            autoLockSeconds = updated.autoLockSeconds.coerceIn(0, 300)
        )
        val epoch = sessionEpoch
        sessionScope.launch {
            withContext(Dispatchers.IO) {
                EncryptedVaultStore.savePreferences(appContext, safe)
                if (safe.notificationsEnabled) {
                    LocalNotificationScheduler.scheduleNext(appContext, safe)
                } else {
                    LocalNotificationScheduler.cancelAll(appContext)
                }
            }
            if (sessionEpoch == epoch) {
                _uiState.update { it.copy(preferences = safe, statusMessage = "Settings updated.") }
            }
        }
    }

    fun updateAdapterMetadata(version: String, sha256: String) {
        if (_uiState.value.isLocked || _uiState.value.isBusy) return
        val cleanVer = version.trim().take(32).ifEmpty { null }
        val cleanHash = sha256.trim().lowercase().take(64).ifEmpty { null }
        if (cleanHash != null && !Regex("^[a-f0-9]{64}$").matches(cleanHash)) {
            _uiState.update { it.copy(errorMessage = "SHA-256 checksum must be 64 lowercase hex characters.") }
            return
        }
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        scope.launch {
            try {
                val updatedList = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val reg = store.loadRegistry()
                        val list = reg.personas.map { p ->
                            if (p.personaId == reg.activePersonaId) {
                                p.copy(adapterVersion = cleanVer, adapterSha256 = cleanHash)
                            } else p
                        }
                        store.saveRegistry(reg.copy(personas = list))
                        list
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                _uiState.update {
                    it.copy(isBusy = false, personas = updatedList, statusMessage = "Adapter metadata saved.")
                }
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = "Failed to save adapter metadata.") }
                }
            }
        }
    }

    fun refreshSyncStatus(checkDriveNow: Boolean = false) {
        val epoch = sessionEpoch
        sessionScope.launch {
            val pair = withContext(Dispatchers.IO) {
                val configured = SyncCredentialsStore.hasCredentialsFile(appContext)
                if (checkDriveNow && configured) {
                    SyncJobService.enqueueSyncSoon(appContext)
                }
                SyncCredentialsStore.loadStatus(appContext) to configured
            }
            if (sessionEpoch == epoch) {
                _uiState.update { it.copy(syncStatus = pair.first, syncConfigured = pair.second) }
            }
        }
    }

    fun configureAutoSync(
        clientId: String,
        clientSecret: CharArray,
        refreshToken: CharArray,
        manifestPublicKeyB64: String,
        syncHour: Int,
        passphrase: CharArray,
        onConfigured: () -> Unit = {}
    ) {
        if (_uiState.value.isLocked || currentVault == null) {
            CryptoEnvelope.zeroize(clientSecret)
            CryptoEnvelope.zeroize(refreshToken)
            CryptoEnvelope.zeroize(passphrase)
            return
        }
        val cleanClient = clientId.trim()
        val cleanSecretChars = clientSecret.copyOf()
        val cleanTokenChars = refreshToken.copyOf()
        val cleanPubB64 = manifestPublicKeyB64.trim()
        val passCopy = passphrase.copyOf()
        CryptoEnvelope.zeroize(clientSecret)
        CryptoEnvelope.zeroize(refreshToken)
        CryptoEnvelope.zeroize(passphrase)

        if (cleanClient.isEmpty() || cleanTokenChars.isEmpty() || !SyncCrypto.isValidManifestPublicKeyB64(cleanPubB64)) {
            CryptoEnvelope.zeroize(cleanSecretChars)
            CryptoEnvelope.zeroize(cleanTokenChars)
            CryptoEnvelope.zeroize(passCopy)
            _uiState.update {
                it.copy(errorMessage = "Enter Client ID, Refresh Token, and valid ECDSA P-256 manifest public key.")
            }
            return
        }
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        scope.launch {
            try {
                InputValidator.validatePassphrase(passCopy)
                val status = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val vault = currentVault ?: return@withLock null
                        val tag = SyncCrypto.personaTag(vault.personaId)
                        // Stage encrypted outbox FIRST so creds aren't persisted if export fails.
                        val env = store.exportPersonaEnvelope(vault, passCopy)
                        val creds = SyncCredentials(
                            clientId = cleanClient,
                            clientSecret = String(cleanSecretChars).trim(),
                            refreshToken = String(cleanTokenChars).trim(),
                            personaTag = tag,
                            manifestPublicKeyB64 = cleanPubB64,
                            enabled = true,
                            syncHourUtcOrLocal = syncHour.coerceIn(0, 23)
                        )
                        try {
                            SyncCredentialsStore.saveCredentials(appContext, creds)
                            SyncCredentialsStore.stageOutboxEnvelope(appContext, vault.personaId, env)
                        } finally {
                            CryptoEnvelope.zeroize(env)
                        }
                        SyncJobService.scheduleNextDaily(appContext, creds.syncHourUtcOrLocal)
                        SyncJobService.enqueueSyncSoon(appContext)
                        SyncCredentialsStore.loadStatus(appContext)
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        syncConfigured = true,
                        syncStatus = status,
                        statusMessage = "Auto-sync enabled. Only OAuth token + public verify key saved in Keystore."
                    )
                }
                onConfigured()
            } catch (e: IllegalArgumentException) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = e.message) }
                }
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = "Failed to configure Drive auto-sync.") }
                }
            } finally {
                CryptoEnvelope.zeroize(cleanSecretChars)
                CryptoEnvelope.zeroize(cleanTokenChars)
                CryptoEnvelope.zeroize(passCopy)
            }
        }
    }

    fun stageAndSyncNow(passphrase: CharArray) {
        if (_uiState.value.isLocked || currentVault == null) {
            CryptoEnvelope.zeroize(passphrase)
            return
        }
        val passCopy = passphrase.copyOf()
        CryptoEnvelope.zeroize(passphrase)
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null) }
        scope.launch {
            try {
                InputValidator.validatePassphrase(passCopy)
                val status = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val vault = currentVault ?: return@withLock null
                        val creds = when (val res = SyncCredentialsStore.loadCredentialsResult(appContext)) {
                            is CredsLoadResult.Loaded -> res.creds
                            CredsLoadResult.DeviceLocked -> throw IllegalArgumentException("Unlock your device before syncing.")
                            else -> throw IllegalArgumentException("Configure Daily Drive Auto-Sync first.")
                        }
                        val activeTag = SyncCrypto.personaTag(vault.personaId)
                        if (activeTag != creds.personaTag) {
                            throw IllegalArgumentException(
                                "Auto-sync is linked to a different persona. Switch back or update OAuth setup for '${vault.personaId}'."
                            )
                        }
                        val env = store.exportPersonaEnvelope(vault, passCopy)
                        try {
                            SyncCredentialsStore.stageOutboxEnvelope(appContext, vault.personaId, env)
                        } finally {
                            CryptoEnvelope.zeroize(env)
                        }
                        SyncJobService.enqueueSyncSoon(appContext)
                        SyncCredentialsStore.loadStatus(appContext)
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        syncStatus = status,
                        statusMessage = "Encrypted snapshot staged & Drive sync queued."
                    )
                }
            } catch (e: IllegalArgumentException) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = e.message) }
                }
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = "Could not stage encrypted outbox.") }
                }
            } finally {
                CryptoEnvelope.zeroize(passCopy)
            }
        }
    }

    fun importSyncConfigFromUri(uri: Uri, passphrase: CharArray, syncHour: Int = 21) {
        if (_uiState.value.isLocked || currentVault == null) {
            CryptoEnvelope.zeroize(passphrase)
            _uiState.update { it.copy(errorMessage = "Vault locked before config import completed. Unlock and retry.") }
            return
        }
        val passCopy = passphrase.copyOf()
        CryptoEnvelope.zeroize(passphrase)
        val epoch = sessionEpoch
        val scope = sessionScope
        _uiState.update { it.copy(isBusy = true, errorMessage = null, statusMessage = null) }
        scope.launch {
            try {
                InputValidator.validatePassphrase(passCopy)
                val status = withContext(Dispatchers.IO) {
                    vaultMutex.withLock {
                        if (sessionEpoch != epoch) return@withLock null
                        val vault = currentVault ?: return@withLock null
                        val raw = readBytesBounded(uri, 16_384)
                        val plain = try {
                            CryptoEnvelope.decryptWithPassphrase(raw, passCopy)
                        } finally {
                            CryptoEnvelope.zeroize(raw)
                        }
                        val creds = try {
                            val text = InputValidator.decodeUtf8Strict(plain)
                            InputValidator.requireSafeJsonDepth(text, 4)
                            val obj = JSONObject(text)
                            if (obj.optString("type") != "sync_config") {
                                throw IllegalArgumentException("Not a Michael sync config file.")
                            }
                            val schema = obj.opt("schemaVersion")
                            if (schema !is Int || schema != 1) {
                                throw IllegalArgumentException("Unsupported sync config version.")
                            }
                            val expectedTag = SyncCrypto.personaTag(vault.personaId)
                            if (obj.optString("personaTag") != expectedTag) {
                                throw IllegalArgumentException("Sync config belongs to a different persona.")
                            }
                            val cid = obj.optString("clientId").trim()
                            val csec = obj.optString("clientSecret").trim()
                            val rt = obj.optString("refreshToken").trim()
                            val pubB64 = obj.optString("manifestPublicKeyB64").trim()
                            if (cid.length !in 1..256 || csec.length > 256 || rt.length !in 1..1024) {
                                throw IllegalArgumentException("Sync config contains invalid OAuth fields.")
                            }
                            if (!SyncCrypto.isValidManifestPublicKeyB64(pubB64)) {
                                throw IllegalArgumentException("Sync config contains invalid ECDSA public key.")
                            }
                            SyncCredentials(
                                clientId = cid,
                                clientSecret = csec,
                                refreshToken = rt,
                                personaTag = expectedTag,
                                manifestPublicKeyB64 = pubB64,
                                enabled = true,
                                syncHourUtcOrLocal = syncHour.coerceIn(0, 23)
                            )
                        } finally {
                            CryptoEnvelope.zeroize(plain)
                        }
                        val env = store.exportPersonaEnvelope(vault, passCopy)
                        try {
                            SyncCredentialsStore.saveCredentials(appContext, creds)
                            SyncCredentialsStore.stageOutboxEnvelope(appContext, vault.personaId, env)
                        } finally {
                            CryptoEnvelope.zeroize(env)
                        }
                        SyncJobService.scheduleNextDaily(appContext, creds.syncHourUtcOrLocal)
                        SyncJobService.enqueueSyncSoon(appContext)
                        SyncCredentialsStore.loadStatus(appContext)
                    }
                } ?: return@launch
                if (sessionEpoch != epoch) return@launch
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        syncConfigured = true,
                        syncStatus = status,
                        statusMessage = "Sync config imported & Drive sync queued! Delete the temp .enc file."
                    )
                }
            } catch (e: IllegalArgumentException) {
                if (sessionEpoch == epoch) {
                    _uiState.update { it.copy(isBusy = false, errorMessage = e.message) }
                }
            } catch (_: Exception) {
                if (sessionEpoch == epoch) {
                    _uiState.update {
                        it.copy(isBusy = false, errorMessage = "Could not decrypt sync config (check passphrase).")
                    }
                }
            } finally {
                CryptoEnvelope.zeroize(passCopy)
            }
        }
    }

    fun disconnectAutoSync() {
        val epoch = sessionEpoch
        sessionScope.launch {
            val status = withContext(Dispatchers.IO) {
                vaultMutex.withLock {
                    SyncJobService.cancelAll(appContext)
                    SyncCredentialsStore.clearCredentials(appContext)
                    SyncCredentialsStore.loadStatus(appContext)
                }
            }
            if (sessionEpoch == epoch) {
                _uiState.update {
                    it.copy(syncConfigured = false, syncStatus = status, statusMessage = "Drive auto-sync disconnected.")
                }
            }
        }
    }

    private fun readBytesBounded(uri: Uri, maxBytes: Int): ByteArray {
        val input = appContext.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not open selected file.")
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val read = stream.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw IllegalArgumentException("File exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MB).")
                }
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun applyLoadedState(
        personas: List<PersonaProfile>,
        activeId: String,
        vault: VaultData,
        level: KeySecurityLevel,
        authBound: Boolean = _uiState.value.isKeyAuthBound
    ) {
        val activeProfile = personas.firstOrNull { it.personaId == activeId }
        val exportedCount = activeProfile?.exportedAnswerCount ?: 0
        val sinceExport = (vault.responses.size - exportedCount).coerceAtLeast(0)
        _uiState.update {
            it.copy(
                isLocked = false,
                isBusy = false,
                personas = personas,
                activePersonaId = activeId,
                answerCount = vault.responses.size,
                dpoCount = vault.dpoPairs.size,
                holdoutCount = vault.responses.count { r -> r.isHoldout },
                answersSinceExport = sinceExport,
                axisCoverage = PersonalityPromptBank.axisCoverageCounts(vault.responses),
                securityLevel = level,
                isKeyAuthBound = authBound
            )
        }
        refreshSyncStatus()
    }
}
