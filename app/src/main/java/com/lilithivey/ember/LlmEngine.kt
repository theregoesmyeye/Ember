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

    // Persistent conversation for KV-cache reuse. One session at a
    // time (the open chat); switching chats or changing persona/
    // tools/sampler invalidates it and the next turn re-prefills
    // from folded history. Reuse is an optimization, never a
    // correctness requirement: any doubt, rebuild.
    private var sessionConversation: Conversation? = null
    private var sessionKey: String? = null
    private var sessionSystemHash: Int = 0
    private var sessionChars: Int = 0

    private fun systemHash(systemPrompt: String): Int =
        systemPrompt.hashCode() * 31 + temperature.hashCode() * 7 + topK

    /** True when the live conversation already holds this chat's
     *  history under this exact system prompt, so the caller can
     *  send only the new message instead of re-folding history. */
    fun sessionMatches(key: String?, systemPrompt: String): Boolean =
        key != null && sessionConversation != null && sessionKey == key &&
            sessionSystemHash == systemHash(systemPrompt) && sessionChars < 12_000

    fun invalidateSession() {
        try { sessionConversation?.close() } catch (_: Throwable) {}
        sessionConversation = null
        sessionKey = null
        sessionChars = 0
    }

    private fun closeLocked() {
        invalidateSession()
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
     * One turn, streamed. Whole generation holds the engine mutex (B3).
     * KV reuse (v2.0): when [sessionKey] + system prompt match the live
     * conversation, [userPrompt] is only the new message and the KV
     * cache carries history — no re-prefill. Otherwise a fresh
     * conversation is built and [userPrompt] must carry folded history.
     * Caller checks [sessionMatches] to decide which prompt to build.
     * Any error or cancellation invalidates the session; next turn
     * rebuilds from history. Fallback is the old behavior, always.
     */
    fun generate(
        modelFile: File, systemPrompt: String, userPrompt: String,
        sessionKey: String? = null
    ): Flow<String> = flow {
        mutex.withLock {
            ensureLoadedLocked(modelFile)
            try {
                streamOnce(systemPrompt, userPrompt, sessionKey) { emit(it) }
            } catch (ce: CancellationException) {
                // A cancelled generation may leave the conversation
                // mid-token. Don't trust it; rebuild next turn.
                invalidateSession()
                throw ce // B4: cancellation is not a GPU failure. Ever.
            } catch (t: Throwable) {
                invalidateSession()
                // Retry on CPU only if GPU died before emitting anything.
                // Partial text + full retry = duplicated reply (v1.6).
                if (_backend.value == EngineBackend.GPU && !emittedAny) {
                    prefs.edit().putString("gpu_disabled_fingerprint", Build.FINGERPRINT).apply()
                    withContext(Dispatchers.IO) { closeLocked() }
                    ensureLoadedLocked(modelFile)
                    // Session is gone; caller prompt may be delta-only.
                    // Retry with what we have — worst case the model
                    // answers without history once, honestly.
                    streamOnce(systemPrompt, userPrompt, sessionKey) { emit(it) }
                } else throw t
            }
        }
    }.flowOn(Dispatchers.IO)

    private var emittedAny = false

    private suspend fun streamOnce(
        systemPrompt: String,
        userPrompt: String,
        sessionKey: String?,
        emit: suspend (String) -> Unit
    ) {
        val eng = engine ?: error("Engine vanished. Rude.")
        emittedAny = false
        val reuse = sessionMatches(sessionKey, systemPrompt)
        if (!reuse) {
            invalidateSession()
            sessionConversation = eng.createConversation(
                ConversationConfig(
                    systemInstruction = Contents.of(Content.Text(systemPrompt)),
                    samplerConfig = SamplerConfig(topK = topK, topP = 0.95, temperature = temperature.toDouble())
                )
            )
            this.sessionKey = sessionKey
            sessionSystemHash = systemHash(systemPrompt)
            sessionChars = systemPrompt.length
        }
        val conversation = sessionConversation ?: error("Conversation vanished. Rude.")
        try {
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
            sessionChars += userPrompt.length + emitted.length
            // Approx context guard: 4096 tokens is not a suggestion.
            // Past ~12k chars of session, next turn rebuilds folded.
            if (sessionChars > 12_000) invalidateSession()
        } catch (cap: OutputCapException) {
            emit("\n[truncated — Ember would not stop talking]")
            invalidateSession()
        }
        // Conversation stays open for KV reuse; closeLocked and
        // invalidateSession own its funeral arrangements.
    }

    private class OutputCapException : Exception()
}
