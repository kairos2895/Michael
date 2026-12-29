package com.kairos.michael.data

import android.content.Context
import com.kairos.michael.crypto.CryptoEnvelope
import com.kairos.michael.model.AppPreferences
import com.kairos.michael.model.DpoPairRecord
import com.kairos.michael.model.PersonaProfile
import com.kairos.michael.model.PersonaRegistry
import com.kairos.michael.model.ResponseRecord
import com.kairos.michael.model.VaultData
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Atomic, zero-plaintext vault storage rooted in Context.noBackupFilesDir.
 * - activePersonaId lives inside encrypted registry.bin (zero persona metadata in schedule_prefs.json).
 * - Each persona gets a hashed filename, unique HKDF subkey, and GCM AAD binding.
 * - Process-wide lock prevents races with background JobScheduler / BroadcastReceivers.
 */
class EncryptedVaultStore(private val context: Context) {

    private val vaultDir: File = File(context.noBackupFilesDir, "vault").apply { mkdirs() }
    private val registryFile: File = File(vaultDir, "registry.bin")

    @Volatile
    private var cachedMasterDek: ByteArray? = null

    private var lockGeneration: Long = 0L

    fun currentLockGeneration(): Long = synchronized(processLock) { lockGeneration }

    fun installMasterDekIfUnchanged(dek: ByteArray, expectedGeneration: Long): Boolean {
        synchronized(processLock) {
            if (lockGeneration != expectedGeneration) return false
            CryptoEnvelope.zeroize(cachedMasterDek)
            cachedMasterDek = dek.copyOf()
            return true
        }
    }

    private fun requireMasterDek(): ByteArray {
        val current = cachedMasterDek
        if (current != null) return current
        throw IllegalStateException("Vault is locked.")
    }

    fun lockAndZeroize() {
        synchronized(processLock) {
            lockGeneration++
            CryptoEnvelope.zeroize(cachedMasterDek)
            cachedMasterDek = null
        }
    }

    fun isKeyLoaded(): Boolean = cachedMasterDek != null

    fun loadRegistry(): PersonaRegistry = synchronized(processLock) {
        if (!registryFile.exists()) {
            val defaultPersona = PersonaProfile(
                personaId = PersonaProfile.DEFAULT_ID,
                displayName = "Me",
                createdAtMs = System.currentTimeMillis()
            )
            val fresh = PersonaRegistry(listOf(defaultPersona), PersonaProfile.DEFAULT_ID)
            saveRegistryLocked(fresh)
            return fresh
        }
        val encrypted = readFileBounded(registryFile, InputValidator.MAX_ENVELOPE_BYTES)
        val plaintext = CryptoEnvelope.decryptLocalBlob(requireMasterDek(), REGISTRY_SCOPE, encrypted)
        try {
            val text = InputValidator.decodeUtf8Strict(plaintext)
            InputValidator.requireSafeJsonDepth(text)
            val root = JSONObject(text)
            val arr = root.optJSONArray("personas") ?: JSONArray()
            val list = mutableListOf<PersonaProfile>()
            val limit = minOf(arr.length(), InputValidator.MAX_PERSONAS)
            for (i in 0 until limit) {
                val profile = PersonaProfile.fromJson(arr.getJSONObject(i))
                if (InputValidator.isValidPersonaId(profile.personaId)) {
                    list.add(profile)
                }
            }
            if (list.isEmpty()) {
                val fallback = PersonaProfile(
                    personaId = PersonaProfile.DEFAULT_ID,
                    displayName = "Me",
                    createdAtMs = System.currentTimeMillis()
                )
                val fresh = PersonaRegistry(listOf(fallback), PersonaProfile.DEFAULT_ID)
                saveRegistryLocked(fresh)
                return fresh
            }
            val activeRaw = if (root.has("activePersonaId") && !root.isNull("activePersonaId")) {
                root.optString("activePersonaId", list.first().personaId)
            } else list.first().personaId
            val active = list.firstOrNull { it.personaId == activeRaw }?.personaId
                ?: list.first().personaId
            return PersonaRegistry(list, active)
        } finally {
            CryptoEnvelope.zeroize(plaintext)
        }
    }

    fun saveRegistry(registry: PersonaRegistry) = synchronized(processLock) {
        saveRegistryLocked(registry)
    }

    private fun saveRegistryLocked(registry: PersonaRegistry) {
        require(registry.personas.size <= InputValidator.MAX_PERSONAS) {
            "Maximum persona limit reached."
        }
        val activeSafe = registry.personas.firstOrNull { it.personaId == registry.activePersonaId }?.personaId
            ?: registry.personas.first().personaId
        val root = JSONObject().apply {
            put("schemaVersion", 1)
            put("activePersonaId", activeSafe)
            put("personas", JSONArray().apply {
                registry.personas.forEach { put(it.toJson()) }
            })
        }
        val plain = root.toString().toByteArray(StandardCharsets.UTF_8)
        try {
            val encrypted = CryptoEnvelope.encryptLocalBlob(requireMasterDek(), REGISTRY_SCOPE, plain)
            atomicWriteBytes(registryFile, encrypted)
        } finally {
            CryptoEnvelope.zeroize(plain)
        }
    }

    fun loadVault(personaId: String): VaultData = synchronized(processLock) {
        InputValidator.requireValidPersonaId(personaId)
        val file = personaFile(personaId)
        if (!file.exists()) return VaultData(personaId = personaId)

        val encrypted = readFileBounded(file, InputValidator.MAX_ENVELOPE_BYTES)
        val plaintext = CryptoEnvelope.decryptLocalBlob(requireMasterDek(), personaId, encrypted)
        try {
            val text = InputValidator.decodeUtf8Strict(plaintext)
            InputValidator.requireSafeJsonDepth(text)
            val json = JSONObject(text)
            return VaultData.fromJson(json, personaId)
        } finally {
            CryptoEnvelope.zeroize(plaintext)
        }
    }

    fun saveVault(vault: VaultData) = synchronized(processLock) {
        InputValidator.requireValidPersonaId(vault.personaId)
        val plain = vault.toJson().toString().toByteArray(StandardCharsets.UTF_8)
        require(plain.size <= InputValidator.MAX_JSONL_BYTES) {
            "Persona vault exceeded maximum safe size."
        }
        try {
            val encrypted = CryptoEnvelope.encryptLocalBlob(requireMasterDek(), vault.personaId, plain)
            atomicWriteBytes(personaFile(vault.personaId), encrypted)
        } finally {
            CryptoEnvelope.zeroize(plain)
        }
    }

    fun deletePersonaVault(personaId: String) = synchronized(processLock) {
        InputValidator.requireValidPersonaId(personaId)
        val file = personaFile(personaId)
        if (file.exists()) {
            overwriteWithZerosChunked(file)
            file.delete()
        }
    }

    /**
     * Serializes a persona's answers + DPO pairs into JSONL and encrypts with [passphrase]
     * using the portable MCL1 format shared with Colab (Python) and Web PWA (JS).
     */
    fun exportPersonaEnvelope(vault: VaultData, passphrase: CharArray): ByteArray {
        InputValidator.requireValidPersonaId(vault.personaId)
        val sb = StringBuilder(4096)
        var plainBytes: ByteArray? = null
        try {
            val meta = JSONObject().apply {
                put("type", "meta")
                put("schemaVersion", VaultData.SCHEMA_VERSION)
                put("personaId", vault.personaId)
                put("exportedAtMs", System.currentTimeMillis())
                put("answerCount", vault.responses.size)
                put("dpoCount", vault.dpoPairs.size)
            }
            sb.append(meta.toString()).append('\n')
            vault.responses.forEach { sb.append(it.toJson().toString()).append('\n') }
            vault.dpoPairs.forEach { sb.append(it.toJson().toString()).append('\n') }

            plainBytes = sb.toString().toByteArray(StandardCharsets.UTF_8)
            return CryptoEnvelope.encryptWithPassphrase(plainBytes, passphrase)
        } finally {
            for (i in 0 until sb.length) sb.setCharAt(i, '\u0000')
            sb.setLength(0)
            CryptoEnvelope.zeroize(plainBytes)
        }
    }

    /**
     * Decrypts, stream-parses, strictly validates, and returns records from an MCL1 envelope.
     * - Rejects duplicate or misplaced metadata headers.
     * - Rejects cross-persona imports (meta.personaId must match targetPersonaId).
     * - Recomputes isHoldout deterministically (never trusts imported isHoldout flag).
     */
    fun importPersonaEnvelope(
        envelopeBytes: ByteArray,
        passphrase: CharArray,
        targetPersonaId: String
    ): Pair<List<ResponseRecord>, List<DpoPairRecord>> {
        InputValidator.requireValidPersonaId(targetPersonaId)
        val plainBytes = CryptoEnvelope.decryptWithPassphrase(envelopeBytes, passphrase)
        val responses = mutableListOf<ResponseRecord>()
        val dpoPairs = mutableListOf<DpoPairRecord>()
        try {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            val reader = BufferedReader(InputStreamReader(ByteArrayInputStream(plainBytes), decoder))

            var lineCount = 0
            var sawMeta = false
            reader.useLines { seq ->
                for (rawLine in seq) {
                    val line = rawLine.trim()
                    if (line.isEmpty()) continue
                    lineCount++
                    require(lineCount <= InputValidator.MAX_RECORDS_PER_IMPORT + 1) {
                        "Import file contains too many records."
                    }
                    InputValidator.requireSafeJsonDepth(line)
                    val obj = JSONObject(line)
                    val recType = obj.optString("type")
                    if (lineCount == 1) {
                        require(recType == "meta") { "Import file must begin with metadata header." }
                        val schema = obj.opt("schemaVersion")
                        require(schema is Int && schema == VaultData.SCHEMA_VERSION) {
                            "Unsupported export schema version."
                        }
                        val metaPersona = if (obj.has("personaId") && !obj.isNull("personaId")) {
                            obj.optString("personaId", "")
                        } else ""
                        require(metaPersona == targetPersonaId) {
                            "Export belongs to a different persona ('$metaPersona'). Switch personas first."
                        }
                        sawMeta = true
                        continue
                    }

                    when (recType) {
                        "answer" -> {
                            val raw = ResponseRecord.fromJson(obj)
                            require(raw.personaId == targetPersonaId) {
                                "Record personaId mismatch inside export."
                            }
                            val recomputed = raw.copy(
                                isHoldout = PersonalityPromptBank.isHoldoutPrompt(targetPersonaId, raw.promptId)
                            )
                            InputValidator.validateResponseRecord(recomputed, targetPersonaId)
                            responses.add(recomputed)
                        }

                        "dpo" -> {
                            val raw = DpoPairRecord.fromJson(obj)
                            require(raw.personaId == targetPersonaId) {
                                "DPO personaId mismatch inside export."
                            }
                            InputValidator.validateDpoRecord(raw, targetPersonaId)
                            dpoPairs.add(raw)
                        }

                        else -> throw IllegalArgumentException("Unknown or duplicate record type in import.")
                    }
                }
            }
            require(sawMeta) { "Import file is missing metadata header." }
            return responses to dpoPairs
        } finally {
            CryptoEnvelope.zeroize(plainBytes)
        }
    }

    private fun personaFile(personaId: String): File {
        val target = File(vaultDir, InputValidator.personaVaultFileName(personaId))
        require(!Files.isSymbolicLink(target.toPath())) { "Symlink rejected in vault directory." }
        require(target.canonicalFile.parentFile == vaultDir.canonicalFile) {
            "Unsafe vault path rejected."
        }
        return target
    }

    private fun readFileBounded(file: File, maxBytes: Int): ByteArray {
        require(!Files.isSymbolicLink(file.toPath())) { "Symlink rejected." }
        val len = file.length()
        require(len in 1..maxBytes.toLong()) { "Encrypted file size out of bounds." }
        return file.readBytes()
    }

    private fun overwriteWithZerosChunked(file: File) {
        val total = file.length().coerceAtMost(InputValidator.MAX_ENVELOPE_BYTES.toLong())
        if (total <= 0L) return
        val buf = ByteArray(minOf(65_536L, total).toInt())
        FileOutputStream(file).use { out ->
            var remaining = total
            while (remaining > 0L) {
                val chunk = minOf(buf.size.toLong(), remaining).toInt()
                out.write(buf, 0, chunk)
                remaining -= chunk
            }
            out.fd.sync()
        }
    }

    companion object {
        private const val REGISTRY_SCOPE = "__registry__"
        private const val PREFS_FILE_NAME = "schedule_prefs.json"
        private val processLock = Any()

        /**
         * Reads non-sensitive scheduler prefs without constructing a vault or creating vault dirs.
         */
        fun loadPreferences(context: Context): AppPreferences = synchronized(processLock) {
            val file = File(context.noBackupFilesDir, PREFS_FILE_NAME)
            if (!file.exists() || Files.isSymbolicLink(file.toPath())) return AppPreferences()
            if (file.length() > 8_192L) return AppPreferences()
            return try {
                val text = InputValidator.decodeUtf8Strict(file.readBytes())
                InputValidator.requireSafeJsonDepth(text, 4)
                val json = JSONObject(text)
                val start = json.optInt("windowStartHour", 10).coerceIn(0, 22)
                val end = json.optInt("windowEndHour", 22).coerceAtLeast(start + 1).coerceAtMost(23)
                AppPreferences(
                    notificationsEnabled = json.optBoolean("notificationsEnabled", true),
                    windowStartHour = start,
                    windowEndHour = end,
                    nudgesPerDay = json.optInt("nudgesPerDay", 1).coerceIn(1, 4),
                    requireDeviceAuth = json.optBoolean("requireDeviceAuth", true),
                    autoLockSeconds = json.optInt("autoLockSeconds", 15).coerceIn(0, 300)
                )
            } catch (_: Exception) {
                // Fail closed on security flags if prefs file is tampered.
                AppPreferences(requireDeviceAuth = true, autoLockSeconds = 0)
            }
        }

        fun savePreferences(context: Context, prefs: AppPreferences) = synchronized(processLock) {
            val start = prefs.windowStartHour.coerceIn(0, 22)
            val end = prefs.windowEndHour.coerceAtLeast(start + 1).coerceAtMost(23)
            val json = JSONObject().apply {
                put("notificationsEnabled", prefs.notificationsEnabled)
                put("windowStartHour", start)
                put("windowEndHour", end)
                put("nudgesPerDay", prefs.nudgesPerDay.coerceIn(1, 4))
                put("requireDeviceAuth", prefs.requireDeviceAuth)
                put("autoLockSeconds", prefs.autoLockSeconds.coerceIn(0, 300))
            }
            val file = File(context.noBackupFilesDir, PREFS_FILE_NAME)
            atomicWriteBytes(file, json.toString().toByteArray(StandardCharsets.UTF_8))
        }

        private fun atomicWriteBytes(target: File, bytes: ByteArray) {
            val parent = target.parentFile ?: throw IllegalStateException("Missing parent directory.")
            parent.mkdirs()
            val tmp = File.createTempFile("mcl_", ".tmp", parent)
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
                try {
                    Files.move(
                        tmp.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: Exception) {
                    if (!tmp.renameTo(target)) {
                        throw IllegalStateException("Atomic rename failed.")
                    }
                }
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }
    }
}
