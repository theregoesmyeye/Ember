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
import kotlinx.coroutines.CancellationException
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

    /** Suspend + locked: v1.6 closed the engine from the main thread,
     *  mid-generation if the user tapped at the wrong moment. Rude. */
    suspend fun retestGpu() = mutex.withLock {
        prefs.edit().remove("gpu_disabled_fingerprint").apply()
        withContext(Dispatchers.IO) { closeLocked() }
        _status.value = "GPU pin cleared. Next message retries GPU."
    }

    suspend fun unload() = mutex.withLock {
        withContext(Dispatchers.IO) { closeLocked() }
        _status.value = "Model unloaded."
    }

    @OptIn(ExperimentalApi::class)
    private fun buildEngine(modelFile: File, gpu: Boolean): Engine {
        // Set both ways; v1.6 left it on for CPU forever after one GPU try.
        ExperimentalFlags.enableSpeculativeDecoding = gpu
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
    suspend fun ensureLoaded(modelFile: File): Unit = mutex.withLock { ensureLoadedLocked(modelFile) }

    private suspend fun ensureLoadedLocked(modelFile: File) {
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
                } catch (ce: CancellationException) { throw ce
                } catch (t: Throwable) {
                    lastError = t
                    // Pin only if CPU then succeeds (below). A bad model
                    // file failing on both must not pin CPU forever.
                    try { engine?.close() } catch (_: Throwable) {}
                    engine = null
                }
            }
            if (engine == null) {
                try {
                    engine = buildEngine(modelFile, gpu = false)
                    _backend.value = EngineBackend.CPU
                    if (lastError != null) {
                        // GPU failed, CPU works: pin. Retest GPU in
                        // Settings is the parole hearing.
                        prefs.edit().putString("gpu_disabled_fingerprint", Build.FINGERPRINT).apply()
                    }
                } catch (ce: CancellationException) { throw ce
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
     * One turn, streamed. Whole generation holds the engine mutex (B3):
     * import/retest/unload queue behind it instead of closing the model
     * under a live reply. Fresh Conversation per turn — persistent KV
     * reuse investigated for v1.7, deferred: system prompt changes every
     * turn (time/connectivity/persona) and history is folded into the
     * user prompt, so reuse needs an invalidation redesign, not a flag.
     */
    fun generate(modelFile: File, systemPrompt: String, userPrompt: String): Flow<String> = flow {
        mutex.withLock {
            ensureLoadedLocked(modelFile)
            try {
                streamOnce(systemPrompt, userPrompt) { emit(it) }
            } catch (ce: CancellationException) {
                throw ce // B4: cancellation is not a GPU failure. Ever.
            } catch (t: Throwable) {
                // Retry on CPU only if GPU died before emitting anything.
                // Partial text + full retry = duplicated reply (v1.6).
                if (_backend.value == EngineBackend.GPU && !emittedAny) {
                    prefs.edit().putString("gpu_disabled_fingerprint", Build.FINGERPRINT).apply()
                    withContext(Dispatchers.IO) { closeLocked() }
                    ensureLoadedLocked(modelFile)
                    streamOnce(systemPrompt, userPrompt) { emit(it) }
                } else throw t
            }
        }
    }.flowOn(Dispatchers.IO)

    private var emittedAny = false

    private suspend fun streamOnce(
        systemPrompt: String,
        userPrompt: String,
        emit: suspend (String) -> Unit
    ) {
        val eng = engine ?: error("Engine vanished. Rude.")
        emittedAny = false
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
                    val delta = if (text.startsWith(emitted)) text.removePrefix(emitted) else text
                    emitted += delta
                    // Runaway cap: E2B monologuing until context fills is
                    // not a personality, it's a denial of service.
                    if (emitted.length > 16_000) throw OutputCapException()
                    if (delta.isNotEmpty()) { emittedAny = true; emit(delta) }
                }
            }
        } catch (cap: OutputCapException) {
            emit("\n[truncated — Ember would not stop talking]")
        } finally {
            try { conversation?.close() } catch (_: Throwable) {}
        }
    }

    private class OutputCapException : Exception()
}
