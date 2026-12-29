package com.kairos.michael.inference

/**
 * Contract for Phase 3 local inference plug-in (e.g., on-device llama.cpp JNI running
 * Qwen3-4B Q4_K_M + per-persona adapter.gguf with ZERO INTERNET permission).
 *
 * Keeping this as a narrow interface prevents coupling the encrypted vault to native builds
 * and makes switching personas/adapters trivial later.
 */
interface CloneInferenceEngine {
    val isReady: Boolean
    val engineLabel: String

    suspend fun loadModel(baseModelPath: String, adapterPath: String?): Result<Unit>
    suspend fun generateReply(
        personaId: String,
        prompt: String,
        maxTokens: Int = 256,
        temperature: Float = 0.7f
    ): Result<String>
    fun unload()
}

/**
 * Default safe air-gapped implementation before native llama.cpp is bundled.
 */
class UnpluggedInferenceEngine : CloneInferenceEngine {
    override val isReady: Boolean = false
    override val engineLabel: String = "Offline vault mode (connect local engine)"

    override suspend fun loadModel(baseModelPath: String, adapterPath: String?): Result<Unit> =
        Result.failure(UnsupportedOperationException("Attach llama.cpp JNI engine (see docs/LOCAL_INFERENCE.md)."))

    override suspend fun generateReply(
        personaId: String,
        prompt: String,
        maxTokens: Int,
        temperature: Float
    ): Result<String> =
        Result.failure(UnsupportedOperationException("No on-device LLM runtime attached yet."))

    override fun unload() {
        // Nothing allocated.
    }
}
