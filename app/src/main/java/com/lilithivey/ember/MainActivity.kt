package com.lilithivey.ember

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import org.json.JSONObject
import kotlinx.coroutines.launch

// Palette: charcoal, bone, amber, dried-blood red. Blue was not invited.
val Charcoal = Color(0xFF141210)
val Panel = Color(0xFF211D1A)
val Panel2 = Color(0xFF2B2622)
val Bone = Color(0xFFEDE6DA)
val Muted = Color(0xFFA89C8C)
val Amber = Color(0xFFE8A33D)
val Blood = Color(0xFFB03A2E)

class MainActivity : ComponentActivity() {
    // Shared text from other apps. State, not a one-shot extra, so
    // onNewIntent (singleTop) delivers while Ember is already open.
    private val sharedState = mutableStateOf<String?>(null)

    private fun extractShared(intent: Intent?) {
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_PROCESS_TEXT ->
                intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
            else -> null
        }
        if (!text.isNullOrBlank()) sharedState.value = text
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractShared(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        extractShared(intent)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Amber, onPrimary = Charcoal,
                    background = Charcoal, onBackground = Bone,
                    surface = Panel, onSurface = Bone,
                    surfaceVariant = Panel2, onSurfaceVariant = Muted,
                    error = Blood
                )
            ) {
                // Named arg, because a trailing lambda binds to the last
                // parameter (vm) and Kotlin files that under comedy.
                Surface(Modifier.fillMaxSize(), color = Charcoal) {
                    AppRoot(sharedState.value, onSharedConsumed = { sharedState.value = null })
                }
            }
        }
    }
}

enum class Screen { CHAT, TOOLS, MEMORY, SETTINGS, PIPELINES }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(
    sharedIncoming: String? = null,
    onSharedConsumed: () -> Unit = {},
    vm: ChatViewModel = viewModel()
) {
    var screen by remember { mutableStateOf(Screen.CHAT) }
    val online by vm.connectivity.online.collectAsStateWithLifecycle()
    val chats by vm.chats.collectAsStateWithLifecycle()
    val current by vm.current.collectAsStateWithLifecycle()
    val notice by vm.notice.collectAsStateWithLifecycle()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var pendingDelete by remember { mutableStateOf<Chat?>(null) }

    // Lazy permission dialog renders above onboarding too: setup can
    // start background downloads and enable voice, and an explanation
    // dialog nobody can see explains nothing.
    val permissionRequest by vm.permissionRequest.collectAsStateWithLifecycle()
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> vm.permissionAnswered(granted) }
    permissionRequest?.let { req ->
        AlertDialog(
            onDismissRequest = { vm.dismissPermissionRequest() },
            title = { Text(req.title) },
            text = { Text(req.explanation, color = Bone, fontSize = 14.sp) },
            confirmButton = {
                TextButton(onClick = { permissionLauncher.launch(req.permission) }) {
                    Text("Continue")
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.permissionAnswered(false) }) { Text("Not now") }
            }
        )
    }

    val showOnboarding by vm.showOnboarding.collectAsStateWithLifecycle()
    if (showOnboarding) {
        // First run (or re-run from Settings). Setup owns the screen;
        // the drawer can wait its turn like everyone else.
        OnboardingScreen(vm, online)
        return
    }
    // No cold-start permission asks. POST_NOTIFICATIONS is requested
    // lazily, with an explanation, when the first background download
    // starts (ChatViewModel.withNotificationPermission).

    // Shared text lands here; user chooses summarize/save/ask.
    LaunchedEffect(sharedIncoming) {
        if (!sharedIncoming.isNullOrBlank()) {
            vm.handleSharedText(sharedIncoming)
            onSharedConsumed()
        }
    }
    val sharedText by vm.sharedText.collectAsStateWithLifecycle()
    sharedText?.let { shared ->
        AlertDialog(
            onDismissRequest = { vm.dismissShared() },
            title = { Text("Shared with Ember") },
            text = {
                Column {
                    Text(shared.take(500), color = Bone, fontSize = 13.sp,
                        modifier = Modifier.heightIn(max = 200.dp)
                            .verticalScroll(rememberScrollState()))
                    if (shared.length > 500) Text("… (${shared.length} chars total)",
                        color = Muted, fontSize = 12.sp)
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = { vm.sharedSummarize() }) { Text("Summarize") }
                    TextButton(onClick = { vm.sharedSaveNote() }) { Text("Save note") }
                    TextButton(onClick = { vm.sharedAsk() }) { Text("Ask about it") }
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissShared() }) { Text("Dismiss") }
            }
        )
    }
    val update by vm.update.collectAsStateWithLifecycle()
    update?.let { ui ->
        // Update prompt. Install is a tap, never a surprise.
        AlertDialog(
            // Later dismisses the dialog, not the download. She
            // keeps fetching in the background either way.
            onDismissRequest = { vm.dismissUpdate() },
            title = { Text("Update available") },
            text = {
                Column {
                    // Run numbers are not versions. v18 next to v1.8
                    // reads like a typo having a stroke, so the run
                    // gets a # and stays in the cheap seats.
                    Text(
                        "A newer Ember build is out " +
                            "(${"%.1f".format(ui.release.apkSize / 1e6)} MB). " +
                            "You're on v${BuildConfig.VERSION_NAME}." +
                            (ui.release.run?.let { " (release #$it)" } ?: ""),
                        color = Bone, fontSize = 14.sp
                    )
                    if (ui.downloading) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { ui.progress ?: 0f }, color = Amber,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text("Downloading in the background… ${((ui.progress ?: 0f) * 100).toInt()}%. Leave the app; a notification will say when it's ready.",
                            color = Muted, fontSize = 13.sp)
                        TextButton(onClick = { vm.cancelUpdateDownload() }) {
                            Text("Cancel download")
                        }
                    }
                    ui.error?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, color = Blood, fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.installUpdate() }, enabled = !ui.downloading) {
                    Text(if (ui.downloading) "Downloading…" else "Install")
                }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissUpdate() }) {
                    Text("Later")
                }
            }
        )
    }
    pendingDelete?.let { chat ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete chat?") },
            text = { Text("\"${chat.title}\" goes away. No undo, no seance.") },
            confirmButton = {
                TextButton(onClick = { vm.deleteChat(chat); pendingDelete = null }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Keep") }
            }
        )
    }
    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(drawerContainerColor = Panel) {
                Text("Ember", color = Amber, fontWeight = FontWeight.Bold,
                    fontSize = 20.sp, modifier = Modifier.padding(16.dp))
                ConnectivityBadge(online)
                Spacer(Modifier.height(8.dp))
                NavigationDrawerItem(
                    label = { Text("New chat") },
                    icon = { Icon(Icons.Filled.Add, null) },
                    selected = false,
                    onClick = { vm.newChat(); screen = Screen.CHAT; scope.launch { drawerState.close() } }
                )
                HorizontalDivider(color = Panel2)
                LazyColumn(Modifier.weight(1f)) {
                    items(chats, key = { it.id }) { chat ->
                        NavigationDrawerItem(
                            label = { Text(chat.title, maxLines = 1) },
                            selected = chat.id == current?.id,
                            onClick = { vm.openChat(chat); screen = Screen.CHAT; scope.launch { drawerState.close() } },
                            badge = {
                                Icon(Icons.Filled.Delete, "Delete",
                                    modifier = Modifier.clickable { pendingDelete = chat })
                            }
                        )
                    }
                }
                HorizontalDivider(color = Panel2)
                listOf(
                    Screen.TOOLS to ("Tools" to Icons.Filled.Build),
                    Screen.PIPELINES to ("Pipelines" to Icons.Filled.AccountTree),
                    Screen.MEMORY to ("Memory & persona" to Icons.Filled.Book),
                    Screen.SETTINGS to ("Settings" to Icons.Filled.Settings)
                ).forEach { (target, labelIcon) ->
                    NavigationDrawerItem(
                        label = { Text(labelIcon.first) },
                        icon = { Icon(labelIcon.second, null) },
                        selected = screen == target,
                        onClick = { screen = target; scope.launch { drawerState.close() } }
                    )
                }
            }
        }
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (screen == Screen.PIPELINES) "Pipelines" else current?.title ?: "Ember", maxLines = 1) },
                    navigationIcon = {
                        IconButton(onClick = {
                            scope.launch { drawerState.open() }
                        }) { Icon(Icons.Filled.Menu, "Menu") }
                    },
                    actions = { ConnectivityBadge(online) },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Panel)
                )
            }
        ) { padding ->
            Column(Modifier.padding(padding).fillMaxSize().imePadding()) {
                if (!online) {
                    // Offline is a state, not a surprise. Say so, loudly.
                    Row(
                        Modifier.fillMaxWidth().background(Blood).padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.CloudOff, null, tint = Bone)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Offline — chat, memory, notes, reminders work. Web search, fetch, weather, and model download are blocked.",
                            color = Bone, fontSize = 13.sp
                        )
                    }
                }
                notice?.let {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(it, color = Amber, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Text("✕", color = Muted, fontSize = 14.sp,
                            modifier = Modifier.clickable { vm.dismissNotice() }.padding(6.dp))
                    }
                }
                when (screen) {
                    Screen.CHAT -> ChatScreen(vm, Modifier.weight(1f))
                    Screen.TOOLS -> ToolsScreen(vm, online, Modifier.weight(1f))
                    Screen.PIPELINES -> com.lilithivey.ember.pipeline.PipelineScreen(vm, Modifier.weight(1f))
                    Screen.MEMORY -> MemoryScreen(vm, Modifier.weight(1f))
                    Screen.SETTINGS -> SettingsScreen(vm, online, Modifier.weight(1f)) { vm.runSetupAgain() }
                }
            }
        }
    }
}

@Composable
fun ConnectivityBadge(online: Boolean) {
    Row(
        Modifier.background(if (online) Amber else Blood, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (online) Icons.Filled.Cloud else Icons.Filled.CloudOff, null,
            tint = if (online) Charcoal else Bone, modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(if (online) "Online" else "Offline",
            color = if (online) Charcoal else Bone, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun ChatScreen(vm: ChatViewModel, modifier: Modifier) {
    val current by vm.current.collectAsStateWithLifecycle()
    val streaming by vm.streaming.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val allToolCards by vm.toolCards.collectAsStateWithLifecycle()
    val streamingChatId by vm.streamingChatId.collectAsStateWithLifecycle()
    val hasModel by vm.modelStore.hasModel.collectAsStateWithLifecycle()
    val userName by vm.userName.collectAsStateWithLifecycle()
    var input by rememberSaveable { mutableStateOf("") }
    val attachedDoc by vm.attachedDoc.collectAsStateWithLifecycle()
    val recording by vm.recording.collectAsStateWithLifecycle()
    val transcribing by vm.transcribing.collectAsStateWithLifecycle()
    val prefill by vm.prefill.collectAsStateWithLifecycle()
    // Voice transcript / shared-ask text lands in the input for
    // editing before send. Ember transcribes; the user approves.
    LaunchedEffect(prefill) {
        prefill?.let { input = it; vm.consumePrefill() }
    }
    val docLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { vm.attachDocument(it) } }
    // System recognizer fallback when no Whisper model is downloaded.
    // May use the network depending on device; the button says so.
    val recognizerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val text = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
        if (!text.isNullOrBlank()) input = text
    }
    val listState = rememberLazyListState()
    val messages = current?.messages ?: emptyList()
    // Cards belong to their chat and their turn. Null-chat cards are
    // manual Tools-screen runs; they stay on that screen. (B8/B19)
    val toolCards = allToolCards.filter { it.chatId != null && it.chatId == current?.id }
        .sortedBy { it.seq }
    val preCards = toolCards.filter { it.anchorIndex <= 0 }
    val endCards = toolCards.filter { it.anchorIndex > messages.size }
    val showStreaming = streaming.isNotEmpty() && streamingChatId == current?.id

    LaunchedEffect(messages.size, toolCards.size, showStreaming) {
        // Inline cards ride inside their message's item; only pre/end
        // cards are items of their own. Counting ghosts scrolls nowhere.
        val count = messages.size + preCards.size + endCards.size +
            if (showStreaming) 1 else 0
        if (count > 0) listState.animateScrollToItem(count - 1)
    }
    // Follow streaming only if already near the bottom; don't wrestle
    // The user's scroll position like it owes money. (P4)
    LaunchedEffect(streaming.length) {
        if (!showStreaming) return@LaunchedEffect
        val info = listState.layoutInfo
        val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
        if (lastVisible >= info.totalItemsCount - 2 && info.totalItemsCount > 0) {
            listState.scrollToItem(info.totalItemsCount - 1)
        }
    }

    Column(modifier) {
        if (!hasModel) {
            Card(
                Modifier.padding(16.dp).fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Panel2)
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("No brain installed yet", color = Amber, fontWeight = FontWeight.Bold)
                    Text(
                        "Download Gemma 4 E2B (2.58 GB, needs internet) or import a .litertlm file in Settings. " +
                            "Until then I'm a very pretty paperweight.",
                        color = Muted, fontSize = 13.sp
                    )
                }
            }
        }
        LazyColumn(state = listState, modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
            itemsIndexed(preCards, key = { _, c -> "t${c.seq}" }) { _, card -> ToolCardView(card) }
            itemsIndexed(messages, key = { i, m -> "m$i-${m.ts}" }) { i, msg ->
                Column {
                    MessageBubble(msg, vm, userName)
                    // Cards anchored after this message: the turn that
                    // ran the tool, in chronological order. No more
                    // weather card getting bumped to the bottom.
                    toolCards.filter { it.anchorIndex == i + 1 }
                        .forEach { card -> key(card.seq) { ToolCardView(card) } }
                }
            }
            itemsIndexed(endCards, key = { _, c -> "t${c.seq}" }) { _, card -> ToolCardView(card) }
            if (showStreaming) {
                item { MessageBubble(Message("assistant", streaming), vm, userName, isStreaming = true) }
            }
            if (busy && streamingChatId == current?.id && !showStreaming) {
                item {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(color = Amber, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Thinking on-device…", color = Muted, fontSize = 13.sp)
                    }
                }
            }
        }
        attachedDoc?.let { doc ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Filled.Description, null, tint = Amber, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("${doc.name} · ${doc.chunks.size} chunks", color = Muted,
                    fontSize = 12.sp, modifier = Modifier.weight(1f), maxLines = 1)
                Text("Detach", color = Blood, fontSize = 12.sp,
                    modifier = Modifier.clickable { vm.clearDocument() }.padding(6.dp))
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            IconButton(onClick = {
                docLauncher.launch(arrayOf(
                    "text/plain", "text/markdown", "text/csv", "application/json",
                    "application/pdf", "text/*"
                ))
            }) { Icon(Icons.Filled.AttachFile, "Attach document", tint = Amber) }
            IconButton(
                onClick = {
                    val model = vm.voiceStore.selected
                    if (recording || vm.voiceStore.isDownloaded(model)) {
                        vm.toggleRecording()
                    } else {
                        // No Whisper yet: system recognizer, honestly
                        // labeled in Settings. It may phone home.
                        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                            putExtra(RecognizerIntent.EXTRA_PROMPT, "Talk to Ember")
                        }
                        runCatching { recognizerLauncher.launch(intent) }
                    }
                },
                enabled = !transcribing
            ) {
                Icon(
                    if (recording) Icons.Filled.StopCircle else Icons.Filled.Mic,
                    if (recording) "Stop recording" else "Voice input",
                    tint = if (recording) Blood else Amber
                )
            }
            OutlinedTextField(
                value = input, onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = {
                    Text(when {
                        recording -> "Listening… tap mic to stop"
                        transcribing -> "Transcribing on-device…"
                        else -> "Message Ember…"
                    })
                },
                maxLines = 5
            )
            Spacer(Modifier.width(8.dp))
            if (busy) {
                // Stop button: partial text is kept, marked stopped.
                Button(
                    onClick = { vm.stopGeneration() },
                    colors = ButtonDefaults.buttonColors(containerColor = Blood, contentColor = Bone)
                ) { Icon(Icons.Filled.Stop, "Stop") }
            } else {
                Button(
                    onClick = {
                        if (input.isNotBlank()) { vm.send(input.trim()); input = "" }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = Charcoal)
                ) { Icon(Icons.Filled.Send, "Send") }
            }
        }
    }
}

@Composable
fun MessageBubble(msg: Message, vm: ChatViewModel, userName: String = "User", isStreaming: Boolean = false) {
    val isUser = msg.role == "user"
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (isUser) Panel2 else Panel
            ),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.widthIn(max = 320.dp)
        ) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (isUser) userName else "Ember",
                        color = if (isUser) Amber else Blood,
                        fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f))
                    if (!isStreaming) {
                        val copyCtx = androidx.compose.ui.platform.LocalContext.current
                        Icon(
                            Icons.Filled.ContentCopy, "Copy message", tint = Muted,
                            modifier = Modifier.size(14.dp).clickable {
                                DeviceTools.copyToClipboard(copyCtx, msg.text)
                            }.padding(2.dp)
                        )
                    }
                }
                if (isUser) {
                    Text(msg.text, color = Bone, fontSize = 15.sp)
                } else {
                    // Generative UI: text segments render as text, ui
                    // blocks render as actual components. Buttons talk back.
                    val segments = remember(msg.text, isStreaming) {
                        UiProtocol.segments(if (isStreaming) hidePartialBlocks(msg.text) else msg.text)
                    }
                    segments.forEach { seg ->
                        when (seg) {
                            is UiProtocol.Segment.Text ->
                                Text(seg.text, color = Bone, fontSize = 15.sp)
                            is UiProtocol.Segment.Ui ->
                                seg.components.forEachIndexed { i, c -> key(i, c.toString()) { GeneratedComponent(c, vm) } }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ToolCardView(card: ToolCard) {
    Card(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (card.blockedOffline) Blood else Panel2
        )
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (card.blockedOffline) Icons.Filled.CloudOff else Icons.Filled.Build,
                    null, tint = Amber, modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    card.name + if (card.blockedOffline) " — blocked (offline)" else "",
                    color = Amber, fontSize = 12.sp, fontWeight = FontWeight.Bold
                )
            }
            Text(card.output, color = Bone, fontSize = 13.sp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ToolsScreen(vm: ChatViewModel, online: Boolean, modifier: Modifier) {
    val toolCards by vm.toolCards.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    var city by remember { mutableStateOf(vm.profile.weatherCity) }
    var url by remember { mutableStateOf("") }

    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Offline tools", color = Amber, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Text("Always available, internet or no internet.", color = Muted, fontSize = 13.sp)
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.runTool("device_info", JSONObject()) }) { Text("Device info") }
            Button(onClick = { vm.runTool("datetime", JSONObject()) }) { Text("Date/time") }
            Button(onClick = { vm.runTool("note_list", JSONObject()) }) { Text("Notes") }
            Button(onClick = { vm.runTool("file_list", JSONObject()) }) { Text("Files") }
            Button(onClick = { vm.runTool("calendar_events", JSONObject().put("days", 7)) }) { Text("Calendar") }
            Button(onClick = { vm.runTool("notifications_summary", JSONObject()) }) { Text("Notifications") }
            Button(onClick = { vm.runTool("read_clipboard", JSONObject()) }) { Text("Clipboard") }
        }
        Text("Calendar/contacts ask permission only when first used.",
            color = Muted, fontSize = 12.sp)
        Spacer(Modifier.height(20.dp))
        Text("Online tools", color = Amber, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Text(
            if (online) "Connected — these will work."
            else "Offline — these are blocked until you have internet. The buttons know it too.",
            color = if (online) Muted else Blood, fontSize = 13.sp
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(query, { query = it }, label = { Text("Web search") },
            modifier = Modifier.fillMaxWidth(), enabled = online)
        Button(
            onClick = { vm.runTool("web_search", JSONObject().put("query", query)) },
            enabled = online && query.isNotBlank()
        ) {
            Icon(Icons.Filled.Search, null); Spacer(Modifier.width(6.dp))
            Text(if (online) "Search" else "Search (offline — blocked)")
        }
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(url, { url = it }, label = { Text("Fetch URL") },
            modifier = Modifier.fillMaxWidth(), enabled = online)
        Button(
            onClick = { vm.runTool("web_fetch", JSONObject().put("url", url)) },
            enabled = online && url.isNotBlank()
        ) { Text(if (online) "Fetch" else "Fetch (offline — blocked)") }
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(city, { city = it }, label = { Text("Weather city") }, placeholder = { Text("Set one in setup") },
            modifier = Modifier.fillMaxWidth(), enabled = online)
        Button(
            onClick = { vm.runTool("weather", JSONObject().put("city", city)) },
            enabled = online && city.isNotBlank()
        ) { Text(if (online) "Weather" else "Weather (offline — blocked)") }

        Spacer(Modifier.height(20.dp))
        // Only manual runs live here; chat tool cards stay in their chat.
        toolCards.filter { it.chatId == null }.sortedBy { it.seq }
            .forEach { ToolCardView(it) }
    }
}

@Composable
fun MemoryScreen(vm: ChatViewModel, modifier: Modifier) {
    var selected by rememberSaveable { mutableStateOf("SOUL.md") }
    var text by rememberSaveable(selected) { mutableStateOf(vm.persona.read(selected)) }
    var savedText by rememberSaveable(selected) { mutableStateOf(text) }
    var search by rememberSaveable { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<String>>(emptyList()) }
    val scope = rememberCoroutineScope()

    Column(modifier.padding(16.dp)) {
        Text("Memory & persona", color = Amber, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Text("These files are injected into every turn (capped). Edit them like you mean it.",
            color = Muted, fontSize = 13.sp)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            vm.persona.names().forEach { name ->
                FilterChip(
                    selected = selected == name,
                    // Autosave dirty edits on switch. Losing writing to a
                    // tab tap is a special kind of theft. (B18)
                    onClick = {
                        if (text != savedText) {
                            val old = selected; val body = text
                            scope.launch(kotlinx.coroutines.Dispatchers.IO) { vm.persona.write(old, body) }
                        }
                        selected = name
                    },
                    label = { Text(name) }
                )
            }
        }
        OutlinedTextField(
            value = text, onValueChange = { text = it },
            modifier = Modifier.fillMaxWidth().weight(1f)
        )
        Button(onClick = {
            val body = text; savedText = body
            scope.launch(kotlinx.coroutines.Dispatchers.IO) { vm.persona.write(selected, body) }
        }) { Text(if (text == savedText) "Saved $selected" else "Save $selected •") }
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(search, { search = it }, label = { Text("Search memory") },
                modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Button(onClick = {
                scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    hits = vm.workspace.searchMemory(search, vm.persona).take(20)
                }
            }) {
                Text("Search")
            }
        }
        Column(Modifier.weight(0.5f).verticalScroll(rememberScrollState())) {
            hits.forEach { Text(it, color = Bone, fontSize = 13.sp) }
        }
    }
}

@Composable
fun SettingsScreen(vm: ChatViewModel, online: Boolean, modifier: Modifier, onRunSetup: () -> Unit = {}) {
    val backend by vm.engine.backend.collectAsStateWithLifecycle()
    val engineStatus by vm.engine.status.collectAsStateWithLifecycle()
    val progress by vm.modelStore.downloadProgress.collectAsStateWithLifecycle()
    val importProgress by vm.modelStore.importProgress.collectAsStateWithLifecycle()
    val statusLine by vm.modelStore.statusLineFlow.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val downloading by vm.downloading.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    var temperature by remember { mutableFloatStateOf(vm.engine.temperature) }
    var topK by remember { mutableFloatStateOf(vm.engine.topK.toFloat()) }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { vm.importModel(it) } }

    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Settings", color = Amber, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Spacer(Modifier.height(12.dp))

        Text("Profile", color = Amber, fontWeight = FontWeight.Bold)
        Text(
            "Name: ${vm.profile.userName.ifBlank { "not set" }} · " +
                "Weather: ${vm.profile.weatherLabel.ifBlank { vm.profile.weatherCity }.ifBlank { "not set" }}",
            color = Muted, fontSize = 13.sp
        )
        Button(onClick = onRunSetup) { Text("Run setup again") }
        Spacer(Modifier.height(20.dp))

        Text("Model", color = Amber, fontWeight = FontWeight.Bold)
        Text(statusLine, color = Muted, fontSize = 13.sp)
        Text(engineStatus, color = Muted, fontSize = 13.sp)
        Text("Backend: $backend" + if (vm.engine.gpuPinnedToCpu()) " (GPU pinned to CPU for this OS build)" else "",
            color = Muted, fontSize = 13.sp)
        progress?.let {
            LinearProgressIndicator(progress = { it }, color = Amber,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
            Text("Downloading in the background… ${(it * 100).toInt()}%", color = Muted, fontSize = 13.sp)
            TextButton(onClick = { vm.cancelDownload("model-stock") }) {
                Text("Cancel download")
            }
        }
        importProgress?.let {
            LinearProgressIndicator(progress = { it }, color = Amber,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
            Text("Importing model… ${(it * 100).toInt()}% — copying gigabytes, keep the app open.",
                color = Muted, fontSize = 13.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.downloadModel() },
                enabled = online && !busy && !downloading && !importing) {
                Text(when {
                    downloading -> "Downloading…"
                    online -> "Download E2B (2.58 GB)"
                    else -> "Download (offline — blocked)"
                })
            }
            Button(onClick = { importLauncher.launch(arrayOf("*/*")) },
                enabled = !busy && !downloading && !importing) {
                Text(if (importing) "Importing…" else "Import .litertlm")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.useStockModel() },
                enabled = !busy && !downloading && !importing) { Text("Use stock model") }
            Button(onClick = { vm.retestGpu() },
                enabled = !busy && !downloading && !importing) { Text("Retest GPU") }
        }

        Spacer(Modifier.height(20.dp))
        Text("Sampling", color = Amber, fontWeight = FontWeight.Bold)
        Text("Temperature: ${"%.2f".format(temperature)}", color = Muted, fontSize = 13.sp)
        Slider(
            value = temperature,
            onValueChange = { temperature = it },
            onValueChangeFinished = { vm.engine.temperature = temperature },
            valueRange = 0f..1.5f,
            colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber)
        )
        Text("Top-K: ${topK.toInt()}", color = Muted, fontSize = 13.sp)
        Slider(
            value = topK,
            onValueChange = { topK = it },
            onValueChangeFinished = { vm.engine.topK = topK.toInt() },
            valueRange = 1f..100f,
            colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber)
        )

        Spacer(Modifier.height(20.dp))
        Text("Updates", color = Amber, fontWeight = FontWeight.Bold)
        val updateChecking by vm.updateChecking.collectAsStateWithLifecycle()
        val updateStatus by vm.updateStatus.collectAsStateWithLifecycle()
        Text(
            "Ember v${BuildConfig.VERSION_NAME}" +
                if (BuildConfig.BUILD_RUN > 0) " (release #${BuildConfig.BUILD_RUN})" else " (local build)",
            color = Muted, fontSize = 13.sp
        )
        updateStatus?.let { Text(it, color = Muted, fontSize = 13.sp) }
        if (!BuildConfig.SELF_UPDATE) {
            // F-Droid build. The store updates her; she keeps quiet.
            Text("Updates come from F-Droid in this build.", color = Muted, fontSize = 13.sp)
        }
        if (BuildConfig.SELF_UPDATE) Button(
            onClick = { vm.checkForUpdates(manual = true) },
            enabled = online && !updateChecking
        ) {
            Text(when {
                updateChecking -> "Checking…"
                online -> "Check for updates"
                else -> "Check for updates (offline — blocked)"
            })
        }

        Spacer(Modifier.height(20.dp))
        VoiceSettings(vm, online)

        Spacer(Modifier.height(20.dp))
        NotificationSettings(vm)

        Spacer(Modifier.height(20.dp))
        PluginSettings(vm, online)

        Spacer(Modifier.height(20.dp))
        Text("Connectivity", color = Amber, fontWeight = FontWeight.Bold)
        ConnectivityBadge(online)
        Text(
            if (online) "Online functions enabled: web search, fetch, weather, model download."
            else "Offline. Online functions are blocked in the UI, in the tool layer, and the model is told not to pretend otherwise.",
            color = Muted, fontSize = 13.sp
        )
    }
}

/** Renders one model-authored component. Unknown types render as nothing;
 *  E2B inventing component types is a when, not an if. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GeneratedComponent(c: JSONObject, vm: ChatViewModel) {
    fun send(template: String, value: String = "") {
        if (template.isBlank()) return
        vm.send(template.replace("{value}", value))
    }
    Spacer(Modifier.height(6.dp))
    when (c.optString("type")) {
        "card" -> Card(
            colors = CardDefaults.cardColors(containerColor = Panel2),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(12.dp)) {
                c.optString("title").takeIf { it.isNotBlank() }?.let {
                    Text(it, color = Amber, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
                c.optString("body").takeIf { it.isNotBlank() }?.let {
                    Text(it, color = Bone, fontSize = 14.sp)
                }
            }
        }
        "text" -> Text(c.optString("body"), color = Bone, fontSize = 15.sp)
        "divider" -> HorizontalDivider(color = Panel2)
        "button" -> Button(
            onClick = {
                val tool = c.optString("tool")
                if (tool.isNotBlank()) vm.runTool(tool, c.optJSONObject("args") ?: JSONObject())
                else send(c.optString("send", c.optString("label")))
            },
            colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = Charcoal),
            modifier = Modifier.fillMaxWidth()
        ) { Text(c.optString("label", "Button")) }
        "slider" -> {
            // Model-authored ranges are guilty until proven innocent:
            // min>=max or NaN crashes Compose. Coerce, don't trust. (B10)
            var rawMin = c.optDouble("min", 0.0).toFloat()
            var rawMax = c.optDouble("max", 100.0).toFloat()
            if (!rawMin.isFinite()) rawMin = 0f
            if (!rawMax.isFinite() || rawMax <= rawMin) rawMax = rawMin + 1f
            val min = rawMin; val max = rawMax
            var v by remember {
                mutableFloatStateOf(
                    c.optDouble("value", 50.0).toFloat()
                        .let { if (it.isFinite()) it else min }.coerceIn(min, max)
                )
            }
            Text("${c.optString("label", "Slider")}: ${v.toInt()}",
                color = Muted, fontSize = 13.sp)
            Slider(value = v, onValueChange = { v = it }, valueRange = min..max,
                onValueChangeFinished = { send(c.optString("send"), v.toInt().toString()) },
                colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber))
        }
        "toggle" -> {
            var on by remember { mutableStateOf(c.optBoolean("value", false)) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.optString("label", "Toggle"), color = Bone,
                    fontSize = 14.sp, modifier = Modifier.weight(1f))
                Switch(checked = on, onCheckedChange = {
                    on = it; send(c.optString("send"), it.toString())
                }, colors = SwitchDefaults.colors(checkedThumbColor = Charcoal,
                    checkedTrackColor = Amber))
            }
        }
        "input" -> {
            var v by remember { mutableStateOf("") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(value = v, onValueChange = { v = it },
                    label = { Text(c.optString("label", "Input")) },
                    placeholder = { Text(c.optString("placeholder")) },
                    modifier = Modifier.weight(1f), singleLine = true)
                Spacer(Modifier.width(8.dp))
                Button(onClick = { send(c.optString("send"), v) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Amber, contentColor = Charcoal)
                ) { Text("Send") }
            }
        }
        "list" -> {
            val items = c.optJSONArray("items")
            if (items != null) for (i in 0 until minOf(items.length(), 20)) {
                Text("• ${items.optString(i)}", color = Bone, fontSize = 14.sp)
            }
        }
        "chips" -> {
            val items = c.optJSONArray("items")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (items != null) for (i in 0 until minOf(items.length(), 12)) {
                    val label = items.optString(i)
                    AssistChip(onClick = { send(c.optString("send", "{value}"), label) },
                        label = { Text(label) })
                }
            }
        }
        "progress" -> {
            Text(c.optString("label", "Progress"), color = Muted, fontSize = 13.sp)
            LinearProgressIndicator(
                progress = { c.optDouble("value", 0.0).toFloat().let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f) },
                color = Amber, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** While streaming, never show raw ui/tool JSON being born. Cut the text
 *  at the first fenced block start and show a placeholder instead; the
 *  finished message renders the real components. */
fun hidePartialBlocks(text: String): String {
    val markers = listOf("```ui", "```tool", "``ui", "`ui", "```")
    var cut = -1
    var label = "Building interface…"
    for (m in markers) {
        val i = text.indexOf(m)
        if (i >= 0 && (cut < 0 || i < cut)) {
            cut = i
            label = if (m.contains("tool")) "Working…" else "Building interface…"
        }
    }
    if (cut < 0) return text
    val before = text.substring(0, cut).trim()
    return if (before.isEmpty()) label else "$before\n\n$label"
}


@Composable
fun VoiceSettings(vm: ChatViewModel, online: Boolean) {
    val progress by vm.voiceStore.progress.collectAsStateWithLifecycle()
    val downloading by vm.voiceStore.downloading.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    Text("Voice input (Whisper)", color = Amber, fontWeight = FontWeight.Bold)
    Text(
        "On-device transcription. Pick a model, download it once, " +
            "then the mic button works offline. No model? The mic falls " +
            "back to Android's recognizer, which may use the network.",
        color = Muted, fontSize = 13.sp
    )
    // refresh read so download/delete state re-renders
    @Suppress("UNUSED_EXPRESSION") refresh
    WhisperModel.entries.forEach { model ->
        val downloaded = vm.voiceStore.isDownloaded(model)
        val selected = vm.voiceStore.selected == model
        Card(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (selected) Panel2 else Panel
            )
        ) {
            Column(Modifier.padding(12.dp)) {
                Text(
                    "${model.label} · ~${model.sizeMb} MB" +
                        (if (selected) " · selected" else "") +
                        (if (downloaded) " · downloaded" else ""),
                    color = Bone, fontWeight = FontWeight.Bold, fontSize = 14.sp
                )
                Text(model.tradeoff, color = Muted, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!downloaded) {
                        Button(
                            onClick = { vm.downloadWhisper(model); refresh++ },
                            enabled = online && downloading == null
                        ) {
                            Text(when {
                                downloading == model -> "Downloading…"
                                online -> "Download"
                                else -> "Download (offline)"
                            })
                        }
                    } else {
                        if (!selected) Button(onClick = {
                            vm.selectWhisper(model); refresh++
                        }) { Text("Use this") }
                        Button(onClick = { vm.deleteWhisper(model); refresh++ }) {
                            Text("Delete")
                        }
                    }
                }
            }
        }
    }
    progress?.let {
        LinearProgressIndicator(progress = { it }, color = Amber,
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
        Text("Downloading Whisper in the background… ${(it * 100).toInt()}%", color = Muted, fontSize = 13.sp)
        downloading?.let { model ->
            TextButton(onClick = { vm.cancelDownload("whisper-${model.id}") }) {
                Text("Cancel download")
            }
        }
    }
}

@Composable
fun NotificationSettings(vm: ChatViewModel) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    @Suppress("UNUSED_EXPRESSION") refresh
    // Returning from Android settings is where the truth changes.
    // Recheck the actual grant on every resume; never trust a local
    // toggle that was flipped before Android said yes. It said no
    // once (restricted settings) and the UI lied about it.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                if (NotificationStore.listenerGranted(ctx) &&
                    NotificationStore.pendingEnable(ctx)
                ) {
                    NotificationStore.setEnabled(ctx, true)
                    NotificationStore.setPendingEnable(ctx, false)
                }
                refresh++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val granted = NotificationStore.listenerGranted(ctx)
    // On means granted. A pending/blocked attempt reads as off.
    val enabled = NotificationStore.effectivelyOn(ctx)
    val pending = NotificationStore.pendingEnable(ctx)
    var showExplain by remember { mutableStateOf(false) }
    Text("Notification summaries", color = Amber, fontWeight = FontWeight.Bold)
    Text(
        "Off by default. When on, Ember keeps the last 100 notifications " +
            "on this phone only, so you can ask what you missed. Nothing " +
            "leaves the device. This is the most sensitive thing Ember " +
            "can see; turn it on like you mean it.",
        color = Muted, fontSize = 13.sp
    )
    Text(
        "Ember switch: ${if (enabled) "on" else "off"} · Android access: " +
            if (granted) "granted" else "not granted" +
            " · stored: ${NotificationStore.count(ctx)}",
        color = Muted, fontSize = 13.sp
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!enabled) {
            Button(onClick = { showExplain = true }) { Text("Enable…") }
            if (pending && !granted) Button(onClick = {
                runCatching {
                    ctx.startActivity(
                        Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }) { Text("Grant Android access") }
        } else {
            Button(onClick = {
                NotificationStore.setEnabled(ctx, false)
                NotificationStore.setPendingEnable(ctx, false)
                refresh++
            }) { Text("Turn off") }
        }
        Button(onClick = { NotificationStore.clear(ctx); refresh++ }) {
            Text("Clear stored")
        }
    }
    if (!granted && (pending || NotificationStore.enabledIn(ctx))) {
        // Android 13+ restricts sensitive permissions for sideloaded apps
        // until the user un-restricts them in App info. The toggle just
        // refuses; without these steps it looks like Ember is broken.
        // She isn't. Android is being a bouncer.
        Text(
            "Android blocking it as a \"restricted setting\"? Sideloaded " +
                "apps get that. Fix: Settings → Apps → Ember → ⋮ menu → " +
                "Allow restricted settings → authenticate, then come back " +
                "and grant access. One-time ritual.",
            color = Muted, fontSize = 13.sp
        )
        Button(onClick = {
            runCatching {
                ctx.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + ctx.packageName)
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }) { Text("Open Ember app info") }
    }
    if (showExplain) {
        AlertDialog(
            onDismissRequest = { showExplain = false },
            title = { Text("Notification summaries") },
            text = {
                Text(
                    "Ember will store recent notifications locally (last 100) " +
                        "so the model can summarize what you missed. Android " +
                        "will ask you to grant listener access next. If " +
                        "Android calls it a restricted setting (sideloaded " +
                        "apps get that), Ember's Settings will walk you " +
                        "through un-restricting it. You can turn this off " +
                        "and clear the stored list any time.",
                    color = Bone, fontSize = 14.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showExplain = false
                    // Intent only. Enabled flips on resume IF Android
                    // actually granted it; restricted-settings blocks
                    // must read as off, not as a successful enable.
                    NotificationStore.setPendingEnable(ctx, true)
                    refresh++
                    runCatching {
                        ctx.startActivity(
                            Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }) { Text("Continue") }
            },
            dismissButton = {
                TextButton(onClick = { showExplain = false }) { Text("Not now") }
            }
        )
    }
}

@Composable
fun PluginSettings(vm: ChatViewModel, online: Boolean) {
    var refresh by remember { mutableIntStateOf(0) }
    @Suppress("UNUSED_EXPRESSION") refresh
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var method by remember { mutableStateOf("GET") }
    var headers by remember { mutableStateOf("") }
    var importText by remember { mutableStateOf("") }
    val ctx = androidx.compose.ui.platform.LocalContext.current

    Text("Plugin tools", color = Amber, fontWeight = FontWeight.Bold)
    Text(
        "Your own HTTP tools for the model. URL template may contain " +
            "{input}. Online-gated, localhost/LAN refused, stored locally.",
        color = Muted, fontSize = 13.sp
    )
    vm.pluginStore.list().forEach { plugin ->
        Card(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            colors = CardDefaults.cardColors(containerColor = Panel2)
        ) {
            Column(Modifier.padding(12.dp)) {
                Text("${plugin.name} · ${plugin.method}" +
                    if (plugin.enabled) "" else " · disabled",
                    color = Bone, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                Text(plugin.description, color = Muted, fontSize = 12.sp)
                Text(plugin.urlTemplate, color = Muted, fontSize = 12.sp, maxLines = 2)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.testPlugin(plugin) }, enabled = online) {
                        Text("Test")
                    }
                    Button(onClick = {
                        vm.pluginStore.upsert(plugin.copy(enabled = !plugin.enabled))
                        refresh++
                    }) { Text(if (plugin.enabled) "Disable" else "Enable") }
                    Button(onClick = { vm.pluginStore.delete(plugin.name); refresh++ }) {
                        Text("Delete")
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(name, { name = it }, label = { Text("Name (a-z, 0-9, _)") },
        modifier = Modifier.fillMaxWidth(), singleLine = true)
    OutlinedTextField(description, { description = it },
        label = { Text("Description for the model") },
        modifier = Modifier.fillMaxWidth(), singleLine = true)
    OutlinedTextField(url, { url = it },
        label = { Text("URL template, {input} placeholder") },
        modifier = Modifier.fillMaxWidth(), singleLine = true)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = method == "GET", onClick = { method = "GET" },
            label = { Text("GET") })
        FilterChip(selected = method == "POST", onClick = { method = "POST" },
            label = { Text("POST") })
    }
    OutlinedTextField(headers, { headers = it },
        label = { Text("Headers, one per line (Name: value)") },
        modifier = Modifier.fillMaxWidth(), maxLines = 3)
    Button(
        onClick = {
            val plugin = PluginTool.fromJson(
                JSONObject().put("name", name.trim().lowercase())
                    .put("description", description).put("url", url.trim())
                    .put("method", method).put("headers", headers)
            )
            if (plugin == null) {
                vm.showNotice("Invalid plugin: name must be a-z/0-9/_ and URL must start http(s)://")
            } else {
                vm.pluginStore.upsert(plugin)
                name = ""; description = ""; url = ""; headers = ""
                refresh++
            }
        },
        enabled = name.isNotBlank() && url.isNotBlank()
    ) { Text("Add plugin tool") }
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = {
            DeviceTools.copyToClipboard(ctx, vm.pluginStore.exportJson())
        }) { Text("Export to clipboard") }
    }
    OutlinedTextField(importText, { importText = it },
        label = { Text("Import plugin JSON") },
        modifier = Modifier.fillMaxWidth(), maxLines = 3)
    Button(
        onClick = {
            runCatching { vm.pluginStore.importJson(importText) }
                .onSuccess { importText = ""; refresh++ }
        },
        enabled = importText.isNotBlank()
    ) { Text("Import") }
}

