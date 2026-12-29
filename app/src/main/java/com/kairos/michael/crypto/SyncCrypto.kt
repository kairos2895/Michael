package com.kairos.michael.crypto

import com.kairos.michael.data.InputValidator
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Arrays
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Streaming chunked authenticated encryption ("MCA1") for large binary LoRA adapters (~40-100 MB)
 * and asymmetric ECDSA P-256 (SHA256withECDSA) manifest verification shared identically with
 * Python (training/crypto_envelope.py).
 *
 * Security design:
 * - Zero passphrase-derived material appears in `manifest.json` or Android `sync_creds.bin`.
 *   Android stores ONLY the P-256 public key (SPKI DER base64) — it cannot forge manifests
 *   and cannot be used to brute-force the export passphrase offline.
 *
 * MCA1 Header (57 bytes, included in every chunk's AES-GCM AAD along with uint32 chunkIndex):
 *   [0..3]   Magic "MCA1" (4B)
 *   [4]      Version = 0x01 (1B)
 *   [5..8]   PBKDF2 iterations, uint32 BE (4B)
 *   [9..40]  Salt (32B)
 *   [41..44] Chunk plaintext size, uint32 BE (4B, max 4 MB)
 *   [45..48] Total chunk count, uint32 BE (4B)
 *   [49..56] Total plaintext size, uint64 BE (8B, max 250 MB)
 */
object SyncCrypto {
    private val MCA_MAGIC = byteArrayOf('M'.code.toByte(), 'C'.code.toByte(), 'A'.code.toByte(), '1'.code.toByte())
    private const val MCA_VERSION: Byte = 1
    private const val MCA_HEADER_SIZE = 57
    private const val SALT_SIZE = 32
    private const val IV_SIZE = 12
    private const val TAG_BYTES = 16
    private const val GCM_TAG_BITS = 128

    const val DEFAULT_CHUNK_SIZE = 1024 * 1024 // 1 MB
    const val MAX_CHUNK_SIZE = 4 * 1024 * 1024
    const val MAX_ADAPTER_BYTES = 250L * 1024L * 1024L // 250 MB plaintext cap
    // Worst-case overhead for 250 MB with 4096 B chunks is ~2.05 MB -> 4 MB margin is safe.
    const val MAX_ADAPTER_CIPHERTEXT_BYTES = MAX_ADAPTER_BYTES + 4L * 1024L * 1024L

    const val MAX_CLOCK_SKEW_MS = 24L * 60L * 60L * 1000L

    private val HEX16_RE = Regex("\\A[a-f0-9]{16}\\z")
    private val HEX64_RE = Regex("\\A[a-f0-9]{64}\\z")
    private val VERSION_RE = Regex("\\A[a-zA-Z0-9._-]{1,32}\\z")
    private val BASE_MODEL_RE = Regex("\\A[a-zA-Z0-9._/-]{1,64}\\z")
    private val ENC_FILE_RE = Regex("\\Aadapter_[a-f0-9]{16}_[a-zA-Z0-9._-]{1,32}\\.gguf\\.enc\\z")

    /**
     * Privacy-preserving Drive identifier — raw personaId never leaves the device in filenames.
     */
    fun personaTag(personaId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("michael-sync-tag-v1:$personaId".toByteArray(StandardCharsets.UTF_8))
        return buildString(16) {
            for (i in 0 until 8) {
                val b = digest[i].toInt() and 0xFF
                append(HEX[b ushr 4])
                append(HEX[b and 0x0F])
            }
        }
    }

    fun isValidEncFileName(encFileName: String, personaTag: String, version: String): Boolean {
        if (!HEX16_RE.matches(personaTag) || !VERSION_RE.matches(version)) return false
        return ENC_FILE_RE.matches(encFileName) && encFileName == "adapter_${personaTag}_${version}.gguf.enc"
    }

    fun canonicalManifestString(
        personaTag: String,
        version: String,
        createdAtMs: Long,
        adapterSha256: String,
        encSha256: String,
        sizeBytes: Long,
        baseModel: String,
        datasetDigest: String,
        encFileName: String
    ): String {
        require(HEX16_RE.matches(personaTag)) { "Invalid personaTag in manifest." }
        require(VERSION_RE.matches(version)) { "Invalid version in manifest." }
        require(createdAtMs > 0L) { "Invalid createdAtMs in manifest." }
        val aSha = adapterSha256.lowercase()
        val eSha = encSha256.lowercase()
        val dDig = datasetDigest.lowercase()
        require(HEX64_RE.matches(aSha)) { "Invalid adapterSha256 in manifest." }
        require(HEX64_RE.matches(eSha)) { "Invalid encSha256 in manifest." }
        require(sizeBytes in 1L..MAX_ADAPTER_BYTES) { "Invalid sizeBytes in manifest." }
        require(BASE_MODEL_RE.matches(baseModel)) { "Invalid baseModel in manifest." }
        require(HEX64_RE.matches(dDig)) { "Invalid datasetDigest in manifest." }
        require(isValidEncFileName(encFileName, personaTag, version)) { "Invalid encFileName in manifest." }
        return listOf(
            "v2",
            personaTag,
            version,
            createdAtMs.toString(),
            aSha,
            eSha,
            sizeBytes.toString(),
            baseModel,
            dDig,
            encFileName
        ).joinToString("|")
    }

    fun parseManifestPublicKey(spkiBase64: String): ECPublicKey? {
        val clean = spkiBase64.trim()
        if (clean.length !in 80..256) return null
        return try {
            val der = Base64.getDecoder().decode(clean)
            if (der.size !in 64..160) return null
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der)) as? ECPublicKey
                ?: return null
            if (key.params.order.bitLength() != 256) null else key
        } catch (_: Exception) {
            null
        }
    }

    fun isValidManifestPublicKeyB64(spkiBase64: String): Boolean =
        parseManifestPublicKey(spkiBase64) != null

    /**
     * Verifies a DER-encoded ECDSA P-256 signature (base64) over the canonical v2 manifest string.
     */
    fun verifyManifestSignature(spkiBase64: String, canonical: String, sigBase64: String): Boolean {
        val cleanSig = sigBase64.trim()
        if (cleanSig.length !in 80..128) return false
        val pubKey = parseManifestPublicKey(spkiBase64) ?: return false
        return try {
            val sigBytes = Base64.getDecoder().decode(cleanSig)
            if (sigBytes.size !in 64..80) return false
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(pubKey)
            verifier.update(canonical.toByteArray(StandardCharsets.UTF_8))
            verifier.verify(sigBytes)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Streams plaintext adapter bytes into an MCA1 encrypted file and returns SHA-256 of ciphertext.
     */
    fun encryptStream(
        input: InputStream,
        plainSize: Long,
        output: OutputStream,
        passphrase: CharArray,
        iterations: Int = CryptoEnvelope.DEFAULT_PBKDF2_ITERATIONS,
        chunkSize: Int = DEFAULT_CHUNK_SIZE
    ): String {
        InputValidator.validatePassphrase(passphrase)
        require(plainSize in 1L..MAX_ADAPTER_BYTES) { "Adapter size out of bounds." }
        require(chunkSize in 4096..MAX_CHUNK_SIZE) { "Invalid chunk size." }
        require(iterations in CryptoEnvelope.MIN_PBKDF2_ITERATIONS..CryptoEnvelope.MAX_PBKDF2_ITERATIONS) {
            "Invalid iteration count."
        }

        val totalChunks = ((plainSize + chunkSize - 1L) / chunkSize).toInt()
        val salt = CryptoEnvelope.randomBytes(SALT_SIZE)
        val key = derivePassphraseKey(passphrase, salt, iterations)
        val encHasher = MessageDigest.getInstance("SHA-256")
        val aadBuf = ByteArray(MCA_HEADER_SIZE + 4)
        val buf = ByteArray(chunkSize)
        try {
            val header = ByteBuffer.allocate(MCA_HEADER_SIZE).apply {
                put(MCA_MAGIC)
                put(MCA_VERSION)
                putInt(iterations)
                put(salt)
                putInt(chunkSize)
                putInt(totalChunks)
                putLong(plainSize)
            }.array()
            System.arraycopy(header, 0, aadBuf, 0, MCA_HEADER_SIZE)

            val dos = DataOutputStream(output)
            dos.write(header)
            encHasher.update(header)

            var remaining = plainSize
            for (idx in 0 until totalChunks) {
                val want = minOf(chunkSize.toLong(), remaining).toInt()
                var got = 0
                while (got < want) {
                    val n = input.read(buf, got, want - got)
                    require(n > 0) { "Unexpected EOF while encrypting adapter." }
                    got += n
                }
                remaining -= got

                putChunkIndex(aadBuf, MCA_HEADER_SIZE, idx)
                val iv = CryptoEnvelope.randomBytes(IV_SIZE)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(aadBuf)
                val ct = cipher.doFinal(buf, 0, got)

                val lenBytes = ByteBuffer.allocate(4).putInt(ct.size).array()
                dos.write(iv)
                dos.write(lenBytes)
                dos.write(ct)
                encHasher.update(iv)
                encHasher.update(lenBytes)
                encHasher.update(ct)
            }
            dos.flush()
            return toHex(encHasher.digest())
        } finally {
            CryptoEnvelope.zeroize(key)
            CryptoEnvelope.zeroize(buf)
        }
    }

    /**
     * Streams MCA1 ciphertext into plaintext output while verifying EVERY chunk's GCM tag
     * and exact chunk lengths, returning SHA-256 of the decrypted adapter bytes.
     */
    fun decryptStream(
        input: InputStream,
        output: OutputStream,
        passphrase: CharArray
    ): String {
        InputValidator.validatePassphrase(passphrase)
        val dis = DataInputStream(input)
        val header = ByteArray(MCA_HEADER_SIZE)
        dis.readFully(header)

        val bb = ByteBuffer.wrap(header)
        val magic = ByteArray(4)
        bb.get(magic)
        require(Arrays.equals(magic, MCA_MAGIC)) { "Invalid MCA1 magic header." }
        require(bb.get() == MCA_VERSION) { "Unsupported MCA1 version." }
        val iterations = bb.int
        require(iterations in CryptoEnvelope.MIN_PBKDF2_ITERATIONS..CryptoEnvelope.MAX_PBKDF2_ITERATIONS) {
            "Unsupported MCA1 KDF iterations."
        }
        val salt = ByteArray(SALT_SIZE)
        bb.get(salt)
        val chunkSize = bb.int
        require(chunkSize in 4096..MAX_CHUNK_SIZE) { "Invalid MCA1 chunk size." }
        val totalChunks = bb.int
        val plainSize = bb.long
        require(plainSize in 1L..MAX_ADAPTER_BYTES) { "Invalid MCA1 plain size." }
        val expectedChunks = ((plainSize + chunkSize - 1L) / chunkSize).toInt()
        require(totalChunks == expectedChunks) { "MCA1 chunk count mismatch." }

        val key = derivePassphraseKey(passphrase, salt, iterations)
        val plainHasher = MessageDigest.getInstance("SHA-256")
        val aadBuf = ByteArray(MCA_HEADER_SIZE + 4)
        System.arraycopy(header, 0, aadBuf, 0, MCA_HEADER_SIZE)

        var totalWritten = 0L
        try {
            for (idx in 0 until totalChunks) {
                val expectedPlainLen = if (idx < totalChunks - 1) {
                    chunkSize
                } else {
                    (plainSize - (idx.toLong() * chunkSize.toLong())).toInt()
                }
                val iv = ByteArray(IV_SIZE)
                dis.readFully(iv)
                val ctLen = dis.readInt()
                require(ctLen == expectedPlainLen + TAG_BYTES) { "Invalid MCA1 chunk frame length." }
                val ct = ByteArray(ctLen)
                dis.readFully(ct)

                putChunkIndex(aadBuf, MCA_HEADER_SIZE, idx)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(aadBuf)
                val plain = cipher.doFinal(ct)
                try {
                    output.write(plain)
                    plainHasher.update(plain)
                    totalWritten += plain.size
                    require(totalWritten <= plainSize) { "MCA1 output exceeded declared size." }
                } finally {
                    CryptoEnvelope.zeroize(plain)
                }
            }
            require(totalWritten == plainSize) { "MCA1 decrypted size mismatch." }
            require(dis.read() == -1) { "Unexpected trailing bytes in MCA1 stream." }
            output.flush()
            return toHex(plainHasher.digest())
        } finally {
            CryptoEnvelope.zeroize(key)
        }
    }

    private fun derivePassphraseKey(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val byteBuf = StandardCharsets.UTF_8.encode(CharBuffer.wrap(passphrase))
        val pwBytes = ByteArray(byteBuf.remaining())
        byteBuf.get(pwBytes)
        if (byteBuf.hasArray()) CryptoEnvelope.zeroize(byteBuf.array())
        try {
            return CryptoEnvelope.pbkdf2HmacSha256(pwBytes, salt, iterations, 32)
        } finally {
            CryptoEnvelope.zeroize(pwBytes)
        }
    }

    private fun putChunkIndex(buf: ByteArray, offset: Int, idx: Int) {
        buf[offset] = (idx ushr 24).toByte()
        buf[offset + 1] = (idx ushr 16).toByte()
        buf[offset + 2] = (idx ushr 8).toByte()
        buf[offset + 3] = idx.toByte()
    }

    fun toHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(HEX[v ushr 4])
            append(HEX[v and 0x0F])
        }
    }

    private const val HEX = "0123456789abcdef"
}
