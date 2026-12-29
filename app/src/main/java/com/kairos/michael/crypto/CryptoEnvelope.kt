package com.kairos.michael.crypto

import com.kairos.michael.data.InputValidator
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Arrays
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JVM/Android cryptography primitives shared identically across Android,
 * Python (training/crypto_envelope.py), and Web PWA (web/crypto.js).
 *
 * Cross-platform encrypted export format ("MCL1"):
 *   [0..3]   Magic "MCL1" (4 bytes)
 *   [4]      Format version = 0x01 (1 byte)
 *   [5..8]   PBKDF2-HMAC-SHA256 iterations, uint32 big-endian (4 bytes)
 *   [9..40]  Salt (32 bytes)
 *   [41..52] AES-GCM IV / nonce (12 bytes)
 *   [53..56] Plaintext payload length, uint32 big-endian (4 bytes)
 *   [57..]   AES-256-GCM ciphertext + 16-byte authentication tag
 *
 * The entire 57-byte header is authenticated as AES-GCM AAD.
 * Persona names are intentionally omitted from the header so cloud storage sees zero metadata.
 */
object CryptoEnvelope {
    private val MAGIC = byteArrayOf('M'.code.toByte(), 'C'.code.toByte(), 'L'.code.toByte(), '1'.code.toByte())
    private const val VERSION: Byte = 1
    private const val HEADER_SIZE = 4 + 1 + 4 + 32 + 12 + 4 // 57 bytes
    private const val SALT_SIZE = 32
    private const val IV_SIZE = 12
    private const val KEY_SIZE_BYTES = 32
    private const val GCM_TAG_BITS = 128
    private const val GCM_TAG_BYTES = 16

    // OWASP 2023+ recommendation for PBKDF2-HMAC-SHA256.
    const val DEFAULT_PBKDF2_ITERATIONS = 600_000
    const val MIN_PBKDF2_ITERATIONS = 100_000
    const val MAX_PBKDF2_ITERATIONS = 2_000_000

    private const val LOCAL_MAGIC_BYTE: Byte = 0x4D // 'M'
    private const val LOCAL_VERSION_BYTE: Byte = 0x01

    private val secureRandom = SecureRandom()

    fun randomBytes(length: Int): ByteArray {
        val out = ByteArray(length)
        secureRandom.nextBytes(out)
        return out
    }

    /**
     * Encrypts UTF-8 payload bytes using a user passphrase into the portable MCL1 envelope.
     * Caller should zeroize [passphrase] when finished (this function does not mutate it).
     */
    fun encryptWithPassphrase(
        plaintext: ByteArray,
        passphrase: CharArray,
        iterations: Int = DEFAULT_PBKDF2_ITERATIONS
    ): ByteArray {
        InputValidator.validatePassphrase(passphrase)
        require(plaintext.size <= InputValidator.MAX_JSONL_BYTES) {
            "Payload exceeds maximum allowed size."
        }
        require(iterations in MIN_PBKDF2_ITERATIONS..MAX_PBKDF2_ITERATIONS) {
            "Invalid PBKDF2 iteration count."
        }

        val salt = randomBytes(SALT_SIZE)
        val iv = randomBytes(IV_SIZE)
        val keyBytes = derivePbkdf2Key(passphrase, salt, iterations)
        try {
            val header = buildHeader(iterations, salt, iv, plaintext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            cipher.updateAAD(header)
            val ciphertext = cipher.doFinal(plaintext)
            return ByteArray(header.size + ciphertext.size).apply {
                System.arraycopy(header, 0, this, 0, header.size)
                System.arraycopy(ciphertext, 0, this, header.size, ciphertext.size)
            }
        } finally {
            zeroize(keyBytes)
        }
    }

    /**
     * Decrypts and authenticates an MCL1 envelope using [passphrase].
     * Strictly checks magic, version, iteration bounds, and payload length before allocating/decrypting.
     */
    fun decryptWithPassphrase(envelope: ByteArray, passphrase: CharArray): ByteArray {
        InputValidator.validatePassphrase(passphrase)
        require(envelope.size in (HEADER_SIZE + GCM_TAG_BYTES)..InputValidator.MAX_ENVELOPE_BYTES) {
            "Encrypted file size is invalid."
        }

        val header = envelope.copyOfRange(0, HEADER_SIZE)
        val buffer = ByteBuffer.wrap(header)
        val magic = ByteArray(4)
        buffer.get(magic)
        require(Arrays.equals(magic, MAGIC)) { "Not a valid MCL1 encrypted file." }

        val version = buffer.get()
        require(version == VERSION) { "Unsupported MCL1 format version." }

        val iterations = buffer.int
        require(iterations in MIN_PBKDF2_ITERATIONS..MAX_PBKDF2_ITERATIONS) {
            "Unsupported KDF iteration count."
        }

        val salt = ByteArray(SALT_SIZE)
        buffer.get(salt)
        val iv = ByteArray(IV_SIZE)
        buffer.get(iv)

        val payloadLen = buffer.int
        require(payloadLen in 0..InputValidator.MAX_JSONL_BYTES) {
            "Declared payload size exceeds limit."
        }
        val expectedTotal = HEADER_SIZE + payloadLen + GCM_TAG_BYTES
        require(envelope.size == expectedTotal) {
            "Encrypted file length does not match authenticated header."
        }

        val keyBytes = derivePbkdf2Key(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(keyBytes, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            cipher.updateAAD(header)
            val plaintext = cipher.doFinal(envelope, HEADER_SIZE, envelope.size - HEADER_SIZE)
            require(plaintext.size == payloadLen) { "Decrypted length mismatch." }
            return plaintext
        } finally {
            zeroize(keyBytes)
        }
    }

    /**
     * Encrypts a local per-persona vault file using a derived HKDF subkey and AAD bound to [personaId].
     * Format: [0] 0x4D, [1] 0x01, [2..33] HKDF salt (32B), [34..45] IV (12B), [46..] ciphertext + tag.
     */
    fun encryptLocalBlob(masterKey: ByteArray, personaId: String, plaintext: ByteArray): ByteArray {
        require(masterKey.size == KEY_SIZE_BYTES) { "Master key must be 32 bytes." }
        val salt = randomBytes(SALT_SIZE)
        val iv = randomBytes(IV_SIZE)
        val info = "michael-vault-v1|$personaId".toByteArray(StandardCharsets.UTF_8)
        val subkey = hkdfSha256(masterKey, salt, info, KEY_SIZE_BYTES)
        try {
            val header = ByteArray(2 + SALT_SIZE + IV_SIZE)
            header[0] = LOCAL_MAGIC_BYTE
            header[1] = LOCAL_VERSION_BYTE
            System.arraycopy(salt, 0, header, 2, SALT_SIZE)
            System.arraycopy(iv, 0, header, 2 + SALT_SIZE, IV_SIZE)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(subkey, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            cipher.updateAAD(header)
            cipher.updateAAD(info)
            val ciphertext = cipher.doFinal(plaintext)

            return ByteArray(header.size + ciphertext.size).apply {
                System.arraycopy(header, 0, this, 0, header.size)
                System.arraycopy(ciphertext, 0, this, header.size, ciphertext.size)
            }
        } finally {
            zeroize(subkey)
        }
    }

    fun decryptLocalBlob(masterKey: ByteArray, personaId: String, blob: ByteArray): ByteArray {
        require(masterKey.size == KEY_SIZE_BYTES) { "Master key must be 32 bytes." }
        val headerSize = 2 + SALT_SIZE + IV_SIZE
        require(blob.size in (headerSize + GCM_TAG_BYTES)..InputValidator.MAX_ENVELOPE_BYTES) {
            "Local vault blob size is invalid."
        }
        require(blob[0] == LOCAL_MAGIC_BYTE && blob[1] == LOCAL_VERSION_BYTE) {
            "Local vault blob header invalid."
        }
        val header = blob.copyOfRange(0, headerSize)
        val salt = blob.copyOfRange(2, 2 + SALT_SIZE)
        val iv = blob.copyOfRange(2 + SALT_SIZE, headerSize)
        val info = "michael-vault-v1|$personaId".toByteArray(StandardCharsets.UTF_8)
        val subkey = hkdfSha256(masterKey, salt, info, KEY_SIZE_BYTES)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(subkey, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            cipher.updateAAD(header)
            cipher.updateAAD(info)
            return cipher.doFinal(blob, headerSize, blob.size - headerSize)
        } finally {
            zeroize(subkey)
        }
    }

    /**
     * Standard RFC 5869 HKDF-SHA256 for domain-separated per-persona key derivation.
     */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * 32)) { "Invalid HKDF output length." }
        val mac = Mac.getInstance("HmacSHA256")
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        mac.init(SecretKeySpec(actualSalt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        try {
            val out = ByteArray(length)
            var t = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < length) {
                mac.init(SecretKeySpec(prk, "HmacSHA256"))
                mac.update(t)
                mac.update(info)
                mac.update(counter.toByte())
                val next = mac.doFinal()
                zeroize(t)
                t = next
                val copyLen = minOf(t.size, length - offset)
                System.arraycopy(t, 0, out, offset, copyLen)
                offset += copyLen
                counter++
            }
            zeroize(t)
            return out
        } finally {
            zeroize(prk)
        }
    }

    private fun buildHeader(iterations: Int, salt: ByteArray, iv: ByteArray, payloadLen: Int): ByteArray =
        ByteBuffer.allocate(HEADER_SIZE).apply {
            put(MAGIC)
            put(VERSION)
            putInt(iterations)
            put(salt)
            put(iv)
            putInt(payloadLen)
        }.array()

    private fun derivePbkdf2Key(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val byteBuf = StandardCharsets.UTF_8.encode(CharBuffer.wrap(passphrase))
        val utf8Bytes = ByteArray(byteBuf.remaining())
        byteBuf.get(utf8Bytes)
        if (byteBuf.hasArray()) {
            zeroize(byteBuf.array())
        }
        try {
            return pbkdf2HmacSha256(utf8Bytes, salt, iterations, KEY_SIZE_BYTES)
        } finally {
            zeroize(utf8Bytes)
        }
    }

    /**
     * Direct RFC 2898 PBKDF2-HMAC-SHA256 operating directly on UTF-8 bytes so Android,
     * Python hashlib.pbkdf2_hmac, and Web Crypto crypto.subtle agree byte-for-byte
     * even for Unicode/emoji passphrases. Reuses scratch buffers and checks interruption.
     */
    internal fun pbkdf2HmacSha256(
        passwordBytes: ByteArray,
        salt: ByteArray,
        iterations: Int,
        dkLen: Int
    ): ByteArray {
        val hLen = 32
        val blocks = (dkLen + hLen - 1) / hLen
        val out = ByteArray(dkLen)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(passwordBytes, "HmacSHA256"))

        val blockIndexBuf = ByteArray(4)
        val u = ByteArray(hLen)
        val next = ByteArray(hLen)
        val t = ByteArray(hLen)
        var outOffset = 0
        try {
            for (block in 1..blocks) {
                blockIndexBuf[0] = (block ushr 24).toByte()
                blockIndexBuf[1] = (block ushr 16).toByte()
                blockIndexBuf[2] = (block ushr 8).toByte()
                blockIndexBuf[3] = block.toByte()

                mac.reset()
                mac.update(salt)
                mac.update(blockIndexBuf)
                mac.doFinal(u, 0)
                System.arraycopy(u, 0, t, 0, hLen)

                for (i in 2..iterations) {
                    if ((i and 0x3FFF) == 0 && Thread.currentThread().isInterrupted) {
                        throw InterruptedException("Key derivation cancelled.")
                    }
                    mac.reset()
                    mac.update(u)
                    mac.doFinal(next, 0)
                    for (j in 0 until hLen) {
                        t[j] = (t[j].toInt() xor next[j].toInt()).toByte()
                    }
                    System.arraycopy(next, 0, u, 0, hLen)
                }

                val copyLen = minOf(hLen, dkLen - outOffset)
                System.arraycopy(t, 0, out, outOffset, copyLen)
                outOffset += copyLen
            }
            return out
        } finally {
            zeroize(u)
            zeroize(next)
            zeroize(t)
        }
    }

    fun zeroize(bytes: ByteArray?) {
        if (bytes != null) Arrays.fill(bytes, 0.toByte())
    }

    fun zeroize(chars: CharArray?) {
        if (chars != null) Arrays.fill(chars, '\u0000')
    }
}
