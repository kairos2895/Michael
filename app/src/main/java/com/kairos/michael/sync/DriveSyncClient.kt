package com.kairos.michael.sync

import android.content.Context
import com.kairos.michael.crypto.CryptoEnvelope
import com.kairos.michael.crypto.SyncCrypto
import com.kairos.michael.data.InputValidator
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

sealed interface SyncOutcome {
    data class Success(val message: String) : SyncOutcome
    data class TransientRetry(val reason: String) : SyncOutcome
    data class AuthExpired(val reason: String) : SyncOutcome
    data class Failed(val reason: String) : SyncOutcome
}

/**
 * Hardened, dependency-free Google Drive REST client (drive.file scope).
 * Security guarantees:
 * - Strict HTTPS-only host allowlist (oauth2.googleapis.com, www.googleapis.com, and
 *   *.googleusercontent.com strictly for validated media redirect hops).
 * - Manual redirect handling (max 3 hops), relative URL resolution, cross-host Authorization stripping.
 * - Verifies asymmetric ECDSA P-256 manifest signatures + 24h upper-bound clock skew + anti-rollback
 *   + streaming encSha256 before atomically rotating active <-> backup (strictly max 1 backup!).
 * - Never sends decrypted personal text or raw personaId to Drive.
 */
object DriveSyncClient {
    private const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    private const val DRIVE_FILES_URL = "https://www.googleapis.com/drive/v3/files"
    private const val DRIVE_UPLOAD_URL = "https://www.googleapis.com/upload/drive/v3/files"
    private const val FOLDER_NAME = "Michael"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_JSON_RESP_BYTES = 256 * 1024
    private const val MAX_REDIRECT_HOPS = 3
    private const val ALLOWED_BASE_MODEL = "Qwen3-4B"

    private val HEX64_RE = Regex("\\A[a-f0-9]{64}\\z")
    private val DRIVE_ID_RE = Regex("\\A[a-zA-Z0-9_-]{1,128}\\z")
    private val VERSION_RE = Regex("\\A[a-zA-Z0-9._-]{1,32}\\z")

    fun runFullSync(context: Context): SyncOutcome {
        val creds = when (val res = SyncCredentialsStore.loadCredentialsResult(context)) {
            is CredsLoadResult.Loaded -> res.creds
            CredsLoadResult.Missing -> return SyncOutcome.Failed("Drive sync not configured.")
            CredsLoadResult.DeviceLocked -> return markRetry(context, "Device locked — sync will retry on unlock.")
            CredsLoadResult.Corrupted -> return SyncOutcome.AuthExpired("Sync credentials unreadable — reconnect Drive.")
        }
        if (!creds.enabled) return SyncOutcome.Success("Sync paused.")
        if (Thread.currentThread().isInterrupted) return SyncOutcome.TransientRetry("Cancelled")

        sweepStaleTemps(SyncCredentialsStore.adaptersDir(context), "adp_")

        val tokenBytes = when (val tok = fetchAccessToken(creds.clientId, creds.clientSecret, creds.refreshToken)) {
            is TokenResult.Ok -> tok.accessToken
            is TokenResult.AuthError -> return markAuthError(context, tok.reason)
            is TokenResult.Retry -> return markRetry(context, "Retrying later (${tok.reason})")
        }

        try {
            val bearer = String(tokenBytes, StandardCharsets.UTF_8)
            val folderId = when (val fr = findOrCreateFolder(bearer)) {
                is LookupResult.Found -> fr.id
                is LookupResult.AuthDenied -> return markAuthError(context, "Google Drive rejected access — reconnect.")
                else -> return markRetry(context, "Could not access Michael Drive folder.")
            }

            // 1. Claim staged Android outbox atomically before upload (prevents TOCTOU loss).
            val claimed = SyncCredentialsStore.claimOutboxForUpload(context, creds.personaTag)
            if (claimed != null) {
                var uploaded = false
                try {
                    if (claimed.length() in 1L..InputValidator.MAX_ENVELOPE_BYTES.toLong()) {
                        val outboxName = "outbox_${creds.personaTag}_android.jsonl.enc"
                        val existingId = when (val lr = findFileIdInFolder(bearer, folderId, outboxName)) {
                            is LookupResult.Found -> lr.id
                            LookupResult.Missing -> null
                            is LookupResult.AuthDenied -> return markAuthError(context, "Drive authorization rejected.")
                            is LookupResult.Error -> return markRetry(context, "Could not check existing Drive outbox.")
                        }
                        val uploadCode = uploadEncryptedFile(bearer, folderId, existingId, outboxName, claimed)
                        if (uploadCode == 401 || uploadCode == 403) {
                            return markAuthError(context, "Google Drive rejected upload — re-authorize.")
                        }
                        if (uploadCode !in 200..299) {
                            return markRetry(context, "Encrypted outbox upload failed (HTTP $uploadCode).")
                        }
                        claimed.delete()
                        uploaded = true
                    } else {
                        claimed.delete()
                    }
                } finally {
                    if (!uploaded && claimed.exists()) {
                        SyncCredentialsStore.restoreClaimedOutboxIfEmpty(context, creds.personaTag, claimed)
                    }
                }
            }

            if (Thread.currentThread().isInterrupted) return SyncOutcome.TransientRetry("Cancelled")

            // 2. Check ECDSA-signed manifest & auto-download newer adapter (strictly 1 backup max).
            val status = SyncCredentialsStore.loadStatus(context)
            val manifestName = "manifest_${creds.personaTag}.json"
            val manifestId = when (val ml = findFileIdInFolder(bearer, folderId, manifestName)) {
                is LookupResult.Found -> ml.id
                LookupResult.Missing -> null
                is LookupResult.AuthDenied -> return markAuthError(context, "Drive authorization rejected.")
                is LookupResult.Error -> return markRetry(context, "Could not query adapter manifest.")
            }

            var adapterOutcome: AdapterCheckResult = AdapterCheckResult.NoUpdate
            if (manifestId != null) {
                val manifestRaw = downloadBytesBounded(bearer, manifestId, MAX_JSON_RESP_BYTES)
                adapterOutcome = if (manifestRaw == null) {
                    AdapterCheckResult.Warning("Manifest download failed — will retry.")
                } else {
                    maybeDownloadVerifiedAdapter(context, bearer, folderId, creds, status, manifestRaw)
                }
            }

            // 3. Read non-sensitive remote Kaggle training heartbeat (strictly enum state + timestamp).
            var remoteState: String? = status.remoteTrainState
            var remoteUpdatedMs = status.remoteTrainUpdatedAtMs
            val statusLookup = findFileIdInFolder(bearer, folderId, "train_status_${creds.personaTag}.json")
            if (statusLookup is LookupResult.Found) {
                val rawStatus = downloadBytesBounded(bearer, statusLookup.id, 4 * 1024)
                if (rawStatus != null) {
                    val parsedRemote = parseRemoteTrainStatus(rawStatus, creds.personaTag)
                    if (parsedRemote != null) {
                        remoteState = parsedRemote.first
                        remoteUpdatedMs = parsedRemote.second
                    }
                }
            }

            val finalPending = SyncCredentialsStore.hasPendingOutbox(context, creds.personaTag)
            val nowMs = System.currentTimeMillis()
            val updated = SyncCredentialsStore.updateStatus(context) { cur ->
                val base = when (adapterOutcome) {
                    is AdapterCheckResult.Updated -> cur.copy(
                        lastSyncAtMs = nowMs,
                        outboxPending = finalPending,
                        retryCount = 0,
                        activeAdapterPersonaTag = creds.personaTag,
                        activeAdapterVersion = adapterOutcome.version,
                        activeAdapterCreatedAtMs = adapterOutcome.createdAtMs,
                        activeAdapterSha256 = adapterOutcome.adapterSha256,
                        backupAdapterVersion = adapterOutcome.prevVersion,
                        remoteTrainState = remoteState,
                        remoteTrainUpdatedAtMs = remoteUpdatedMs,
                        stateLabel = "Synced • Updated adapter ${adapterOutcome.version}"
                    )
                    is AdapterCheckResult.Warning -> cur.copy(
                        lastSyncAtMs = nowMs,
                        outboxPending = finalPending,
                        retryCount = 0,
                        remoteTrainState = remoteState,
                        remoteTrainUpdatedAtMs = remoteUpdatedMs,
                        stateLabel = "Synced • ${adapterOutcome.reason}".take(100)
                    )
                    AdapterCheckResult.NoUpdate -> cur.copy(
                        lastSyncAtMs = nowMs,
                        outboxPending = finalPending,
                        retryCount = 0,
                        remoteTrainState = remoteState,
                        remoteTrainUpdatedAtMs = remoteUpdatedMs,
                        stateLabel = when (remoteState) {
                            "training" -> "Synced • Training ongoing on Kaggle T4"
                            "error" -> "Synced • Last Kaggle run failed"
                            else -> "Synced"
                        }
                    )
                }
                base
            }
            return SyncOutcome.Success(updated.stateLabel)
        } catch (_: Exception) {
            return markRetry(context, "Network error — will retry automatically.")
        } finally {
            CryptoEnvelope.zeroize(tokenBytes)
        }
    }

    private fun parseRemoteTrainStatus(bytes: ByteArray, expectedTag: String): Pair<String, Long>? {
        return try {
            val text = InputValidator.decodeUtf8Strict(bytes)
            InputValidator.requireSafeJsonDepth(text, 2)
            val obj = JSONObject(text)
            val schema = obj.opt("schemaVersion")
            if (schema !is Int || schema != 1) return null
            if (obj.optString("personaTag", "") != expectedTag) return null
            val st = obj.optString("state", "")
            if (st != "idle" && st != "training" && st != "error") return null
            val updatedAt = when (val v = obj.opt("updatedAtMs")) {
                is Int -> v.toLong()
                is Long -> v
                else -> return null
            }
            val now = System.currentTimeMillis()
            if (updatedAt <= 0L || updatedAt > now + SyncCrypto.MAX_CLOCK_SKEW_MS) return null
            st to updatedAt
        } catch (_: Exception) {
            null
        }
    }

    private sealed interface AdapterCheckResult {
        data object NoUpdate : AdapterCheckResult
        data class Warning(val reason: String) : AdapterCheckResult
        data class Updated(
            val version: String,
            val createdAtMs: Long,
            val adapterSha256: String,
            val prevVersion: String?
        ) : AdapterCheckResult
    }

    private fun maybeDownloadVerifiedAdapter(
        context: Context,
        bearer: String,
        folderId: String,
        creds: SyncCredentials,
        curStatus: SyncStatus,
        manifestBytes: ByteArray
    ): AdapterCheckResult {
        val m = try {
            val text = InputValidator.decodeUtf8Strict(manifestBytes)
            InputValidator.requireSafeJsonDepth(text, 4)
            JSONObject(text)
        } catch (_: Exception) {
            return AdapterCheckResult.Warning("Ignored malformed manifest.")
        }

        val schema = m.opt("schemaVersion")
        if (schema !is Int || schema != 2) return AdapterCheckResult.Warning("Unsupported manifest version.")
        val tag = m.optString("personaTag", "")
        if (tag != creds.personaTag) return AdapterCheckResult.Warning("Ignored manifest for different persona.")
        val version = m.optString("version", "").trim()
        if (!VERSION_RE.matches(version)) return AdapterCheckResult.Warning("Invalid manifest version tag.")
        val createdAtMs = when (val v = m.opt("createdAtMs")) {
            is Int -> v.toLong()
            is Long -> v
            else -> return AdapterCheckResult.Warning("Invalid manifest timestamp.")
        }
        val sizeBytes = when (val v = m.opt("sizeBytes")) {
            is Int -> v.toLong()
            is Long -> v
            else -> return AdapterCheckResult.Warning("Invalid manifest size.")
        }
        val nowMs = System.currentTimeMillis()
        if (createdAtMs <= 0L || createdAtMs > nowMs + SyncCrypto.MAX_CLOCK_SKEW_MS) {
            return AdapterCheckResult.Warning("Rejected manifest timestamp outside clock bounds.")
        }
        val adapterSha = m.optString("adapterSha256", "").lowercase()
        val encSha = m.optString("encSha256", "").lowercase()
        val baseModel = m.optString("baseModel", "")
        val datasetDigest = m.optString("datasetDigest", "").lowercase()
        val encFileName = m.optString("encFileName", "")
        val sigB64 = m.optString("signatureB64", "")
        if (!HEX64_RE.matches(adapterSha) || !HEX64_RE.matches(encSha) || !HEX64_RE.matches(datasetDigest)) {
            return AdapterCheckResult.Warning("Invalid manifest checksum field.")
        }
        if (baseModel != ALLOWED_BASE_MODEL) return AdapterCheckResult.Warning("Rejected manifest base model.")
        if (sizeBytes !in 1L..SyncCrypto.MAX_ADAPTER_BYTES) return AdapterCheckResult.Warning("Invalid adapter size.")
        if (!SyncCrypto.isValidEncFileName(encFileName, tag, version)) {
            return AdapterCheckResult.Warning("Rejected invalid adapter filename.")
        }

        // Anti-rollback scoped per personaTag.
        val currentCreated = if (curStatus.activeAdapterPersonaTag == tag) curStatus.activeAdapterCreatedAtMs else 0L
        if (createdAtMs <= currentCreated) return AdapterCheckResult.NoUpdate

        val canonical = try {
            SyncCrypto.canonicalManifestString(
                tag, version, createdAtMs, adapterSha, encSha, sizeBytes, baseModel, datasetDigest, encFileName
            )
        } catch (_: IllegalArgumentException) {
            return AdapterCheckResult.Warning("Rejected malformed manifest fields.")
        }
        if (!SyncCrypto.verifyManifestSignature(creds.manifestPublicKeyB64, canonical, sigB64)) {
            return AdapterCheckResult.Warning("Blocked manifest with invalid ECDSA signature.")
        }

        val encFileId = when (val lr = findFileIdInFolder(bearer, folderId, encFileName)) {
            is LookupResult.Found -> lr.id
            else -> return AdapterCheckResult.Warning("Adapter file missing on Drive — will retry.")
        }

        val dir = SyncCredentialsStore.adaptersDir(context)
        val tmpFile = File.createTempFile("adp_", ".tmp", dir)
        val activeFile = File(dir, "adapter_${creds.personaTag}_active.gguf.enc")
        val backupFile = File(dir, "adapter_${creds.personaTag}_backup.gguf.enc")
        if (Files.isSymbolicLink(activeFile.toPath()) || Files.isSymbolicLink(backupFile.toPath())) {
            tmpFile.delete()
            return AdapterCheckResult.Warning("Blocked symlink in adapters directory.")
        }

        try {
            val actualEncSha = downloadToFileWithSha256(
                bearer, encFileId, tmpFile, SyncCrypto.MAX_ADAPTER_CIPHERTEXT_BYTES
            ) ?: run {
                tmpFile.delete()
                return AdapterCheckResult.Warning("Adapter download failed — will retry.")
            }
            val match = MessageDigest.isEqual(
                actualEncSha.toByteArray(StandardCharsets.US_ASCII),
                encSha.toByteArray(StandardCharsets.US_ASCII)
            )
            if (!match) {
                tmpFile.delete()
                return AdapterCheckResult.Warning("Blocked adapter with mismatched SHA-256.")
            }

            if (backupFile.exists()) backupFile.delete()
            var movedPrevToBackup = false
            if (activeFile.exists()) {
                moveAtomic(activeFile, backupFile)
                movedPrevToBackup = true
            }
            try {
                moveAtomic(tmpFile, activeFile)
            } catch (e: Exception) {
                if (movedPrevToBackup && backupFile.exists() && !activeFile.exists()) {
                    try {
                        moveAtomic(backupFile, activeFile)
                    } catch (_: Exception) {
                        // Preserve backupFile.
                    }
                }
                throw e
            }

            val prevVer = if (curStatus.activeAdapterPersonaTag == tag) curStatus.activeAdapterVersion else null
            return AdapterCheckResult.Updated(
                version = version,
                createdAtMs = createdAtMs,
                adapterSha256 = adapterSha,
                prevVersion = prevVer
            )
        } catch (_: Exception) {
            tmpFile.delete()
            return AdapterCheckResult.Warning("Adapter update failed — will retry.")
        }
    }

    private fun sweepStaleTemps(dir: File, prefix: String) {
        val cutoff = System.currentTimeMillis() - 60L * 60L * 1000L
        dir.listFiles()?.forEach { f ->
            if (f.isFile && !Files.isSymbolicLink(f.toPath()) &&
                f.name.startsWith(prefix) && f.name.endsWith(".tmp") && f.lastModified() < cutoff
            ) {
                f.delete()
            }
        }
    }

    private fun moveAtomic(src: File, dst: File) {
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            if (!src.renameTo(dst)) throw IllegalStateException("Adapter rotation failed.")
        }
    }

    private sealed interface TokenResult {
        data class Ok(val accessToken: ByteArray) : TokenResult
        data class AuthError(val reason: String) : TokenResult
        data class Retry(val reason: String) : TokenResult
    }

    private fun fetchAccessToken(clientId: String, clientSecret: String, refreshToken: String): TokenResult {
        val secretPart = if (clientSecret.isNotBlank()) {
            "&client_secret=${URLEncoder.encode(clientSecret, "UTF-8")}"
        } else ""
        val body = "grant_type=refresh_token" +
            "&client_id=${URLEncoder.encode(clientId, "UTF-8")}" +
            secretPart +
            "&refresh_token=${URLEncoder.encode(refreshToken, "UTF-8")}"
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val conn = openSecureConnection(TOKEN_URL, allowDownloadHost = false)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.outputStream.use { it.write(bodyBytes) }
            val code = conn.responseCode
            if (code == 400 || code == 401 || code == 403) {
                drainQuietly(conn.errorStream)
                return TokenResult.AuthError("Google Drive authorization expired or revoked.")
            }
            if (code !in 200..299) {
                drainQuietly(conn.errorStream)
                return TokenResult.Retry("Token HTTP $code")
            }
            val resp = readBounded(conn.inputStream, 32 * 1024)
            val json = JSONObject(InputValidator.decodeUtf8Strict(resp))
            val tok = json.optString("access_token", "")
            if (tok.isBlank()) return TokenResult.AuthError("Empty access token.")
            return TokenResult.Ok(tok.toByteArray(StandardCharsets.UTF_8))
        } catch (_: Exception) {
            return TokenResult.Retry("Offline")
        } finally {
            CryptoEnvelope.zeroize(bodyBytes)
            conn.disconnect()
        }
    }

    private sealed interface LookupResult {
        data class Found(val id: String) : LookupResult
        data object Missing : LookupResult
        data object AuthDenied : LookupResult
        data class Error(val code: Int) : LookupResult
    }

    private fun findOrCreateFolder(bearer: String): LookupResult {
        val q = URLEncoder.encode(
            "name = '$FOLDER_NAME' and mimeType = 'application/vnd.google-apps.folder' and 'root' in parents and trashed = false",
            "UTF-8"
        )
        val listUrl = "$DRIVE_FILES_URL?q=$q&orderBy=createdTime&fields=files(id)&pageSize=10"
        val conn = openSecureConnection(listUrl, allowDownloadHost = false)
        try {
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", "Bearer $bearer")
            val code = conn.responseCode
            if (code == 401 || code == 403) {
                drainQuietly(conn.errorStream)
                return LookupResult.AuthDenied
            }
            if (code != 200) {
                drainQuietly(conn.errorStream)
                return LookupResult.Error(code)
            }
            val arr = JSONObject(InputValidator.decodeUtf8Strict(readBounded(conn.inputStream, MAX_JSON_RESP_BYTES)))
                .optJSONArray("files")
            if (arr != null && arr.length() > 0) {
                val id = arr.getJSONObject(0).getString("id")
                return if (DRIVE_ID_RE.matches(id)) LookupResult.Found(id) else LookupResult.Error(502)
            }
        } finally {
            conn.disconnect()
        }

        val createConn = openSecureConnection("$DRIVE_FILES_URL?fields=id", allowDownloadHost = false)
        try {
            createConn.requestMethod = "POST"
            createConn.doOutput = true
            createConn.setRequestProperty("Authorization", "Bearer $bearer")
            createConn.setRequestProperty("Content-Type", "application/json")
            val payload = JSONObject().apply {
                put("name", FOLDER_NAME)
                put("mimeType", "application/vnd.google-apps.folder")
                put("parents", org.json.JSONArray(listOf("root")))
            }.toString().toByteArray(StandardCharsets.UTF_8)
            createConn.outputStream.use { it.write(payload) }
            val code = createConn.responseCode
            if (code == 401 || code == 403) {
                drainQuietly(createConn.errorStream)
                return LookupResult.AuthDenied
            }
            if (code !in 200..299) {
                drainQuietly(createConn.errorStream)
                return LookupResult.Error(code)
            }
            val id = JSONObject(InputValidator.decodeUtf8Strict(readBounded(createConn.inputStream, MAX_JSON_RESP_BYTES)))
                .optString("id")
            return if (DRIVE_ID_RE.matches(id)) LookupResult.Found(id) else LookupResult.Error(502)
        } finally {
            createConn.disconnect()
        }
    }

    private fun findFileIdInFolder(bearer: String, folderId: String, fileName: String): LookupResult {
        require(Regex("\\A[a-zA-Z0-9._-]+\\z").matches(fileName)) { "Unsafe Drive filename." }
        require(DRIVE_ID_RE.matches(folderId)) { "Unsafe Drive folderId." }
        val q = URLEncoder.encode(
            "name = '$fileName' and '$folderId' in parents and trashed = false",
            "UTF-8"
        )
        val conn = openSecureConnection(
            "$DRIVE_FILES_URL?q=$q&orderBy=modifiedTime%20desc&fields=files(id)&pageSize=5",
            allowDownloadHost = false
        )
        try {
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", "Bearer $bearer")
            val code = conn.responseCode
            if (code == 401 || code == 403) {
                drainQuietly(conn.errorStream)
                return LookupResult.AuthDenied
            }
            if (code != 200) {
                drainQuietly(conn.errorStream)
                return LookupResult.Error(code)
            }
            val arr = JSONObject(InputValidator.decodeUtf8Strict(readBounded(conn.inputStream, MAX_JSON_RESP_BYTES)))
                .optJSONArray("files")
            return if (arr != null && arr.length() > 0) {
                val id = arr.getJSONObject(0).getString("id")
                if (DRIVE_ID_RE.matches(id)) LookupResult.Found(id) else LookupResult.Error(502)
            } else {
                LookupResult.Missing
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun uploadEncryptedFile(
        bearer: String,
        folderId: String,
        existingFileId: String?,
        fileName: String,
        file: File
    ): Int {
        if (existingFileId != null) require(DRIVE_ID_RE.matches(existingFileId)) { "Unsafe Drive fileId." }
        val boundary = "mcl_${CryptoEnvelope.randomBytes(12).joinToString("") { "%02x".format(it) }}"
        val url = if (existingFileId != null) {
            "$DRIVE_UPLOAD_URL/$existingFileId?uploadType=media"
        } else {
            "$DRIVE_UPLOAD_URL?uploadType=multipart&fields=id"
        }
        val conn = openSecureConnection(url, allowDownloadHost = false)
        try {
            conn.requestMethod = if (existingFileId != null) "PATCH" else "POST"
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $bearer")
            if (existingFileId != null) {
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                conn.setFixedLengthStreamingMode(file.length())
                conn.outputStream.use { out ->
                    file.inputStream().use { it.copyTo(out, 65_536) }
                }
            } else {
                conn.setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
                val meta = JSONObject().apply {
                    put("name", fileName)
                    put("parents", org.json.JSONArray(listOf(folderId)))
                }.toString()
                val preamble = (
                    "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n" +
                        "--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n"
                    ).toByteArray(StandardCharsets.UTF_8)
                val epilogue = "\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8)
                conn.setFixedLengthStreamingMode(preamble.size.toLong() + file.length() + epilogue.size.toLong())
                conn.outputStream.use { out ->
                    out.write(preamble)
                    file.inputStream().use { it.copyTo(out, 65_536) }
                    out.write(epilogue)
                }
            }
            val code = conn.responseCode
            drainQuietly(if (code in 200..299) conn.inputStream else conn.errorStream)
            return code
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadBytesBounded(bearer: String, fileId: String, maxBytes: Int): ByteArray? {
        if (!DRIVE_ID_RE.matches(fileId)) return null
        val conn = openWithValidatedRedirects("$DRIVE_FILES_URL/$fileId?alt=media", bearer) ?: return null
        return try {
            if (conn.responseCode == 200) readBounded(conn.inputStream, maxBytes) else {
                drainQuietly(conn.errorStream)
                null
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadToFileWithSha256(bearer: String, fileId: String, dst: File, maxBytes: Long): String? {
        if (!DRIVE_ID_RE.matches(fileId)) return null
        val conn = openWithValidatedRedirects("$DRIVE_FILES_URL/$fileId?alt=media", bearer) ?: return null
        try {
            if (conn.responseCode != 200) {
                drainQuietly(conn.errorStream)
                return null
            }
            val hasher = MessageDigest.getInstance("SHA-256")
            var total = 0L
            conn.inputStream.use { input ->
                FileOutputStream(dst).use { out ->
                    val buf = ByteArray(65_536)
                    while (true) {
                        if (Thread.currentThread().isInterrupted) return null
                        val n = input.read(buf)
                        if (n == -1) break
                        total += n
                        if (total > maxBytes) throw IllegalArgumentException("Adapter download exceeded size limit.")
                        hasher.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                    out.fd.sync()
                }
            }
            return SyncCrypto.toHex(hasher.digest())
        } finally {
            conn.disconnect()
        }
    }

    private fun openWithValidatedRedirects(initialUrl: String, bearer: String): HttpsURLConnection? {
        var current = initialUrl
        val initialHost = URL(initialUrl).host.lowercase()
        for (hop in 0..MAX_REDIRECT_HOPS) {
            val conn = openSecureConnection(current, allowDownloadHost = hop > 0)
            if (conn.url.host.lowercase() == initialHost) {
                conn.setRequestProperty("Authorization", "Bearer $bearer")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val next = conn.getHeaderField("Location")
                drainQuietly(conn.errorStream)
                conn.disconnect()
                if (next.isNullOrBlank()) return null
                current = URL(URL(current), next).toString()
                continue
            }
            return conn
        }
        return null
    }

    private fun openSecureConnection(rawUrl: String, allowDownloadHost: Boolean): HttpsURLConnection {
        val url = URL(rawUrl)
        require(url.protocol.equals("https", ignoreCase = true)) { "Non-HTTPS endpoint blocked." }
        require(url.userInfo == null) { "URL userinfo blocked." }
        require(url.port == -1 || url.port == 443) { "Unexpected port blocked." }
        val host = url.host.lowercase()
        val allowed = host == "oauth2.googleapis.com" ||
            host == "www.googleapis.com" ||
            (allowDownloadHost && host.endsWith(".googleusercontent.com"))
        require(allowed) { "Disallowed remote host blocked." }

        val conn = url.openConnection() as HttpsURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.useCaches = false
        return conn
    }

    private fun drainQuietly(stream: java.io.InputStream?) {
        if (stream == null) return
        try {
            stream.use { readBounded(it, 16 * 1024) }
        } catch (_: Exception) {
        }
    }

    private fun readBounded(stream: java.io.InputStream, maxBytes: Int): ByteArray {
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                total += n
                if (total > maxBytes) throw IllegalArgumentException("Response exceeded size cap.")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun markRetry(context: Context, msg: String): SyncOutcome.TransientRetry {
        SyncCredentialsStore.updateStatus(context) { cur ->
            cur.copy(stateLabel = msg.take(100), retryCount = cur.retryCount + 1)
        }
        return SyncOutcome.TransientRetry(msg)
    }

    private fun markAuthError(context: Context, msg: String): SyncOutcome.AuthExpired {
        SyncCredentialsStore.updateStatus(context) { cur ->
            cur.copy(stateLabel = msg.take(100))
        }
        return SyncOutcome.AuthExpired(msg)
    }
}
