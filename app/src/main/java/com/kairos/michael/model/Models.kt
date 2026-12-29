package com.kairos.michael.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Core personality axes designed to avoid GK, trivia, and current events.
 */
enum class PersonalityAxis(val id: String, val label: String, val shortHint: String) {
    VOICE("voice", "Voice & Phrasing", "Exact words & tone you naturally use"),
    DILEMMA("dilemma", "Micro-Dilemmas", "What you actually do under friction"),
    PRIORITIES("priorities", "Priorities", "Trade-offs when you can't keep everything"),
    SOCIAL("social", "Social Energy", "Boundaries, conflict & group reflexes"),
    HEURISTICS("heuristics", "Decision Habits", "How you choose under uncertainty"),
    TASTE("taste", "Humor & Taste", "Timeless quirks, aesthetics & pet peeves"),
    REFLECTION("reflection", "Self-Model", "Patterns in how you tick & recover");

    companion object {
        fun fromId(id: String): PersonalityAxis =
            entries.firstOrNull { it.id == id } ?: REFLECTION
    }
}

enum class PromptFormat(val id: String) {
    FREE_TEXT("text"),
    CHOICE("choice"),
    RANKING("ranking");

    companion object {
        fun fromId(id: String): PromptFormat =
            entries.firstOrNull { it.id == id } ?: FREE_TEXT
    }
}

private fun JSONObject.optNonNullString(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

data class PromptItem(
    val id: String,
    val axis: PersonalityAxis,
    val contextTag: String,
    val format: PromptFormat,
    val question: String,
    val options: List<String> = emptyList(),
    val followUpIfShort: String? = null
)

data class PersonaProfile(
    val personaId: String,
    val displayName: String,
    val baseModel: String = DEFAULT_BASE_MODEL,
    val adapterVersion: String? = null,
    val adapterSha256: String? = null,
    val createdAtMs: Long,
    val lastExportAtMs: Long = 0L,
    val exportedAnswerCount: Int = 0
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("personaId", personaId)
        put("displayName", displayName)
        put("baseModel", baseModel)
        if (adapterVersion != null) put("adapterVersion", adapterVersion)
        if (adapterSha256 != null) put("adapterSha256", adapterSha256)
        put("createdAtMs", createdAtMs)
        put("lastExportAtMs", lastExportAtMs)
        put("exportedAnswerCount", exportedAnswerCount)
    }

    companion object {
        const val DEFAULT_ID = "default"
        const val DEFAULT_BASE_MODEL = "Qwen3-4B"

        fun fromJson(obj: JSONObject): PersonaProfile = PersonaProfile(
            personaId = obj.getString("personaId"),
            displayName = obj.optNonNullString("displayName") ?: "Me",
            baseModel = obj.optNonNullString("baseModel") ?: DEFAULT_BASE_MODEL,
            adapterVersion = obj.optNonNullString("adapterVersion"),
            adapterSha256 = obj.optNonNullString("adapterSha256"),
            createdAtMs = obj.optLong("createdAtMs", 0L),
            lastExportAtMs = obj.optLong("lastExportAtMs", 0L),
            exportedAnswerCount = obj.optInt("exportedAnswerCount", 0)
        )
    }
}

data class ResponseRecord(
    val id: String,
    val personaId: String,
    val promptId: String,
    val axis: String,
    val contextTag: String,
    val format: String,
    val question: String,
    val answerText: String,
    val selectedOptions: List<String> = emptyList(),
    val followUpQuestion: String? = null,
    val followUpAnswer: String? = null,
    val confidence: Int = 3,
    val isHoldout: Boolean = false,
    val createdAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", "answer")
        put("id", id)
        put("personaId", personaId)
        put("promptId", promptId)
        put("axis", axis)
        put("contextTag", contextTag)
        put("format", format)
        put("question", question)
        put("answerText", answerText)
        put("selectedOptions", JSONArray(selectedOptions))
        if (!followUpQuestion.isNullOrBlank()) put("followUpQuestion", followUpQuestion)
        if (!followUpAnswer.isNullOrBlank()) put("followUpAnswer", followUpAnswer)
        put("confidence", confidence.coerceIn(1, 5))
        put("isHoldout", isHoldout)
        put("createdAtMs", createdAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): ResponseRecord {
            val opts = mutableListOf<String>()
            val arr = if (obj.has("selectedOptions") && !obj.isNull("selectedOptions")) {
                obj.getJSONArray("selectedOptions")
            } else null
            if (arr != null) {
                // Read up to 17 so InputValidator cleanly rejects > 16 instead of silently truncating.
                val limit = minOf(arr.length(), 17)
                for (i in 0 until limit) {
                    opts.add(arr.getString(i))
                }
            }
            return ResponseRecord(
                id = obj.getString("id"),
                personaId = obj.getString("personaId"),
                promptId = obj.getString("promptId"),
                axis = obj.optNonNullString("axis") ?: PersonalityAxis.REFLECTION.id,
                contextTag = obj.optNonNullString("contextTag") ?: "general",
                format = obj.optNonNullString("format") ?: PromptFormat.FREE_TEXT.id,
                question = obj.getString("question"),
                answerText = obj.optNonNullString("answerText") ?: "",
                selectedOptions = opts,
                followUpQuestion = obj.optNonNullString("followUpQuestion"),
                followUpAnswer = obj.optNonNullString("followUpAnswer"),
                confidence = obj.optInt("confidence", 3).coerceIn(1, 5),
                isHoldout = obj.optBoolean("isHoldout", false),
                createdAtMs = obj.optLong("createdAtMs", 0L)
            )
        }
    }
}

/**
 * Preference pair for DPO ("Spot the Impostor") fine-tuning.
 */
data class DpoPairRecord(
    val id: String,
    val personaId: String,
    val prompt: String,
    val candidateA: String,
    val candidateB: String,
    val chosen: String,
    val rejected: String,
    val source: String = "manual",
    val createdAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("type", "dpo")
        put("id", id)
        put("personaId", personaId)
        put("prompt", prompt)
        put("candidateA", candidateA)
        put("candidateB", candidateB)
        put("chosen", chosen)
        put("rejected", rejected)
        put("source", source)
        put("createdAtMs", createdAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): DpoPairRecord = DpoPairRecord(
            id = obj.getString("id"),
            personaId = obj.getString("personaId"),
            prompt = obj.getString("prompt"),
            candidateA = obj.optNonNullString("candidateA") ?: "",
            candidateB = obj.optNonNullString("candidateB") ?: "",
            chosen = obj.getString("chosen"),
            rejected = obj.getString("rejected"),
            source = obj.optNonNullString("source") ?: "manual",
            createdAtMs = obj.optLong("createdAtMs", 0L)
        )
    }
}

data class VaultData(
    val personaId: String,
    val responses: List<ResponseRecord> = emptyList(),
    val dpoPairs: List<DpoPairRecord> = emptyList(),
    val skippedPromptIds: Set<String> = emptySet()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("schemaVersion", SCHEMA_VERSION)
        put("personaId", personaId)
        put("responses", JSONArray().apply { responses.forEach { put(it.toJson()) } })
        put("dpoPairs", JSONArray().apply { dpoPairs.forEach { put(it.toJson()) } })
        put("skippedPromptIds", JSONArray(skippedPromptIds.toList()))
    }

    companion object {
        const val SCHEMA_VERSION = 1

        fun fromJson(obj: JSONObject, expectedPersonaId: String): VaultData {
            val responses = mutableListOf<ResponseRecord>()
            val rArr = obj.optJSONArray("responses")
            if (rArr != null) {
                for (i in 0 until rArr.length()) {
                    val rec = ResponseRecord.fromJson(rArr.getJSONObject(i))
                    if (rec.personaId == expectedPersonaId) {
                        responses.add(rec)
                    }
                }
            }
            val dpoPairs = mutableListOf<DpoPairRecord>()
            val dArr = obj.optJSONArray("dpoPairs")
            if (dArr != null) {
                for (i in 0 until dArr.length()) {
                    val pair = DpoPairRecord.fromJson(dArr.getJSONObject(i))
                    if (pair.personaId == expectedPersonaId) {
                        dpoPairs.add(pair)
                    }
                }
            }
            val skipped = mutableSetOf<String>()
            val sArr = obj.optJSONArray("skippedPromptIds")
            if (sArr != null) {
                for (i in 0 until sArr.length()) {
                    skipped.add(sArr.getString(i))
                }
            }
            return VaultData(
                personaId = expectedPersonaId,
                responses = responses,
                dpoPairs = dpoPairs,
                skippedPromptIds = skipped
            )
        }
    }
}

/**
 * Non-sensitive local scheduling prefs stored separately so background receivers never touch
 * the encrypted vault, prompts, or activePersonaId.
 */
data class AppPreferences(
    val notificationsEnabled: Boolean = true,
    val windowStartHour: Int = 10,
    val windowEndHour: Int = 22,
    val nudgesPerDay: Int = 1,
    val requireDeviceAuth: Boolean = true,
    val autoLockSeconds: Int = 15
)

/**
 * Encrypted registry envelope (holds persona list AND activePersonaId inside ciphertext).
 */
data class PersonaRegistry(
    val personas: List<PersonaProfile>,
    val activePersonaId: String
)
