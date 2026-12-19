package com.lilithivey.ember

import android.content.Context
import android.os.Build
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

enum class EngineBackend { UNLOADED, GPU, CPU }

/**
 * LiteRT-LM wrapper, patterns lifted from TheRealEve's ModelManager:
 * GPU first, one failure pins CPU for this OS build fingerprint,
 * Retest GPU clears the pin. Mali gets a fair shot and a fast demotion.
 */
class LlmEngine(private val context: Context) {
    companion object {
        const val MAX_NUM_TOKENS = 4096
    }

    private val prefs = context.getSharedPreferences("backend_prefs", Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private var engine: Engine? = null
    private var loadedPath: String? = null

    var temperature: Float
        get() = prefs.getFloat("temperature", 0.7f)
        set(v) = prefs.edit().putFloat("temperature", v).apply()
    var topK: Int
        get() = prefs.getInt("top_k", 40)
        set(v) = prefs.edit().putInt("top_k", v).apply()

    private val _backend = MutableStateFlow(EngineBackend.UNLOADED)
    val backend: StateFlow<EngineBackend> = _backend.asStateFlow()
    private val _status = MutableStateFlow("Model not loaded")
    val status: StateFlow<String> = _status.asStateFlow()

    fun gpuPinnedToCpu(): Boolean =
        prefs.getString("gpu_disabled_fingerprint", null) == Build.FINGERPRINT

    fun retestGpu() {
        prefs.edit().remove("gpu_disabled_fingerprint").apply()
        closeLocked()
        _status.value = "GPU pin cleared. Next message retries GPU."
    }

    @OptIn(ExperimentalApi::class)
    private fun buildEngine(modelFile: File, gpu: Boolean): Engine {
        if (gpu) ExperimentalFlags.enableSpeculativeDecoding = true
        val config = EngineConfig(
            modelPath = modelFile.absolutePath,
            backend = if (gpu) Backend.GPU() else Backend.CPU(),
            maxNumTokens = MAX_NUM_TOKENS,
            cacheDir = context.cacheDir.path
        )
        return Engine(config).also { it.initialize() }
    }

    private fun closeLocked() {
        try { engine?.close() } catch (_: Throwable) {}
        engine = null
        loadedPath = null
        _backend.value = EngineBackend.UNLOADED
    }

    /** Loads (or reloads) the model. Throws with a readable reason. */
    suspend fun ensureLoaded(modelFile: File): Unit = mutex.withLock {
        if (engine != null && loadedPath == modelFile.absolutePath) return
        withContext(Dispatchers.IO) {
            closeLocked()
            _status.value = "Loading ${modelFile.name}…"
            val tryGpu = !gpuPinnedToCpu()
            var lastError: Throwable? = null
            if (tryGpu) {
                try {
                    engine = buildEngine(modelFile, gpu = true)
                    _backend.value = EngineBackend.GPU
                } catch (t: Throwable) {
                    lastError = t
                    // One GPU failure pins CPU for this build. Retest GPU
                    // in Settings is the parole hearing.
                    prefs.edit().putString("gpu_disabled_fingerprint", Build.FINGERPRINT).apply()
                    try { engine?.close() } catch (_: Throwable) {}
                    engine = null
                }
            }
            if (engine == null) {
                try {
                    engine = buildEngine(modelFile, gpu = false)
                    _backend.value = EngineBackend.CPU
                } catch (t: Throwable) {
                    _status.value = "Model failed to load: ${t.message}"
                    throw IllegalStateException(
                        "LiteRT-LM init failed (GPU: ${lastError?.message ?: "skipped/pinned"}; CPU: ${t.message})", t
                    )
                }
            }
            loadedPath = modelFile.absolutePath
            _status.value = "Ready on ${_backend.value} · ${modelFile.name}"
        }
    }

    /**
     * One turn, streamed. A fresh Conversation per turn with the full
     * assembled context as system instruction — E2B's window is small and
     * stateless turns can't accumulate KV-cache weirdness. The cost is
     * prefill each turn; context trimming keeps that sane.
     */
    fun generate(modelFile: File, systemPrompt: String, userPrompt: String): Flow<String> = flow {
        ensureLoaded(modelFile)
        val eng = engine ?: error("Engine vanished. Rude.")
        var conversation: Conversation? = null
        try {
            conversation = eng.createConversation(
                ConversationConfig(
                    systemInstruction = Contents.of(Content.Text(systemPrompt)),
                    samplerConfig = SamplerConfig(topK = topK, topP = 0.95, temperature = temperature.toDouble())
                )
            )
            var emitted = ""
            conversation.sendMessageAsync(userPrompt).collect { message ->
                val text = message.contents.contents
                    .filterIsInstance<Content.Text>()
                    .joinToString("") { it.text }
                if (text.isNotEmpty()) {
                    // Some builds stream deltas, some cumulative. Normalize:
                    // if it extends what we have, emit the suffix only.
                    val delta = if (text.startsWith(emitted)) text.removePrefix(emitted) else text
                    emitted += delta
                    if (delta.isNotEmpty()) emit(delta)
                }
            }
        } catch (t: Throwable) {
            if (_backend.value == EngineBackend.GPU) {
                // Runtime GPU death: pin CPU, reload, retry once. The user
                // sees a pause, not a crash. That's the whole trick.
                prefs.edit().putString("gpu_disabled_fingerprint", Build.FINGERPRINT).apply()
                mutex.withLock { closeLocked() }
                ensureLoaded(modelFile)
                val cpu = engine ?: throw t
                val conv = cpu.createConversation(
                    ConversationConfig(
                        systemInstruction = Contents.of(Content.Text(systemPrompt)),
                        samplerConfig = SamplerConfig(topK = topK, topP = 0.95, temperature = temperature.toDouble())
                    )
                )
                try {
                    val resp = conv.sendMessage(userPrompt)
                    emit(resp.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text })
                } finally {
                    try { conv.close() } catch (_: Throwable) {}
                }
            } else throw t
        } finally {
            try { conversation?.close() } catch (_: Throwable) {}
        }
    }.flowOn(Dispatchers.IO)
}
