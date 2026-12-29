package com.kairos.michael.data

import com.kairos.michael.model.DpoPairRecord
import com.kairos.michael.model.PersonaProfile
import com.kairos.michael.model.PersonalityAxis
import com.kairos.michael.model.PromptFormat
import com.kairos.michael.model.ResponseRecord
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Strict input bounds, nesting checks, and sanitization helpers to prevent path traversal,
 * oversized allocations, StackOverflowError DoS, and malformed imports. Pure JVM (unit-testable).
 */
object InputValidator {
    private val PERSONA_ID_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")
    private val ID_REGEX = Regex("^[a-zA-Z0-9_-]{1,64}$")
    private val TAG_REGEX = Regex("^[a-z0-9_-]{1,32}$")
    private val VALID_AXES = PersonalityAxis.entries.mapTo(mutableSetOf()) { it.id }
    private val VALID_FORMATS = PromptFormat.entries.mapTo(mutableSetOf()) { it.id }

    const val MAX_QUESTION_LEN = 600
    const val MAX_ANSWER_LEN = 4_000
    const val MAX_DISPLAY_NAME_LEN = 40
    const val MAX_DPO_TEXT_LEN = 4_000
    const val MAX_SELECTED_OPTIONS = 16
    const val MAX_RECORDS_PER_IMPORT = 10_000
    const val MAX_JSONL_BYTES = 16 * 1024 * 1024 // 16 MB decrypted cap
    const val MAX_ENVELOPE_BYTES = 20 * 1024 * 1024 // 20 MB encrypted cap
    const val MAX_JSON_DEPTH = 16
    const val MIN_PASSPHRASE_CODEPOINTS = 10
    const val MAX_PASSPHRASE_CODEPOINTS = 256
    const val MAX_PERSONAS = 20

    fun isValidPersonaId(personaId: String): Boolean =
        PERSONA_ID_REGEX.matches(personaId)

    fun requireValidPersonaId(personaId: String): String {
        require(isValidPersonaId(personaId)) {
            "Persona ID must be 1-32 lowercase letters, digits, '-' or '_'."
        }
        return personaId
    }

    fun normalizePersonaId(raw: String): String {
        val cleaned = raw.trim().lowercase()
            .replace(Regex("[^a-z0-9_-]+"), "-")
            .trim('-', '_')
            .take(32)
        return cleaned.ifEmpty { PersonaProfile.DEFAULT_ID }
    }

    fun sanitizeDisplayName(raw: String): String =
        raw.trim().replace(Regex("[\\r\\n\\t]+"), " ").take(MAX_DISPLAY_NAME_LEN)
            .ifBlank { "Me" }

    fun isValidRecordId(id: String): Boolean = ID_REGEX.matches(id)

    /**
     * Counts Unicode code points (NOT UTF-16 code units) so emojis behave identically
     * across Android (Kotlin), Python (len(str)), and Web ([...str].length).
     */
    fun validatePassphrase(passphrase: CharArray) {
        val codePoints = Character.codePointCount(passphrase, 0, passphrase.size)
        require(codePoints >= MIN_PASSPHRASE_CODEPOINTS) {
            "Passphrase must be at least $MIN_PASSPHRASE_CODEPOINTS characters."
        }
        require(codePoints <= MAX_PASSPHRASE_CODEPOINTS) {
            "Passphrase is too long (max $MAX_PASSPHRASE_CODEPOINTS characters)."
        }
    }

    /**
     * Strict UTF-8 decoding (throws CharacterCodingException on malformed bytes,
     * matching Python and Web TextDecoder fatal mode).
     */
    fun decodeUtf8Strict(bytes: ByteArray): String =
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()

    /**
     * Pre-scans JSON text to reject non-RFC-8259 comments/single-quotes (which org.json accepts)
     * and deeply nested payloads before JSONObject can throw StackOverflowError.
     */
    fun requireSafeJsonDepth(jsonText: String, maxDepth: Int = MAX_JSON_DEPTH) {
        var depth = 0
        var inString = false
        var escaped = false
        for (ch in jsonText) {
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '\'', '/', '#' -> throw IllegalArgumentException("Non-standard JSON token rejected.")
                    '{', '[' -> {
                        depth++
                        require(depth <= maxDepth) { "JSON nesting exceeds safe limit." }
                    }
                    '}', ']' -> {
                        depth--
                        require(depth >= 0) { "Malformed JSON structure." }
                    }
                }
            }
        }
        require(!inString && depth == 0) { "Malformed JSON structure." }
    }

    fun validateResponseRecord(record: ResponseRecord, expectedPersonaId: String) {
        require(record.personaId == expectedPersonaId) { "Persona mismatch in response record." }
        require(isValidRecordId(record.id)) { "Invalid record ID." }
        require(ID_REGEX.matches(record.promptId)) { "Invalid prompt ID." }
        require(record.axis in VALID_AXES) { "Invalid personality axis." }
        require(TAG_REGEX.matches(record.contextTag)) { "Invalid context tag." }
        require(record.format in VALID_FORMATS) { "Invalid prompt format." }
        require(record.question.isNotBlank() && record.question.length <= MAX_QUESTION_LEN) {
            "Question length invalid."
        }
        require(record.answerText.length <= MAX_ANSWER_LEN) { "Answer exceeds max length." }
        require((record.followUpQuestion?.length ?: 0) <= MAX_QUESTION_LEN) {
            "Follow-up question exceeds max length."
        }
        require((record.followUpAnswer?.length ?: 0) <= MAX_ANSWER_LEN) {
            "Follow-up answer exceeds max length."
        }
        require(record.selectedOptions.size <= MAX_SELECTED_OPTIONS) { "Too many selected options." }
        require(record.selectedOptions.all { it.length <= 200 }) { "Option text too long." }
        require(record.answerText.isNotBlank() || record.selectedOptions.isNotEmpty()) {
            "Response record must contain text or selected options."
        }
    }

    fun validateDpoRecord(record: DpoPairRecord, expectedPersonaId: String) {
        require(record.personaId == expectedPersonaId) { "Persona mismatch in DPO record." }
        require(isValidRecordId(record.id)) { "Invalid DPO record ID." }
        require(record.prompt.isNotBlank() && record.prompt.length <= MAX_QUESTION_LEN) {
            "Invalid DPO prompt length."
        }
        require(record.candidateA.length <= MAX_DPO_TEXT_LEN) { "Candidate A too long." }
        require(record.candidateB.length <= MAX_DPO_TEXT_LEN) { "Candidate B too long." }
        require(record.chosen.isNotBlank() && record.chosen.length <= MAX_DPO_TEXT_LEN) {
            "Chosen reply length invalid."
        }
        require(record.rejected.isNotBlank() && record.rejected.length <= MAX_DPO_TEXT_LEN) {
            "Rejected reply length invalid."
        }
        require(record.chosen != record.rejected) { "Chosen and rejected replies must differ." }
        require(TAG_REGEX.matches(record.source)) { "Invalid DPO source tag." }
    }

    /**
     * Produces a filesystem-safe, non-reversible vault filename so directory listings
     * never expose human-readable persona names.
     */
    fun personaVaultFileName(personaId: String): String {
        requireValidPersonaId(personaId)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("michael-filename-v1:$personaId".toByteArray(StandardCharsets.UTF_8))
        val hex = buildString(32) {
            for (i in 0 until 16) {
                val b = digest[i].toInt() and 0xFF
                append(HEX_CHARS[b ushr 4])
                append(HEX_CHARS[b and 0x0F])
            }
        }
        return "p_$hex.bin"
    }

    private const val HEX_CHARS = "0123456789abcdef"
}
