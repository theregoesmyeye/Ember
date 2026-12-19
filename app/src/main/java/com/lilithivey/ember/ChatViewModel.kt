package com.lilithivey.ember

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ToolCard(
    val name: String,
    val output: String,
    val ok: Boolean,
    val blockedOffline: Boolean,
    val chatId: String? = null
)

class ChatViewModel(app: Application) : AndroidViewModel(app) {
    val connectivity = Connectivity(app)
    val profile = ProfileStore(app)
    val persona = PersonaStore(app, profile)
    val workspace = WorkspaceStore(app)
    val modelStore = ModelStore(app)
    val engine = LlmEngine(app)
    private val chatStore = ChatStore(app)
    val pluginStore = PluginStore(app)
    val documentStore = DocumentStore(app)
    val voiceStore = VoiceStore(app)
    private val tools = Tools(app, workspace, persona, connectivity, profile, pluginStore, documentStore)

    // Onboarding gate. Fresh installs see setup; existing installs
    // were migrated in PersonaStore and never see it uninvited.
    private val _showOnboarding = MutableStateFlow(!profile.onboarded)
    val showOnboarding: StateFlow<Boolean> = _showOnboarding.asStateFlow()
    private val _userName = MutableStateFlow(profile.displayName)
    val userName: StateFlow<String> = _userName.asStateFlow()

    fun runSetupAgain() { _showOnboarding.value = true }

    /** Skip = keep whatever persona files exist, mark setup done.
     *  Skipping must never punish anyone with a blank assistant. */
    fun skipOnboarding() {
        profile.onboarded = true
        _showOnboarding.value = false
    }

    fun finishOnboarding(name: String, vibe: String, vibeCustom: String, city: String) {
        viewModelScope.launch {
            val cleanName = name.trim()
            val cleanCity = city.trim()
            // Geocode once, store coords. Offline or unknown city just
            // stores the text; the weather tool geocodes on demand.
            var label = ""; var lat: Double? = null; var lon: Double? = null
            if (cleanCity.isNotBlank() && connectivity.currentlyOnline()) {
                runCatching { tools.geocode(cleanCity) }.getOrNull()?.let {
                    label = it.first; lat = it.second; lon = it.third
                }
            }
            withContext(Dispatchers.IO) {
                val vibeText = VibePresets.textFor(vibe, vibeCustom)
                val soul = "# Soul\nYou are Ember, ${if (cleanName.isBlank()) "a" else "$cleanName's"} " +
                    "personal assistant running on-device via Gemma 4 E2B. $vibeText " +
                    "Be genuinely helpful, not performatively helpful. " +
                    "Short answers unless asked for more.\n"
                val user = buildString {
                    append("# User\n")
                    if (cleanName.isBlank()) append("Name: not set.\n")
                    else append("Name: $cleanName. Call them $cleanName.\n")
                    append("Timezone: ${java.util.TimeZone.getDefault().id}.\n")
                    if (cleanCity.isNotBlank())
                        append("Weather location: ${label.ifBlank { cleanCity }}.\n")
                }
                persona.writeFromOnboarding(soul, user)
            }
            profile.userName = cleanName
            profile.vibe = vibe
            profile.vibeCustom = vibeCustom
            profile.weatherCity = cleanCity
            profile.weatherLabel = label
            profile.weatherLat = lat
            profile.weatherLon = lon
            profile.onboarded = true
            _userName.value = profile.displayName
            _showOnboarding.value = false
            _notice.value = if (cleanName.isBlank()) "Setup done. Ember is yours now."
                else "Setup done, $cleanName. Ember is yours now."
        }
    }

    // Loaded on IO, not in init on the main thread parsing every chat
    // ever written while the first frame waits. (P5)
    private val _chats = MutableStateFlow<List<Chat>>(emptyList())
    val chats: StateFlow<List<Chat>> = _chats.asStateFlow()

    private val _current = MutableStateFlow<Chat?>(null)
    val current: StateFlow<Chat?> = _current.asStateFlow()

    private val _streaming = MutableStateFlow("")
    val streaming: StateFlow<String> = _streaming.asStateFlow()
    private val _streamingChatId = MutableStateFlow<String?>(null)
    val streamingChatId: StateFlow<String?> = _streamingChatId.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _downloading = MutableStateFlow(false)
    val downloading: StateFlow<Boolean> = _downloading.asStateFlow()
    private val _importing = MutableStateFlow(false)
    val importing: StateFlow<Boolean> = _importing.asStateFlow()

    private val _toolCards = MutableStateFlow<List<ToolCard>>(emptyList())
    val toolCards: StateFlow<List<ToolCard>> = _toolCards.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    // Self-updater state. Dialog shows when _update is non-null;
    // nothing downloads or installs without the user tapping Install.
    val updater = Updater(app)
    data class UpdateUi(
        val release: Updater.Release,
        val downloading: Boolean = false,
        val progress: Float? = null,
        val downloaded: java.io.File? = null,
        val error: String? = null
    )
    private val _update = MutableStateFlow<UpdateUi?>(null)
    val update: StateFlow<UpdateUi?> = _update.asStateFlow()
    private val _updateChecking = MutableStateFlow(false)
    val updateChecking: StateFlow<Boolean> = _updateChecking.asStateFlow()
    private val _updateStatus = MutableStateFlow<String?>(null)
    val updateStatus: StateFlow<String?> = _updateStatus.asStateFlow()

    // Chats deleted mid-generation stay deleted. Completion checks here
    // instead of resurrecting the file like a horror movie sequel. (B8)
    private val deletedIds = mutableSetOf<String>()

    // --- v2.0 state -------------------------------------------------
    private var generationJob: Job? = null
    @Volatile private var partialReply: String = ""
    @Volatile private var activeChatId: String? = null

    data class PermissionRequest(
        val permission: String, val title: String, val explanation: String,
        val resendText: String? = null
    )
    private val _permissionRequest = MutableStateFlow<PermissionRequest?>(null)
    val permissionRequest: StateFlow<PermissionRequest?> = _permissionRequest.asStateFlow()

    private val _attachedDoc = MutableStateFlow<EmberDocument?>(null)
    val attachedDoc: StateFlow<EmberDocument?> = _attachedDoc.asStateFlow()

    private val _sharedText = MutableStateFlow<String?>(null)
    val sharedText: StateFlow<String?> = _sharedText.asStateFlow()
    private val _prefill = MutableStateFlow<String?>(null)
    val prefill: StateFlow<String?> = _prefill.asStateFlow()

    private val recorder = VoiceRecorder()
    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording.asStateFlow()
    private val _transcribing = MutableStateFlow(false)
    val transcribing: StateFlow<Boolean> = _transcribing.asStateFlow()

    fun consumePrefill(): String? = _prefill.value.also { _prefill.value = null }
    fun dismissShared() { _sharedText.value = null }

    /** Share target entry: text arrives, user picks what to do. */
    fun handleSharedText(text: String) {
        if (text.isBlank()) return
        _sharedText.value = text.take(20_000)
    }

    fun sharedSummarize() {
        val text = _sharedText.value ?: return
        _sharedText.value = null
        send("Summarize this:\n\n" + text.take(6000))
    }

    fun sharedSaveNote() {
        val text = _sharedText.value ?: return
        _sharedText.value = null
        viewModelScope.launch(Dispatchers.IO) {
            val name = workspace.addNote("Shared ${java.text.SimpleDateFormat("MMM d h:mm a", java.util.Locale.US).format(java.util.Date())}", text)
            _notice.value = "Saved as note $name."
        }
    }

    fun sharedAsk() {
        val text = _sharedText.value ?: return
        _sharedText.value = null
        _prefill.value = text.take(6000)
    }

    fun attachDocument(uri: Uri) {
        viewModelScope.launch {
            _notice.value = "Reading document…"
            runCatching { withContext(Dispatchers.IO) { documentStore.attach(uri) } }.fold(
                onSuccess = { doc ->
                    _attachedDoc.value = doc
                    tools.attachedDocument = doc
                    _notice.value = "Attached ${doc.name} (${doc.chunks.size} chunks). Ask away; answers cite chunks."
                },
                onFailure = { _notice.value = "Attach failed: ${it.message}" }
            )
        }
    }

    fun clearDocument() {
        _attachedDoc.value?.let { documentStore.delete(it.id) }
        _attachedDoc.value = null
        tools.attachedDocument = null
        _notice.value = "Document detached."
    }

    /** Permission dialog flow: explanation first, system prompt second,
     *  denial is a shrug, grant re-sends the original message. */
    fun requestPermission(permission: String, resendText: String? = null) {
        val (title, why) = when (permission) {
            android.Manifest.permission.READ_CALENDAR ->
                "Calendar access" to "Ember can read your upcoming events to answer schedule questions. Read-only, on-device, asked only now that you used it."
            android.Manifest.permission.READ_CONTACTS ->
                "Contacts access" to "Ember can look up names, numbers, and emails you ask about. Read-only, on-device, asked only now that you used it."
            android.Manifest.permission.RECORD_AUDIO ->
                "Microphone access" to "Voice input records only while you hold the mic button, and Whisper transcribes on-device. Asked only now that you tapped it."
            else -> "Permission" to "Ember needs this for the feature you just used."
        }
        _permissionRequest.value = PermissionRequest(permission, title, why, resendText)
    }

    fun permissionAnswered(granted: Boolean) {
        val req = _permissionRequest.value
        _permissionRequest.value = null
        if (granted) {
            _notice.value = "Granted. Ember can use that now."
            req?.resendText?.let { send(it) }
        } else {
            _notice.value = "No access granted — that feature stays off. Everything else works."
        }
    }

    fun dismissPermissionRequest() { _permissionRequest.value = null }

    /** Stop button: cancel generation, keep partial text, mark it. */
    fun stopGeneration() {
        if (!_busy.value) return
        generationJob?.cancel()
        _notice.value = "Stopped."
    }

    // Voice ----------------------------------------------------------
    fun toggleRecording() {
        if (_recording.value) {
            _recording.value = false
            _transcribing.value = true
            viewModelScope.launch {
                val samples = withContext(Dispatchers.IO) { recorder.stop() }
                val model = voiceStore.selected
                if (voiceStore.isDownloaded(model)) {
                    runCatching {
                        withContext(Dispatchers.Default) {
                            WhisperTranscriber.transcribe(voiceStore, model, samples)
                        }
                    }.fold(
                        onSuccess = { text ->
                            if (text.isBlank()) _notice.value = "Whisper heard nothing. Try again, closer."
                            else _prefill.value = text
                        },
                        onFailure = { _notice.value = "Transcription failed: ${it.message}" }
                    )
                } else {
                    _notice.value = "No Whisper model downloaded — pick one in Settings, or use the system recognizer button."
                }
                _transcribing.value = false
            }
        } else {
            if (!DeviceTools.hasPermission(getApplication(), android.Manifest.permission.RECORD_AUDIO)) {
                requestPermission(android.Manifest.permission.RECORD_AUDIO)
                return
            }
            if (recorder.start()) _recording.value = true
            else _notice.value = "Microphone wouldn't start. Another app may be hogging it."
        }
    }

    fun downloadWhisper(model: WhisperModel) {
        if (!connectivity.currentlyOnline()) {
            _notice.value = "Offline — Whisper download is an online function and it's blocked."
            return
        }
        viewModelScope.launch {
            _notice.value = "Downloading Whisper ${model.label} (~${model.sizeMb} MB)…"
            voiceStore.download(model).fold(
                onSuccess = { _notice.value = "Whisper ${model.label} ready. Hold the mic and talk." },
                onFailure = { _notice.value = "Whisper download failed: ${it.message}" }
            )
        }
    }

    fun deleteWhisper(model: WhisperModel) {
        WhisperTranscriber.release()
        voiceStore.delete(model)
        _notice.value = "Whisper ${model.label} deleted."
    }

    fun selectWhisper(model: WhisperModel) {
        voiceStore.selected = model
        _notice.value = "Voice model: ${model.label}" +
            if (voiceStore.isDownloaded(model)) "." else " (not downloaded yet)."
    }

    // Plugins --------------------------------------------------------
    fun showNotice(text: String) { _notice.value = text }

    fun testPlugin(plugin: PluginTool) {
        if (!connectivity.currentlyOnline()) {
            _notice.value = "Offline — plugin test is blocked."
            return
        }
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) { PluginRunner.run(plugin, "test") }
            }.fold(
                onSuccess = { _notice.value = "Plugin ${plugin.name} works: ${it.take(200)}" },
                onFailure = { _notice.value = "Plugin ${plugin.name} failed: ${it.message}" }
            )
        }
    }

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val list = chatStore.list()
            _chats.value = list
            if (_current.value == null) _current.value = list.firstOrNull()
            modelStore.refreshStatus()
        }
        // Launch update check: online only, silent on failure. Offline
        // is a normal state here, not an error worth a dialog.
        checkForUpdates(manual = false)
    }

    fun checkForUpdates(manual: Boolean) {
        // F-Droid build: no self-updater, the store does that job.
        if (!BuildConfig.SELF_UPDATE) {
            if (manual) _updateStatus.value = "Updates come from F-Droid in this build."
            return
        }
        if (_updateChecking.value) return
        if (!connectivity.currentlyOnline()) {
            if (manual) _updateStatus.value = "Offline — update check is an online function and it's blocked."
            return
        }
        _updateChecking.value = true
        viewModelScope.launch {
            runCatching { updater.check() }.fold(
                onSuccess = { release ->
                    when {
                        release == null ->
                            _updateStatus.value = "Up to date (v${BuildConfig.VERSION_NAME})."
                        !manual && release.tag == updater.dismissedTag ->
                            _updateStatus.value = "A newer Ember build is available" +
                                (release.run?.let { " (release #$it)" } ?: "") + " (dismissed)."
                        else -> {
                            _update.value = UpdateUi(release)
                            _updateStatus.value = "A newer Ember build is available" +
                                (release.run?.let { " (release #$it)" } ?: "") + "."
                        }
                    }
                },
                onFailure = {
                    if (it is CancellationException) throw it
                    // Launch check fails silently; manual check reports.
                    if (manual) _updateStatus.value = "Update check failed: ${it.message}"
                }
            )
            _updateChecking.value = false
        }
    }

    fun dismissUpdate() {
        _update.value?.let { updater.dismissedTag = it.release.tag }
        _update.value = null
    }

    fun installUpdate() {
        if (!BuildConfig.SELF_UPDATE) return
        val ui = _update.value ?: return
        if (ui.downloading) return
        if (!connectivity.currentlyOnline() && ui.downloaded == null) {
            _update.value = ui.copy(error = "Offline — download blocked until you're back online.")
            return
        }
        viewModelScope.launch {
            val file = ui.downloaded ?: run {
                _update.value = ui.copy(downloading = true, progress = 0f, error = null)
                updater.download(ui.release) { p ->
                    _update.value = _update.value?.copy(progress = p)
                }.fold(
                    onSuccess = { it },
                    onFailure = {
                        if (it is CancellationException) throw it
                        _update.value = _update.value?.copy(
                            downloading = false, progress = null,
                            error = "Download failed: ${it.message}")
                        return@launch
                    }
                )
            }
            _update.value = _update.value?.copy(
                downloading = false, progress = null, downloaded = file, error = null)
            if (updater.canInstall()) {
                runCatching { updater.install(file) }.onFailure {
                    _update.value = _update.value?.copy(error = "Installer failed: ${it.message}")
                }
            } else {
                // Downloaded and verified; now Android wants its toggle.
                    // Send the user there, keep the file, Install tap resumes.
                _update.value = _update.value?.copy(
                    error = "Allow installs from Ember, then tap Install again.")
                runCatching { updater.openInstallPermissionSettings() }
            }
        }
    }

    override fun onCleared() {
        connectivity.close()
        super.onCleared()
    }

    fun dismissNotice() { _notice.value = null }

    // Defense in depth: E2B parrots history notation. Any bracketed
    // interface/tool placeholder line in a reply dies here, before
    // display or save, no matter what the prompt said.
    private val placeholderLine = Regex(
        "(?im)^[ \t]*\\[(?:interface|tool call)[^\\]]*\\][ \t]*$"
    )
    private fun sanitizeReply(text: String): String {
        var out = placeholderLine.replace(text, "")
        // The prompt ends "Ember:" and E2B sometimes echoes the label
        // as its first word. Strip leading name labels (Ember or the
        // user's) before display/save. Same parrot, new perch.
        val who = Regex.escape(profile.displayName)
        out = out.replace(
            Regex("(?im)^[ \t]*(?:Ember|$who)[ \t]*:[ \t]*"), ""
        )
        return out.replace(Regex("\n{3,}"), "\n\n").trim()
    }


    private fun refreshChats() {
        viewModelScope.launch(Dispatchers.IO) { _chats.value = chatStore.list() }
    }

    fun newChat() {
        viewModelScope.launch(Dispatchers.IO) {
            val chat = chatStore.create()
            _chats.value = chatStore.list()
            _current.value = chat
        }
    }

    fun openChat(chat: Chat) { _current.value = chat }

    fun deleteChat(chat: Chat) {
        viewModelScope.launch(Dispatchers.IO) {
            synchronized(deletedIds) {
                deletedIds.add(chat.id)
                chatStore.delete(chat.id)
            }
            _chats.value = chatStore.list()
            if (_current.value?.id == chat.id) _current.value = _chats.value.firstOrNull()
        }
    }

    /** One big operation at a time. Double-taps are not a concurrency model. */
    private fun opGuard(what: String): Boolean {
        when {
            _busy.value -> _notice.value = "Ember is mid-reply — $what waits."
            _downloading.value -> _notice.value = "Download already running — $what waits."
            _importing.value -> _notice.value = "Import already running — $what waits."
            else -> return true
        }
        return false
    }

    fun downloadModel() {
        if (!opGuard("download")) return
        if (!connectivity.currentlyOnline()) {
            _notice.value = "Offline — model download is an online function and it's blocked until you're back online. Import a .litertlm from storage instead."
            return
        }
        _downloading.value = true
        viewModelScope.launch {
            _notice.value = "Downloading Gemma 4 E2B (2.58 GB)…"
            modelStore.downloadStock().fold(
                onSuccess = {
                    // File replaced under a possibly-loaded engine; unload
                    // so next send loads the new file, not the ghost. (N8)
                    engine.unload()
                    _notice.value = "Model downloaded. Say something."
                },
                onFailure = { _notice.value = "Download failed: ${it.message}" }
            )
            _downloading.value = false
        }
    }

    fun importModel(uri: Uri) {
        if (!opGuard("import")) return
        _importing.value = true
        viewModelScope.launch {
            _notice.value = "Importing model…"
            modelStore.importModel(uri).fold(
                onSuccess = { pending ->
                    // Validate the PENDING file by loading it. Only promote
                    // on success; on failure discard it and reload whatever
                    // was active before. No false "fell back to stock". (B6)
                    val previous = modelStore.activeFile()
                    runCatching { engine.ensureLoaded(pending) }.fold(
                        onSuccess = {
                            runCatching { modelStore.promotePendingImport() }.fold(
                                onSuccess = { promoted ->
                                    modelStore.useImported = true
                                    runCatching { engine.ensureLoaded(promoted) }
                                    _notice.value = "Imported model loaded and active."
                                },
                                onFailure = { e ->
                                    modelStore.discardPendingImport()
                                    _notice.value = "Import failed to finalize: ${e.message}"
                                }
                            )
                        },
                        onFailure = { e ->
                            modelStore.discardPendingImport()
                            if (previous != null) runCatching { engine.ensureLoaded(previous) }
                            _notice.value = "Import failed to load (${e.message}). " +
                                if (previous != null) "Previous model restored."
                                else "No other model installed."
                        }
                    )
                },
                onFailure = { _notice.value = "Import failed: ${it.message}" }
            )
            _importing.value = false
        }
    }

    fun useStockModel() {
        if (!opGuard("model switch")) return
        modelStore.useImported = false
        // Actually unload the imported engine; status line shouldn't claim
        // stock while the import is still the loaded brain. (B19)
        viewModelScope.launch {
            val stock = modelStore.stockFile
            _notice.value = when {
                !stock.exists() -> { engine.unload(); "No stock model downloaded — import or download one." }
                runCatching { engine.ensureLoaded(stock) }.isSuccess -> "Stock E2B active."
                else -> "Stock model failed to load."
            }
        }
    }

    fun retestGpu() {
        if (!opGuard("GPU retest")) return
        viewModelScope.launch { engine.retestGpu() }
    }

    /** Direct tool run from the Tools screen (buttons, not model). */
    fun runTool(name: String, args: org.json.JSONObject) {
        if (name !in ToolProtocol.ONLINE_TOOLS && name !in ToolProtocol.OFFLINE_TOOLS &&
            pluginStore.find(name) == null) {
            _notice.value = "Unknown tool: $name"; return
        }
        if (_busy.value || _downloading.value || _importing.value) {
            _notice.value = "Busy — tool waits its turn."; return
        }
        viewModelScope.launch {
            val result = tools.execute(ToolCall(name, args))
            result.needsPermission?.let { requestPermission(it) }
            _toolCards.value = (_toolCards.value +
                ToolCard(result.name, result.output, result.ok, result.blockedOffline, _current.value?.id))
                .takeLast(20)
        }
    }

    fun send(text: String) {
        if (_busy.value) {
            // Busy taps used to vanish silently. Now they get told. (B14)
            _notice.value = "Ember is still replying — one at a time."
            return
        }
        if (_downloading.value || _importing.value) {
            _notice.value = "Model operation in progress — wait for it to finish."
            return
        }
        val model = modelStore.activeFile()
        if (model == null) {
            _notice.value = "No model yet. Download E2B (online) or import a .litertlm in Settings."
            return
        }
        _busy.value = true
        generationJob = viewModelScope.launch {
            try {
                val chat = _current.value ?: withContext(Dispatchers.IO) {
                    chatStore.create().also {
                        _chats.value = chatStore.list()
                        _current.value = it
                    }
                }
                // History BEFORE appending: the new message must not appear
                // twice in its own prompt. (B2)
                val history = chat.messages.toList()
                chat.messages.add(Message("user", text))
                if (chat.title == "New chat") chat.title = text.take(40)
                withContext(Dispatchers.IO) { chatStore.save(chat) }
                refreshChats()
                _current.value = chat
                _streamingChatId.value = chat.id
                _streaming.value = ""

                activeChatId = chat.id
                partialReply = ""
                val online = connectivity.currentlyOnline()
                val system = withContext(Dispatchers.IO) {
                    ContextAssembler.systemPrompt(persona, online, pluginStore.enabled())
                }
                // Document context rides with the question; retrieval
                // picks chunks, model cites them.
                val docContext = _attachedDoc.value?.let { doc ->
                    withContext(Dispatchers.IO) { documentStore.contextFor(doc, text) }
                }
                val effectiveText = if (docContext != null) "$docContext\n\nQuestion: $text" else text
                // KV reuse: live session for this chat+system means the
                // cache holds history; send only the new message.
                // Otherwise fold history like always. (v2.0)
                var prompt = if (engine.sessionMatches(chat.id, system)) {
                    val now = java.text.SimpleDateFormat(
                        "EEEE, MMMM d, yyyy h:mm a z", java.util.Locale.US
                    ).format(java.util.Date())
                    "[Current time: $now]\n$effectiveText"
                } else {
                    ContextAssembler.userPrompt(history, effectiveText, profile.displayName)
                }
                var finalText = ""
                val toolResults = StringBuilder()
                // Tool loop: max 3 tool rounds + one final answer round.
                // v1.6 executed the round-3 tool then discarded the answer.
                for (round in 0..3) {
                    val sb = StringBuilder()
                    var lastFlush = 0L
                    engine.generate(model, system, prompt, sessionKey = chat.id).collect { delta ->
                        sb.append(delta)
                        partialReply = sb.toString()
                        // Throttle recomposition to ~20fps. Per-token UI
                        // updates are just battery arson. (P4)
                        val now = System.currentTimeMillis()
                        if (now - lastFlush >= 50) {
                            lastFlush = now
                            _streaming.value = sanitizeReply(sb.toString())
                        }
                    }
                    _streaming.value = sanitizeReply(sb.toString())
                    val reply = sanitizeReply(sb.toString())
                    val call = ToolProtocol.parse(reply)
                    if (call == null) { finalText = reply; break }
                    if (round == 3) {
                        // Fourth tool call: don't execute, don't leak raw
                        // tool JSON as the answer either. (N4)
                        finalText = "I kept reaching for tools instead of answering. " +
                            "Based on what I found: " + toolResults.toString().take(600)
                        break
                    }
                    _streaming.value = ""
                    val result = tools.execute(call)
                    result.needsPermission?.let { perm ->
                        // Explanation dialog; grant re-sends the message.
                        requestPermission(perm, resendText = text)
                        finalText = "I need access for that — Ember will ask you now. " +
                            "Grant it and I'll run it again; deny it and we move on."
                        break
                    }
                    _toolCards.value = (_toolCards.value +
                        ToolCard(result.name, result.output, result.ok, result.blockedOffline, chat.id))
                        .takeLast(20)
                    // Cap injection at 1,500 chars; full text stays on the
                    // card. One web_fetch shouldn't evict the whole brain. (P3)
                    toolResults.append("${result.name}: ${result.output.take(400)}\n")
                    prompt = "Tool ${result.name} result:\n${result.output.take(1500)}\n\n" +
                        "Earlier tool results:\n$toolResults\n" +
                        "Now answer the user's message using this. Original message: $text"
                    finalText = ""
                }
                if (finalText.isBlank()) {
                    _notice.value = "Ember produced an empty reply. Try again, simpler."
                } else {
                    chat.messages.add(Message("assistant", finalText))
                    // Check-and-save under the same lock delete uses, so a
                    // delete in the IO window can't resurrect the chat. (B8)
                    withContext(Dispatchers.IO) {
                        synchronized(deletedIds) {
                            if (chat.id !in deletedIds) chatStore.save(chat)
                        }
                    }
                    refreshChats()
                    if (_current.value?.id == chat.id) _current.value = chat
                }
            } catch (ce: CancellationException) {
                // Stop button (or VM death). Keep partial text marked
                // stopped instead of vanishing it; session already
                // invalidated by the engine.
                val partial = sanitizeReply(partialReply)
                val chatId = activeChatId
                if (partial.isNotBlank() && chatId != null) {
                    val chat = _current.value?.takeIf { it.id == chatId }
                    if (chat != null) {
                        chat.messages.add(Message("assistant", "$partial\n[stopped]"))
                        // Cancelled job: IO needs NonCancellable or the
                        // save dies with the generation it mourns.
                        withContext(NonCancellable + Dispatchers.IO) {
                            synchronized(deletedIds) {
                                if (chat.id !in deletedIds) chatStore.save(chat)
                            }
                        }
                        refreshChats()
                    }
                }
                // Don't rethrow into viewModelScope: stop is a feature,
                // not a crash. (Job cancellation still ends the launch.)
            } catch (t: Throwable) {
                _notice.value = "Generation failed: ${t.message}"
            } finally {
                _streaming.value = ""
                _streamingChatId.value = null
                _busy.value = false
            }
        }
    }
}
