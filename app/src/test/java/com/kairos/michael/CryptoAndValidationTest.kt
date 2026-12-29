package com.kairos.michael

import com.kairos.michael.crypto.CryptoEnvelope
import com.kairos.michael.crypto.SyncCrypto
import com.kairos.michael.data.InputValidator
import com.kairos.michael.data.PersonalityPromptBank
import com.kairos.michael.model.DpoPairRecord
import com.kairos.michael.model.ResponseRecord
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class CryptoAndValidationTest {

    @Test
    fun mcl1RoundTripAsciiAndUnicode() {
        val payload = "{\"type\":\"meta\",\"note\":\"héllo 世界 🚀\"}".toByteArray(StandardCharsets.UTF_8)
        val pass = "correct-horse-battery-🚀".toCharArray()
        val env = CryptoEnvelope.encryptWithPassphrase(payload, pass, iterations = 100_000)
        val out = CryptoEnvelope.decryptWithPassphrase(env, pass)
        assertArrayEquals(payload, out)
    }

    @Test(expected = Exception::class)
    fun mcl1RejectsWrongPassphrase() {
        val env = CryptoEnvelope.encryptWithPassphrase(
            "secret".toByteArray(StandardCharsets.UTF_8),
            "right-passphrase-123".toCharArray(),
            iterations = 100_000
        )
        CryptoEnvelope.decryptWithPassphrase(env, "wrong-passphrase-123".toCharArray())
    }

    @Test(expected = Exception::class)
    fun mcl1RejectsTamperedHeader() {
        val env = CryptoEnvelope.encryptWithPassphrase(
            "secret".toByteArray(StandardCharsets.UTF_8),
            "right-passphrase-123".toCharArray(),
            iterations = 100_000
        )
        env[8] = (env[8].toInt() xor 1).toByte()
        CryptoEnvelope.decryptWithPassphrase(env, "right-passphrase-123".toCharArray())
    }

    @Test(expected = IllegalArgumentException::class)
    fun mcl1RejectsWeakIterationDowngrade() {
        val env = CryptoEnvelope.encryptWithPassphrase(
            "secret".toByteArray(StandardCharsets.UTF_8),
            "right-passphrase-123".toCharArray(),
            iterations = 100_000
        )
        val tampered = env.copyOf()
        ByteBuffer.wrap(tampered, 5, 4).putInt(1)
        CryptoEnvelope.decryptWithPassphrase(tampered, "right-passphrase-123".toCharArray())
    }

    @Test(expected = IllegalArgumentException::class)
    fun passphraseCountsCodePointsNotUtf16Units() {
        // 9 code points (10 UTF-16 code units because 🚀 is a surrogate pair) -> MUST reject!
        InputValidator.validatePassphrase("12345678🚀".toCharArray())
    }

    @Test(expected = IllegalArgumentException::class)
    fun jsonDepthScannerBlocksDeepNesting() {
        val deep = "[".repeat(25) + "]".repeat(25)
        InputValidator.requireSafeJsonDepth(deep)
    }

    @Test(expected = IllegalArgumentException::class)
    fun validatorRejectsIdenticalDpoPair() {
        InputValidator.validateDpoRecord(
            DpoPairRecord(
                id = "dpo_1",
                personaId = "default",
                prompt = "p",
                candidateA = "same",
                candidateB = "same",
                chosen = "same",
                rejected = "same",
                source = "manual",
                createdAtMs = 1L
            ),
            "default"
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun validatorRejectsUnknownAxis() {
        InputValidator.validateResponseRecord(
            ResponseRecord(
                id = "ans_1",
                personaId = "default",
                promptId = "v01",
                axis = "bogus_axis",
                contextTag = "general",
                format = "text",
                question = "Q?",
                answerText = "A",
                createdAtMs = 1L
            ),
            "default"
        )
    }

    @Test
    fun localPersonaSubkeysAreCryptographicallyIsolated() {
        val master = CryptoEnvelope.randomBytes(32)
        val data = "only-for-work".toByteArray(StandardCharsets.UTF_8)
        val blob = CryptoEnvelope.encryptLocalBlob(master, "work-me", data)

        val ok = CryptoEnvelope.decryptLocalBlob(master, "work-me", blob)
        assertArrayEquals(data, ok)

        var failed = false
        try {
            CryptoEnvelope.decryptLocalBlob(master, "default", blob)
        } catch (_: Exception) {
            failed = true
        }
        assertTrue("Cross-persona decryption MUST fail", failed)
    }

    @Test
    fun personaIdValidatorBlocksPathTraversal() {
        assertTrue(InputValidator.isValidPersonaId("default"))
        assertTrue(InputValidator.isValidPersonaId("work-me_2027"))
        assertFalse(InputValidator.isValidPersonaId("../escape"))
        assertFalse(InputValidator.isValidPersonaId("a/b"))
        assertFalse(InputValidator.isValidPersonaId("UPPER"))
        assertFalse(InputValidator.isValidPersonaId(""))

        val f1 = InputValidator.personaVaultFileName("work-me")
        val f2 = InputValidator.personaVaultFileName("casual-me")
        assertFalse(f1.contains("work-me"))
        assertNotEquals(f1, f2)
        assertEquals(f1, InputValidator.personaVaultFileName("work-me"))
    }

    @Test
    fun promptBankBalancesAndAvoidsDuplicatesAndDeterministicHoldout() {
        val deck = PersonalityPromptBank.pickBalancedDeck(emptyList(), emptySet(), 10)
        assertEquals(10, deck.size)
        assertEquals(10, deck.map { it.id }.toSet().size)

        val h1 = PersonalityPromptBank.isHoldoutPrompt("default", "v01")
        assertEquals(h1, PersonalityPromptBank.isHoldoutPrompt("default", "v01"))

        val answered = deck.map {
            ResponseRecord(
                id = "r_${it.id}",
                personaId = "default",
                promptId = it.id,
                axis = it.axis.id,
                contextTag = it.contextTag,
                format = it.format.id,
                question = it.question,
                answerText = "ok",
                createdAtMs = 1L
            )
        }
        val next = PersonalityPromptBank.pickBalancedDeck(answered, emptySet(), 10)
        val overlap = next.map { it.id }.intersect(deck.map { it.id }.toSet())
        assertTrue("Next deck should not repeat answered prompts", overlap.isEmpty())
    }

    @Test
    fun mca1MultiChunkRoundTripAndSha256() {
        // 11,500 bytes across 3 chunks (chunkSize = 4096)
        val plain = ByteArray(11_500) { i -> ((i * 37 + 13) and 0xFF).toByte() }
        val pass = "adapter-sync-passphrase-🚀".toCharArray()
        val encOut = ByteArrayOutputStream()
        val encSha = SyncCrypto.encryptStream(
            ByteArrayInputStream(plain),
            plain.size.toLong(),
            encOut,
            pass,
            iterations = 100_000,
            chunkSize = 4096
        )
        val encBytes = encOut.toByteArray()
        val expectedEncSha = SyncCrypto.toHex(MessageDigest.getInstance("SHA-256").digest(encBytes))
        assertEquals(expectedEncSha, encSha)

        val decOut = ByteArrayOutputStream()
        val plainSha = SyncCrypto.decryptStream(ByteArrayInputStream(encBytes), decOut, pass)
        assertArrayEquals(plain, decOut.toByteArray())
        val expectedPlainSha = SyncCrypto.toHex(MessageDigest.getInstance("SHA-256").digest(plain))
        assertEquals(expectedPlainSha, plainSha)
    }

    @Test(expected = Exception::class)
    fun mca1RejectsChunkTamper() {
        val plain = ByteArray(9_000) { i -> (i and 0xFF).toByte() }
        val pass = "adapter-sync-passphrase-123".toCharArray()
        val encOut = ByteArrayOutputStream()
        SyncCrypto.encryptStream(
            ByteArrayInputStream(plain), plain.size.toLong(), encOut, pass, iterations = 100_000, chunkSize = 4096
        )
        val tampered = encOut.toByteArray()
        tampered[80] = (tampered[80].toInt() xor 0xFF).toByte()
        SyncCrypto.decryptStream(ByteArrayInputStream(tampered), ByteArrayOutputStream(), pass)
    }

    @Test(expected = Exception::class)
    fun mca1RejectsChunkReorder() {
        val plain = ByteArray(8_192) { i -> (i % 251).toByte() }
        val pass = "adapter-sync-passphrase-123".toCharArray()
        val encOut = ByteArrayOutputStream()
        SyncCrypto.encryptStream(
            ByteArrayInputStream(plain), plain.size.toLong(), encOut, pass, iterations = 100_000, chunkSize = 4096
        )
        val enc = encOut.toByteArray()
        val headerSize = 57
        val frameSize = 12 + 4 + 4096 + 16
        val swapped = enc.copyOf()
        System.arraycopy(enc, headerSize + frameSize, swapped, headerSize, frameSize)
        System.arraycopy(enc, headerSize, swapped, headerSize + frameSize, frameSize)
        SyncCrypto.decryptStream(ByteArrayInputStream(swapped), ByteArrayOutputStream(), pass)
    }

    @Test(expected = Exception::class)
    fun mca1RejectsTrailingBytes() {
        val plain = ByteArray(5_000) { i -> (i and 0xFF).toByte() }
        val pass = "adapter-sync-passphrase-123".toCharArray()
        val encOut = ByteArrayOutputStream()
        SyncCrypto.encryptStream(
            ByteArrayInputStream(plain), plain.size.toLong(), encOut, pass, iterations = 100_000, chunkSize = 4096
        )
        val extended = encOut.toByteArray() + byteArrayOf(0x00)
        SyncCrypto.decryptStream(ByteArrayInputStream(extended), ByteArrayOutputStream(), pass)
    }

    @Test
    fun personaTagAndManifestEcdsaVerifyAndRejectTampering() {
        val tag = SyncCrypto.personaTag("default")
        assertTrue(Regex("^[a-f0-9]{16}$").matches(tag))
        assertEquals(tag, SyncCrypto.personaTag("default"))
        assertNotEquals(tag, SyncCrypto.personaTag("work-me"))

        val kp = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(kp.public.encoded)
        assertTrue(SyncCrypto.isValidManifestPublicKeyB64(pubB64))

        val ver = "v20261228_120000"
        val encFile = "adapter_${tag}_${ver}.gguf.enc"
        val canonical = SyncCrypto.canonicalManifestString(
            tag, ver, 1700000000000L, "a".repeat(64), "b".repeat(64), 1024L, "Qwen3-4B", "c".repeat(64), encFile
        )
        val sig = Signature.getInstance("SHA256withECDSA").run {
            initSign(kp.private)
            update(canonical.toByteArray(StandardCharsets.UTF_8))
            Base64.getEncoder().encodeToString(sign())
        }

        assertTrue(SyncCrypto.verifyManifestSignature(pubB64, canonical, sig))
        assertFalse(SyncCrypto.verifyManifestSignature(pubB64, canonical.replace("Qwen3-4B", "Qwen3-8B"), sig))
        assertFalse(SyncCrypto.verifyManifestSignature(pubB64, canonical, Base64.getEncoder().encodeToString(ByteArray(70))))
        assertFalse(SyncCrypto.isValidEncFileName("adapter_${tag}_evil.gguf.enc", tag, ver))
    }

    @Test(expected = IllegalArgumentException::class)
    fun canonicalManifestRejectsDelimiterInjection() {
        val tag = SyncCrypto.personaTag("default")
        SyncCrypto.canonicalManifestString(
            tag,
            "v1|evil",
            1700000000000L,
            "a".repeat(64),
            "b".repeat(64),
            1024L,
            "Qwen3-4B",
            "c".repeat(64),
            "adapter_${tag}_v1.gguf.enc"
        )
    }

    @Test(expected = Exception::class)
    fun mca1RejectsShortNonFinalChunk() {
        val plain = ByteArray(5_000) { i -> (i and 0xFF).toByte() }
        val pass = "adapter-sync-passphrase-123".toCharArray()
        val encOut = ByteArrayOutputStream()
        SyncCrypto.encryptStream(
            ByteArrayInputStream(plain), plain.size.toLong(), encOut, pass, iterations = 100_000, chunkSize = 4096
        )
        val enc = encOut.toByteArray()
        // Mutate chunk 0 ctLen field (at offset 57 + 12 = 69) to be shorter than 4096 + 16.
        val tampered = enc.copyOf()
        ByteBuffer.wrap(tampered, 69, 4).putInt(100)
        SyncCrypto.decryptStream(ByteArrayInputStream(tampered), ByteArrayOutputStream(), pass)
    }
}
