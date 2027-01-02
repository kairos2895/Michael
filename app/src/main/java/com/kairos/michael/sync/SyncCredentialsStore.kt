package com.kairos.michael.sync

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import com.kairos.michael.crypto.CryptoEnvelope
import com.kairos.michael.crypto.SyncCrypto
import com.kairos.michael.data.InputValidator
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.KeyStoreException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SyncCredentials(
    val clientId: String,
    val clientSecret: String = "",
    val refreshToken: String,
    val personaTag: String,
    val manifestPublicKeyB64: String,
    val enabled: Boolean = true,
    val syncHourUtcOrLocal: Int = 21
)

sealed interface CredsLoadResult {
    data class Loaded(val creds: SyncCredentials) : CredsLoadResult
    data object Missing : CredsLoadResult
    data object DeviceLocked : CredsLoadResult
    data object Corrupted : CredsLoadResult
}

data class SyncStatus(
    val stateLabel: String = "Not configured",
    val lastSyncAtMs: Long = 0L,
    val activeAdapterPersonaTag: String? = null,
    val activeAdapterVersion: String? = null,
    val activeAdapterCreatedAtMs: Long = 0L,
    val activeAdapterSha256: String? = null,
    val backupAdapterVersion: String? = null,
    val remoteTrainState: String? = null,
    val remoteTrainUpdatedAtMs: Long = 0L,
    val outboxPending: Boolean = false,
    val retryCount: Int = 0
)

/**
 * Isolated Keystore-encrypted store for Drive OAuth refresh token & ECDSA P-256 PUBLIC verify key.
 * - Uses a DISTINCT Keystore alias from master_kek.v2 (cannot decrypt the vault!).
 * - Never stores the export passphrase or ANY passphrase-derived key!
 * - Keeps setUnlockedDeviceRequired(true); returns CredsLoadResult.DeviceLocked so SyncJobService
 *   retries cleanly after unlock without killing the daily schedule.
 */
object SyncCredentialsStore {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val SYNC_KEK_ALIAS = "com.kairos.michael.sync_kek.v1"
    private const val CREDS_FILE = "sync_creds.bin"
    private const val STATUS_FILE = "sync_status.json"
    private const val IV_SIZE = 12
    private const val GCM_TAG_BITS = 128
    private val AAD = "michael-sync-creds-v2".toByteArray(StandardCharsets.UTF_8)
    private val HEX16_RE = Regex("\\A[a-f0-9]{16}\\z")
    private val HEX64_RE = Regex("\\A[a-f0-9]{64}\\z")
    private val VERSION_RE = Regex("\\A[a-zA-Z0-9._-]{1,32}\\z")
    private val lock = Any()

    fun syncDir(context: Context): File =
        File(context.noBackupFilesDir, "sync").apply { mkdirs() }

    private fun outboxDir(context: Context): File {
        val dir = File(syncDir(context), "outbox").apply { mkdirs() }
        require(!Files.isSymbolicLink(dir.toPath())) { "Symlink rejected." }
        return dir
    }

    fun outboxFile(context: Context, personaTag: String): File {
        require(HEX16_RE.matches(personaTag)) { "Invalid persona tag." }
        val f = File(outboxDir(context), "outbox_${personaTag}_android.jsonl.enc")
        require(!Files.isSymbolicLink(f.toPath())) { "Symlink rejected." }
        return f
    }

    fun adaptersDir(context: Context): File {
        val dir = File(syncDir(context), "adapters").apply { mkdirs() }
        require(!Files.isSymbolicLink(dir.toPath())) { "Symlink rejected." }
        return dir
    }

    fun saveCredentials(context: Context, creds: SyncCredentials) = synchronized(lock) {
        val cid = creds.clientId.trim()
        val csec = creds.clientSecret.trim()
        val rt = creds.refreshToken.trim()
        val pubB64 = creds.manifestPublicKeyB64.trim()
        require(cid.length in 1..256) { "Invalid Google OAuth Client ID length." }
        require(csec.length <= 256) { "Invalid Google OAuth Client Secret length." }
        require(rt.length in 1..1024) { "Invalid Google OAuth Refresh Token length." }
        require(HEX16_RE.matches(creds.personaTag)) { "Invalid persona tag." }
        require(SyncCrypto.isValidManifestPublicKeyB64(pubB64)) { "Invalid ECDSA P-256 manifest public key." }

        val obj = JSONObject().apply {
            put("clientId", cid)
            put("clientSecret", csec)
            put("refreshToken", rt)
            put("personaTag", creds.personaTag)
            put("manifestPublicKeyB64", pubB64)
            put("enabled", creds.enabled)
            put("syncHour", creds.syncHourUtcOrLocal.coerceIn(0, 23))
        }
        val plain = obj.toString().toByteArray(StandardCharsets.UTF_8)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSyncKek(context))
            cipher.updateAAD(AAD)
            val ct = cipher.doFinal(plain)
            val iv = cipher.iv
            require(iv != null && iv.size == IV_SIZE) { "Unexpected IV size." }
            atomicWrite(File(syncDir(context), CREDS_FILE), iv + ct)
        } finally {
            CryptoEnvelope.zeroize(plain)
        }
    }

    fun loadCredentialsResult(context: Context): CredsLoadResult = synchronized(lock) {
        val file = File(syncDir(context), CREDS_FILE)
        if (!file.exists()) return CredsLoadResult.Missing
        if (Files.isSymbolicLink(file.toPath()) || file.length() !in (IV_SIZE + 17L)..8_192L) {
            return CredsLoadResult.Corrupted
        }
        return try {
            val raw = file.readBytes()
            val iv = raw.copyOfRange(0, IV_SIZE)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSyncKek(context), GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(AAD)
            val plain = cipher.doFinal(raw, IV_SIZE, raw.size - IV_SIZE)
            try {
                val text = InputValidator.decodeUtf8Strict(plain)
                InputValidator.requireSafeJsonDepth(text, 4)
                val obj = JSONObject(text)
                val tag = obj.getString("personaTag")
                val pubB64 = obj.optString("manifestPublicKeyB64", "")
                if (!HEX16_RE.matches(tag) || !SyncCrypto.isValidManifestPublicKeyB64(pubB64)) {
                    return CredsLoadResult.Corrupted
                }
                CredsLoadResult.Loaded(
                    SyncCredentials(
                        clientId = obj.getString("clientId"),
                        clientSecret = obj.optString("clientSecret", ""),
                        refreshToken = obj.getString("refreshToken"),
                        personaTag = tag,
                        manifestPublicKeyB64 = pubB64,
                        enabled = obj.optBoolean("enabled", true),
                        syncHourUtcOrLocal = obj.optInt("syncHour", 21).coerceIn(0, 23)
                    )
                )
            } finally {
                CryptoEnvelope.zeroize(plain)
            }
        } catch (_: UserNotAuthenticatedException) {
            CredsLoadResult.DeviceLocked
        } catch (e: KeyStoreException) {
            if (isLockedDeviceCause(e)) CredsLoadResult.DeviceLocked else CredsLoadResult.Corrupted
        } catch (e: Exception) {
            if (isLockedDeviceCause(e)) CredsLoadResult.DeviceLocked else CredsLoadResult.Corrupted
        }
    }

    private fun isLockedDeviceCause(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            val name = cur.javaClass.simpleName
            val msg = cur.message.orEmpty()
            if (cur is UserNotAuthenticatedException ||
                name.contains("UserNotAuthenticated", ignoreCase = true) ||
                msg.contains("locked", ignoreCase = true) ||
                msg.contains("not authenticated", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    fun hasCredentialsFile(context: Context): Boolean = synchronized(lock) {
        val file = File(syncDir(context), CREDS_FILE)
        file.exists() && !Files.isSymbolicLink(file.toPath())
    }

    fun loadCredentials(context: Context): SyncCredentials? =
        (loadCredentialsResult(context) as? CredsLoadResult.Loaded)?.creds

    fun clearCredentials(context: Context) = synchronized(lock) {
        val file = File(syncDir(context), CREDS_FILE)
        if (file.exists() && !Files.isSymbolicLink(file.toPath())) file.delete()
        val dir = outboxDir(context)
        dir.listFiles()?.forEach { f ->
            if (f.isFile && !Files.isSymbolicLink(f.toPath())) f.delete()
        }
        val cur = loadStatusUnlocked(context)
        saveStatusUnlocked(context, cur.copy(outboxPending = false, retryCount = 0, stateLabel = "Disconnected"))
    }

    fun updateStatus(context: Context, transform: (SyncStatus) -> SyncStatus): SyncStatus = synchronized(lock) {
        val next = transform(loadStatusUnlocked(context))
        saveStatusUnlocked(context, next)
        next
    }

    fun saveStatus(context: Context, status: SyncStatus) = synchronized(lock) {
        saveStatusUnlocked(context, status)
    }

    fun loadStatus(context: Context): SyncStatus = synchronized(lock) {
        loadStatusUnlocked(context)
    }

    private fun saveStatusUnlocked(context: Context, status: SyncStatus) {
        val obj = JSONObject().apply {
            put("stateLabel", status.stateLabel.take(100))
            put("lastSyncAtMs", status.lastSyncAtMs.coerceAtLeast(0L))
            if (status.activeAdapterPersonaTag != null) put("activeAdapterPersonaTag", status.activeAdapterPersonaTag)
            if (status.activeAdapterVersion != null) put("activeAdapterVersion", status.activeAdapterVersion)
            put("activeAdapterCreatedAtMs", status.activeAdapterCreatedAtMs.coerceAtLeast(0L))
            if (status.activeAdapterSha256 != null) put("activeAdapterSha256", status.activeAdapterSha256)
            if (status.backupAdapterVersion != null) put("backupAdapterVersion", status.backupAdapterVersion)
            if (status.remoteTrainState != null) put("remoteTrainState", status.remoteTrainState)
            put("remoteTrainUpdatedAtMs", status.remoteTrainUpdatedAtMs.coerceAtLeast(0L))
            put("outboxPending", status.outboxPending)
            put("retryCount", status.retryCount.coerceIn(0, 100))
        }
        atomicWrite(File(syncDir(context), STATUS_FILE), obj.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun loadStatusUnlocked(context: Context): SyncStatus {
        val file = File(syncDir(context), STATUS_FILE)
        if (!file.exists() || Files.isSymbolicLink(file.toPath()) || file.length() > 4_096L) {
            return SyncStatus()
        }
        return try {
            val text = InputValidator.decodeUtf8Strict(file.readBytes())
            InputValidator.requireSafeJsonDepth(text, 4)
            val obj = JSONObject(text)
            SyncStatus(
                stateLabel = obj.optString("stateLabel", "Idle").take(100),
                lastSyncAtMs = obj.optLong("lastSyncAtMs", 0L).coerceAtLeast(0L),
                activeAdapterPersonaTag = obj.optString("activeAdapterPersonaTag")
                    .takeIf { HEX16_RE.matches(it) },
                activeAdapterVersion = obj.optString("activeAdapterVersion")
                    .takeIf { VERSION_RE.matches(it) },
                activeAdapterCreatedAtMs = obj.optLong("activeAdapterCreatedAtMs", 0L).coerceAtLeast(0L),
                activeAdapterSha256 = obj.optString("activeAdapterSha256")
                    .lowercase().takeIf { HEX64_RE.matches(it) },
                backupAdapterVersion = obj.optString("backupAdapterVersion")
                    .takeIf { VERSION_RE.matches(it) },
                remoteTrainState = obj.optString("remoteTrainState")
                    .takeIf { it == "idle" || it == "training" || it == "error" },
                remoteTrainUpdatedAtMs = obj.optLong("remoteTrainUpdatedAtMs", 0L).coerceAtLeast(0L),
                outboxPending = obj.optBoolean("outboxPending", false),
                retryCount = obj.optInt("retryCount", 0).coerceIn(0, 100)
            )
        } catch (_: Exception) {
            SyncStatus()
        }
    }

    fun stageOutboxEnvelope(context: Context, personaId: String, envelopeBytes: ByteArray) = synchronized(lock) {
        val tag = SyncCrypto.personaTag(personaId)
        atomicWrite(outboxFile(context, tag), envelopeBytes)
        val cur = loadStatusUnlocked(context)
        saveStatusUnlocked(context, cur.copy(outboxPending = true))
    }

    /**
     * Atomically claims the current outbox file for upload (renames to unique `.uploading` file)
     * so a concurrently staged newer snapshot is never deleted or corrupted.
     */
    fun claimOutboxForUpload(context: Context, personaTag: String): File? = synchronized(lock) {
        val outbox = outboxFile(context, personaTag)
        if (!outbox.exists() || Files.isSymbolicLink(outbox.toPath()) || outbox.length() <= 0L) {
            return null
        }
        val claiming = File.createTempFile("outbox_${personaTag}_", ".uploading", outboxDir(context))
        claiming.delete()
        return try {
            Files.move(outbox.toPath(), claiming.toPath(), StandardCopyOption.ATOMIC_MOVE)
            claiming
        } catch (_: Exception) {
            if (outbox.renameTo(claiming)) claiming else null
        }
    }

    fun restoreClaimedOutboxIfEmpty(context: Context, personaTag: String, claimed: File) {
        synchronized(lock) {
            if (!claimed.exists()) return
            val outbox = outboxFile(context, personaTag)
            if (!outbox.exists()) {
                try {
                    Files.move(claimed.toPath(), outbox.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (_: Exception) {
                    claimed.renameTo(outbox)
                }
            } else {
                // A newer snapshot was staged while uploading; discard the superseded copy.
                claimed.delete()
            }
        }
    }

    fun hasPendingOutbox(context: Context, personaTag: String): Boolean = synchronized(lock) {
        val outbox = outboxFile(context, personaTag)
        outbox.exists() && !Files.isSymbolicLink(outbox.toPath()) && outbox.length() > 0L
    }

    private fun getOrCreateSyncKek(context: Context): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(SYNC_KEK_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val hasStrongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        if (hasStrongBox) {
            try {
                return genSyncKek(useStrongBox = true)
            } catch (_: Exception) {
                // Fall back to TEE cleanly.
            }
        }
        return genSyncKek(useStrongBox = false)
    }

    private fun genSyncKek(useStrongBox: Boolean): SecretKey {
        val b = KeyGenParameterSpec.Builder(
            SYNC_KEK_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            b.setUnlockedDeviceRequired(true)
            if (useStrongBox) b.setIsStrongBoxBacked(true)
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply {
            init(b.build())
        }.generateKey()
    }

    internal fun atomicWrite(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IllegalStateException("Missing parent dir.")
        parent.mkdirs()
        val tmp = File.createTempFile("sync_", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                if (!tmp.renameTo(target)) throw IllegalStateException("Atomic write failed.")
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }
}
