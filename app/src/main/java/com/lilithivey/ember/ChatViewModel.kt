package com.lilithivey.ember

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ToolCard(val name: String, val output: String, val ok: Boolean, val blockedOffline: Boolean)

class ChatViewModel(app: Application) : AndroidViewModel(app) {
    val connectivity = Connectivity(app)
    val persona = PersonaStore(app)
    val workspace = WorkspaceStore(app)
    val modelStore = ModelStore(app)
    val engine = LlmEngine(app)
    private val chatStore = ChatStore(app)
    private val tools = Tools(app, workspace, persona, connectivity)

    private val _chats = MutableStateFlow(chatStore.list())
    val chats: StateFlow<List<Chat>> = _chats.asStateFlow()

    private val _current = MutableStateFlow<Chat?>(_chats.value.firstOrNull())
    val current: StateFlow<Chat?> = _current.asStateFlow()

    private val _streaming = MutableStateFlow("")
    val streaming: StateFlow<String> = _streaming.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _toolCards = MutableStateFlow<List<ToolCard>>(emptyList())
    val toolCards: StateFlow<List<ToolCard>> = _toolCards.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    fun newChat() {
        val chat = chatStore.create()
        _chats.value = chatStore.list()
        _current.value = chat
        _toolCards.value = emptyList()
    }

    fun openChat(chat: Chat) {
        _current.value = chat
        _toolCards.value = emptyList()
    }

    fun deleteChat(chat: Chat) {
        chatStore.delete(chat.id)
        _chats.value = chatStore.list()
        if (_current.value?.id == chat.id) _current.value = _chats.value.firstOrNull()
    }

    fun downloadModel() {
        if (!connectivity.currentlyOnline()) {
            _notice.value = "Offline — model download is an online function and it's blocked until you're back online. Import a .litertlm from storage instead."
            return
        }
        viewModelScope.launch {
            _notice.value = "Downloading Gemma 4 E2B (2.58 GB)…"
            modelStore.downloadStock().fold(
                onSuccess = { _notice.value = "Model downloaded. Say something." },
                onFailure = { _notice.value = "Download failed: ${it.message}" }
            )
        }
    }

    fun importModel(uri: Uri) {
        viewModelScope.launch {
            _notice.value = "Importing model…"
            modelStore.importModel(uri).fold(
                onSuccess = {
                    // Validate by actually loading it. If it's garbage, fall
                    // back to stock and say so — no silent brain death.
                    runCatching { engine.ensureLoaded(it) }.fold(
                        onSuccess = {
                            modelStore.useImported = true
                            _notice.value = "Imported model loaded and active."
                        },
                        onFailure = { e ->
                            modelStore.useImported = false
                            _notice.value = "Import failed to load (${e.message}). Fell back to stock model."
                        }
                    )
                },
                onFailure = { _notice.value = "Import failed: ${it.message}" }
            )
        }
    }

    fun useStockModel() {
        modelStore.useImported = false
        _notice.value = "Stock E2B active."
    }

    /** Direct tool run from the Tools screen (buttons, not model). */
    fun runTool(name: String, args: org.json.JSONObject) {
        viewModelScope.launch {
            val result = tools.execute(ToolCall(name, args))
            _toolCards.value = _toolCards.value + ToolCard(result.name, result.output, result.ok, result.blockedOffline)
        }
    }

    fun send(text: String) {
        val chat = _current.value ?: run { newChat(); _current.value!! }
        val model = modelStore.activeFile()
        if (model == null) {
            _notice.value = "No model yet. Download E2B (online) or import a .litertlm in Settings."
            return
        }
        if (_busy.value) return
        chat.messages.add(Message("user", text))
        if (chat.title == "New chat") chat.title = text.take(40)
        chatStore.save(chat)
        _chats.value = chatStore.list()
        _current.value = chat
        _busy.value = true
        _streaming.value = ""

        viewModelScope.launch {
            try {
                val online = connectivity.currentlyOnline()
                val system = ContextAssembler.systemPrompt(persona, online)
                var prompt = ContextAssembler.userPrompt(chat, text)
                var finalText = ""
                // Tool loop: max 3 rounds, because a 2B model in a loop is
                // a battery fire with extra steps.
                for (round in 0..2) {
                    val sb = StringBuilder()
                    engine.generate(model, system, prompt).collect { delta ->
                        sb.append(delta)
                        _streaming.value = sb.toString()
                    }
                    val reply = sb.toString().trim()
                    val call = ToolProtocol.parse(reply)
                    if (call == null) { finalText = reply; break }
                    _streaming.value = ""
                    val result = tools.execute(call)
                    _toolCards.value = _toolCards.value +
                        ToolCard(result.name, result.output, result.ok, result.blockedOffline)
                    prompt = "Tool ${result.name} result:\n${result.output}\n\n" +
                        "Now answer Amy's message using this. Original message: $text"
                    finalText = ""
                }
                if (finalText.isBlank()) finalText = "(tool loop ended without a final answer — ask again, simpler)"
                chat.messages.add(Message("assistant", finalText))
                chatStore.save(chat)
                _chats.value = chatStore.list()
                _current.value = chat
            } catch (t: Throwable) {
                _notice.value = "Generation failed: ${t.message}"
            } finally {
                _streaming.value = ""
                _busy.value = false
            }
        }
    }
}
