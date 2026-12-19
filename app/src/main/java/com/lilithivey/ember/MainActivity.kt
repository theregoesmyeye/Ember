package com.lilithivey.ember

import android.Manifest
import android.os.Bundle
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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
                Surface(Modifier.fillMaxSize(), color = Charcoal) { AppRoot() }
            }
        }
    }
}

enum class Screen { CHAT, TOOLS, MEMORY, SETTINGS }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(vm: ChatViewModel = viewModel()) {
    var screen by remember { mutableStateOf(Screen.CHAT) }
    val online by vm.connectivity.online.collectAsStateWithLifecycle()
    val chats by vm.chats.collectAsStateWithLifecycle()
    val current by vm.current.collectAsStateWithLifecycle()
    val notice by vm.notice.collectAsStateWithLifecycle()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var pendingDelete by remember { mutableStateOf<Chat?>(null) }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val showOnboarding by vm.showOnboarding.collectAsStateWithLifecycle()
    if (showOnboarding) {
        // First run (or re-run from Settings). Setup owns the screen;
        // the drawer can wait its turn like everyone else.
        OnboardingScreen(vm, online)
        return
    }
    LaunchedEffect(Unit) {
        // Ask once per cold start only if not already granted. Nagging
        // with a permission dialog is still nagging.
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    val update by vm.update.collectAsStateWithLifecycle()
    update?.let { ui ->
        // Update prompt. Install is a tap, never a surprise.
        AlertDialog(
            onDismissRequest = { if (!ui.downloading) vm.dismissUpdate() },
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
                        Text("Downloading… ${((ui.progress ?: 0f) * 100).toInt()}%",
                            color = Muted, fontSize = 13.sp)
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
                TextButton(onClick = { vm.dismissUpdate() }, enabled = !ui.downloading) {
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
                    title = { Text(current?.title ?: "Ember", maxLines = 1) },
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
    val listState = rememberLazyListState()
    val messages = current?.messages ?: emptyList()
    // Cards/streaming belong to their chat, not whichever is open. (B8/B19)
    val toolCards = allToolCards.filter { it.chatId == null || it.chatId == current?.id }
    val showStreaming = streaming.isNotEmpty() && streamingChatId == current?.id

    LaunchedEffect(messages.size, toolCards.size, showStreaming) {
        val count = messages.size + toolCards.size + if (showStreaming) 1 else 0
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
            itemsIndexed(messages, key = { i, m -> "m$i-${m.ts}" }) { _, msg -> MessageBubble(msg, vm, userName) }
            itemsIndexed(toolCards, key = { i, c -> "t$i-${c.name}" }) { _, card -> ToolCardView(card) }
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
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            OutlinedTextField(
                value = input, onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("Message Ember…") },
                maxLines = 5
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    if (input.isNotBlank()) { vm.send(input.trim()); input = "" }
                },
                enabled = !busy,
                colors = ButtonDefaults.buttonColors(containerColor = Amber, contentColor = Charcoal)
            ) { Icon(Icons.Filled.Send, "Send") }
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
                Text(if (isUser) userName else "Ember",
                    color = if (isUser) Amber else Blood,
                    fontSize = 11.sp, fontWeight = FontWeight.Bold)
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
        }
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
        toolCards.forEach { ToolCardView(it) }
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
            Text("Downloading… ${(it * 100).toInt()}%", color = Muted, fontSize = 13.sp)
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
