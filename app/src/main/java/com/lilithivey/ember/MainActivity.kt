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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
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

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(Unit) {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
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
                    items(chats) { chat ->
                        NavigationDrawerItem(
                            label = { Text(chat.title, maxLines = 1) },
                            selected = chat.id == current?.id,
                            onClick = { vm.openChat(chat); screen = Screen.CHAT; scope.launch { drawerState.close() } },
                            badge = {
                                Icon(Icons.Filled.Delete, "Delete",
                                    modifier = Modifier.clickable { vm.deleteChat(chat) })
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
                    // The banner Amy asked for: offline is a state, not a surprise.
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
                    Text(it, color = Amber, fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                }
                when (screen) {
                    Screen.CHAT -> ChatScreen(vm, Modifier.weight(1f))
                    Screen.TOOLS -> ToolsScreen(vm, online, Modifier.weight(1f))
                    Screen.MEMORY -> MemoryScreen(vm, Modifier.weight(1f))
                    Screen.SETTINGS -> SettingsScreen(vm, online, Modifier.weight(1f))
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
    val toolCards by vm.toolCards.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val messages = current?.messages ?: emptyList()

    LaunchedEffect(messages.size, streaming.length) {
        val count = messages.size + toolCards.size + if (streaming.isNotEmpty()) 1 else 0
        if (count > 0) listState.animateScrollToItem(count - 1)
    }

    Column(modifier) {
        if (vm.modelStore.activeFile() == null) {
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
            items(messages) { msg -> MessageBubble(msg, vm) }
            items(toolCards) { card -> ToolCardView(card) }
            if (streaming.isNotEmpty()) {
                item { MessageBubble(Message("assistant", streaming), vm, isStreaming = true) }
            }
            if (busy && streaming.isEmpty()) {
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
fun MessageBubble(msg: Message, vm: ChatViewModel, isStreaming: Boolean = false) {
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
                Text(if (isUser) "Amy" else "Ember",
                    color = if (isUser) Amber else Blood,
                    fontSize = 11.sp, fontWeight = FontWeight.Bold)
                if (isUser) {
                    Text(msg.text, color = Bone, fontSize = 15.sp)
                } else {
                    // Generative UI: text segments render as text, ui
                    // blocks render as actual components. Buttons talk back.
                    UiProtocol.segments(if (isStreaming) hidePartialBlocks(msg.text) else msg.text).forEach { seg ->
                        when (seg) {
                            is UiProtocol.Segment.Text ->
                                Text(seg.text, color = Bone, fontSize = 15.sp)
                            is UiProtocol.Segment.Ui ->
                                seg.components.forEach { GeneratedComponent(it, vm) }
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

@Composable
fun ToolsScreen(vm: ChatViewModel, online: Boolean, modifier: Modifier) {
    val toolCards by vm.toolCards.collectAsStateWithLifecycle()
    var query by remember { mutableStateOf("") }
    var city by remember { mutableStateOf("High Point") }
    var url by remember { mutableStateOf("") }

    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Offline tools", color = Amber, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Text("Always available, tent or no tent.", color = Muted, fontSize = 13.sp)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
        OutlinedTextField(city, { city = it }, label = { Text("Weather city") },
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
    var selected by remember { mutableStateOf("SOUL.md") }
    var text by remember(selected) { mutableStateOf(vm.persona.read(selected)) }
    var search by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<String>>(emptyList()) }

    Column(modifier.padding(16.dp)) {
        Text("Memory & persona", color = Amber, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Text("These files are injected into every turn (capped). Edit them like you mean it.",
            color = Muted, fontSize = 13.sp)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            vm.persona.names().forEach { name ->
                FilterChip(
                    selected = selected == name,
                    onClick = { selected = name },
                    label = { Text(name) }
                )
            }
        }
        OutlinedTextField(
            value = text, onValueChange = { text = it },
            modifier = Modifier.fillMaxWidth().weight(1f)
        )
        Button(onClick = { vm.persona.write(selected, text) }) { Text("Save $selected") }
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(search, { search = it }, label = { Text("Search memory") },
                modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Button(onClick = { hits = vm.workspace.searchMemory(search, vm.persona) }) {
                Text("Search")
            }
        }
        hits.forEach { Text(it, color = Bone, fontSize = 13.sp) }
    }
}

@Composable
fun SettingsScreen(vm: ChatViewModel, online: Boolean, modifier: Modifier) {
    val backend by vm.engine.backend.collectAsStateWithLifecycle()
    val engineStatus by vm.engine.status.collectAsStateWithLifecycle()
    val progress by vm.modelStore.downloadProgress.collectAsStateWithLifecycle()
    val importProgress by vm.modelStore.importProgress.collectAsStateWithLifecycle()
    val notice by vm.notice.collectAsStateWithLifecycle()
    var temperature by remember { mutableFloatStateOf(vm.engine.temperature) }
    var topK by remember { mutableFloatStateOf(vm.engine.topK.toFloat()) }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { vm.importModel(it) } }

    Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("Settings", color = Amber, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        Spacer(Modifier.height(12.dp))

        Text("Model", color = Amber, fontWeight = FontWeight.Bold)
        Text(vm.modelStore.statusLine(), color = Muted, fontSize = 13.sp)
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
        notice?.let { Text(it, color = Amber, fontSize = 13.sp) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.downloadModel() }, enabled = online) {
                Text(if (online) "Download E2B (2.58 GB)" else "Download (offline — blocked)")
            }
            Button(onClick = { importLauncher.launch(arrayOf("*/*")) },
                enabled = importProgress == null) {
                Text(if (importProgress == null) "Import .litertlm" else "Importing…")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.useStockModel() }) { Text("Use stock model") }
            Button(onClick = { vm.engine.retestGpu() }) { Text("Retest GPU") }
        }

        Spacer(Modifier.height(20.dp))
        Text("Sampling", color = Amber, fontWeight = FontWeight.Bold)
        Text("Temperature: ${"%.2f".format(temperature)}", color = Muted, fontSize = 13.sp)
        Slider(
            value = temperature,
            onValueChange = { temperature = it; vm.engine.temperature = it },
            valueRange = 0f..1.5f,
            colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber)
        )
        Text("Top-K: ${topK.toInt()}", color = Muted, fontSize = 13.sp)
        Slider(
            value = topK,
            onValueChange = { topK = it; vm.engine.topK = it.toInt() },
            valueRange = 1f..100f,
            colors = SliderDefaults.colors(thumbColor = Amber, activeTrackColor = Amber)
        )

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
            var v by remember { mutableFloatStateOf(c.optDouble("value", 50.0).toFloat()) }
            val min = c.optDouble("min", 0.0).toFloat()
            val max = c.optDouble("max", 100.0).toFloat()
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
            if (items != null) for (i in 0 until items.length()) {
                Text("• ${items.optString(i)}", color = Bone, fontSize = 14.sp)
            }
        }
        "chips" -> {
            val items = c.optJSONArray("items")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (items != null) for (i in 0 until items.length()) {
                    val label = items.optString(i)
                    AssistChip(onClick = { send(c.optString("send", "{value}"), label) },
                        label = { Text(label) })
                }
            }
        }
        "progress" -> {
            Text(c.optString("label", "Progress"), color = Muted, fontSize = 13.sp)
            LinearProgressIndicator(
                progress = { c.optDouble("value", 0.0).toFloat().coerceIn(0f, 1f) },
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
