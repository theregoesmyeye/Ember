package com.lilithivey.ember.pipeline

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lilithivey.ember.*
import java.util.UUID
import kotlin.math.roundToInt

private const val NODE_WIDTH = 180f
private const val NODE_HEIGHT = 100f
private const val IN_Y = 11f
private const val OUT_Y = 89f
private fun portX(index: Int, count: Int) = NODE_WIDTH * (index + 0.5f) / count

private fun nodeColor(kind: NodeKind): Color = when (kind) {
    NodeKind.IF, NodeKind.CONTAINS -> Blood
    NodeKind.MERGE, NodeKind.OUTPUT -> Muted
    else -> Amber
}

private fun kindLabel(kind: NodeKind): String = when (kind) {
    NodeKind.LITE_RT -> "Lite-RT"
    NodeKind.CONTAINS -> "Contains"
    NodeKind.CALCULATE -> "Tool · Calculate"
    NodeKind.IF -> "If"
    NodeKind.INPUT -> "Input"
    NodeKind.MERGE -> "Merge"
    NodeKind.OUTPUT -> "Output"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PipelineScreen(vm: ChatViewModel, modifier: Modifier = Modifier) {
    val pipeline by vm.pipelineDraft.collectAsStateWithLifecycle()
    val run by vm.pipelineRun.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val storageBusy by vm.pipelineStorageBusy.collectAsStateWithLifecycle()
    // Even a drag changes the draft. Validate the actual graph, not a fond memory of it.
    val validation = remember(pipeline) {
        PipelineValidator.validate(pipeline)
    }
    val editable = !run.running && !storageBusy
    var selected by remember { mutableStateOf<String?>(null) }
    var source by remember { mutableStateOf<Endpoint?>(null) }
    var menu by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var showLog by remember { mutableStateOf(false) }
    var connectionError by remember { mutableStateOf<String?>(null) }
    var titleEdit by remember { mutableStateOf(false) }
    var newTitle by remember { mutableStateOf("") }
    fun edit(next: Pipeline) = vm.editPipeline(next)
    fun clearSelection() { selected = null; source = null; connectionError = null }
    val latest = remember(run.events) { run.events.associateBy { it.nodeId } }

    MaterialTheme(colorScheme = darkColorScheme(
        primary = Amber, onPrimary = Charcoal, primaryContainer = Panel2, onPrimaryContainer = Bone,
        secondary = Bone, onSecondary = Charcoal, secondaryContainer = Panel2, onSecondaryContainer = Bone,
        tertiary = Muted, onTertiary = Charcoal, tertiaryContainer = Panel2, onTertiaryContainer = Bone,
        background = Charcoal, onBackground = Bone, surface = Panel, onSurface = Bone,
        surfaceVariant = Panel2, onSurfaceVariant = Muted, outline = Muted, outlineVariant = Panel2,
        error = Blood, onError = Bone, errorContainer = Panel2, onErrorContainer = Bone,
        surfaceTint = Amber, inverseSurface = Bone, inverseOnSurface = Charcoal, inversePrimary = Blood
    )) {
        Column(modifier.fillMaxWidth().background(Charcoal)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(pipeline.title, color = Bone, fontWeight = FontWeight.Bold, fontSize = 20.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${if (run.running) "Running" else "Editing"} · nodes ${pipeline.nodes.size} · edges ${pipeline.edges.size}",
                        color = Muted, fontSize = 12.sp)
                }
                if (run.running) Button(onClick = vm::cancelPipeline) { Text("Cancel") }
                else Button(onClick = { prompt = true }, enabled = validation.valid && !busy && !storageBusy) { Text("Run") }
                Box {
                    IconButton(onClick = { menu = true }) { Text("⋮", color = Bone, fontSize = 24.sp) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Save draft") }, enabled = editable, onClick = { vm.savePipeline(); menu = false })
                        DropdownMenuItem(text = { Text("Load draft") }, enabled = editable, onClick = { clearSelection(); vm.loadPipeline(); menu = false })
                        DropdownMenuItem(text = { Text("Load Showcase") }, enabled = editable, onClick = {
                            clearSelection(); edit(ShowcasePipeline.create()); menu = false
                        })
                        DropdownMenuItem(text = { Text("Rename") }, enabled = editable, onClick = {
                            newTitle = pipeline.title; titleEdit = true; menu = false
                        })
                        DropdownMenuItem(text = { Text("Run log") }, onClick = { showLog = true; menu = false })
                    }
                }
            }
            var addMenu by remember { mutableStateOf(false) }
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                PipelineCanvas(
                    pipeline = pipeline, modifier = Modifier.fillMaxSize(), editable = editable,
                    source = source, nodeStates = latest,
                    onSelect = { selected = it },
                    onMove = { id, dx, dy ->
                        val current = vm.pipelineDraft.value
                        edit(current.copy(nodes = current.nodes.map {
                            if (it.id == id) it.copy(x = (it.x + dx).coerceIn(-100_000f,100_000f),
                                y = (it.y + dy).coerceIn(-100_000f,100_000f)) else it
                        }))
                    },
                    onOutput = { source = if (source == it) null else it; connectionError = null },
                    onInput = { target ->
                        val start = source
                        if (start == null) {
                            connectionError = "Select an output port first."
                        } else {
                            val a = pipeline.nodes.find { it.id == start.node }
                            val b = pipeline.nodes.find { it.id == target.node }
                            val from = a?.let { NodeRegistry.spec(it.kind).outputs.find { p -> p.id == start.port } }
                            val to = b?.let { NodeRegistry.spec(it.kind).inputs.find { p -> p.id == target.port } }
                            when {
                                start.node == target.node -> connectionError = "A node cannot feed itself."
                                from == null || to == null || from.type != to.type -> connectionError = "Port types do not match."
                                pipeline.edges.any { it.to == target } -> connectionError = "Input already connected. Remove its edge in the inspector."
                                pipeline.edges.size >= MAX_PIPELINE_NODES * 2 -> connectionError = "Edge limit reached."
                                else -> {
                                    edit(pipeline.copy(edges = pipeline.edges + PipelineEdge(start, target)))
                                    source = null; connectionError = null
                                }
                            }
                        }
                    }
                )
                Box(Modifier.align(Alignment.BottomEnd).padding(12.dp)) {
                    FloatingActionButton(onClick = { if (editable) addMenu = true }, containerColor = if (editable) Amber else Panel2,
                        contentColor = if (editable) Charcoal else Muted) { Text("+", fontSize = 28.sp) }
                    DropdownMenu(expanded = addMenu, onDismissRequest = { addMenu = false }) {
                        NodeKind.entries.forEach { kind ->
                            DropdownMenuItem(text = { Text(kindLabel(kind)) },
                                enabled = editable && pipeline.nodes.size < MAX_PIPELINE_NODES &&
                                    (kind !in setOf(NodeKind.INPUT, NodeKind.OUTPUT) || pipeline.nodes.none { it.kind == kind }),
                                onClick = {
                                    val id = UUID.randomUUID().toString()
                                    val x = pipeline.nodes.minOfOrNull { it.x } ?: 0f
                                    val y = (pipeline.nodes.maxOfOrNull { it.y } ?: -140f) + 140f
                                    edit(pipeline.copy(nodes = pipeline.nodes + PipelineNode(id, kind, kindLabel(kind), x, y.coerceAtMost(100_000f))))
                                    addMenu = false; selected = id
                                })
                        }
                    }
                }
            }
            Column(Modifier.fillMaxWidth().background(Panel).padding(10.dp)) {
                Text(if (validation.valid) "Pipeline is valid (wiring)" else "Pipeline invalid · ${validation.issues.size} issue(s)",
                    color = if (validation.valid) Bone else Amber, fontWeight = FontWeight.Bold)
                (connectionError ?: source?.let { "Select an input for ${it.port}." } ?: validation.issues.firstOrNull())?.let {
                    Text(it, color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (run.running || run.output != null || run.error != null) {
                    val status = when {
                        run.running -> "Running · ${latest.values.count { it.state == NodeState.SUCCEEDED }} completed"
                        run.error != null -> run.error.orEmpty()
                        else -> "Completed"
                    }
                    TextButton(onClick = { showLog = true }) { Text(status, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
        val inspected = pipeline.nodes.find { it.id == selected }
        if (inspected != null) {
            ModalBottomSheet(onDismissRequest = { selected = null }, containerColor = Panel) {
                Column(Modifier.fillMaxWidth().padding(16.dp).verticalScroll(rememberScrollState())) {
                    Text(kindLabel(inspected.kind), color = Amber)
                    OutlinedTextField(value = inspected.title, onValueChange = { value ->
                        edit(pipeline.copy(nodes = pipeline.nodes.map { if (it.id == inspected.id) it.copy(title = value.take(80)) else it }))
                    }, label = { Text("Title") }, enabled = editable, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (inspected.kind in setOf(NodeKind.CONTAINS, NodeKind.LITE_RT)) {
                        OutlinedTextField(value = inspected.argument, onValueChange = { value ->
                            edit(pipeline.copy(nodes = pipeline.nodes.map { if (it.id == inspected.id) it.copy(argument = value.take(1000)) else it }))
                        }, label = { Text(if (inspected.kind == NodeKind.LITE_RT) "Instruction" else "Text to match") },
                            enabled = editable, modifier = Modifier.fillMaxWidth())
                    }
                    val spec = NodeRegistry.spec(inspected.kind)
                    Text("Inputs: " + spec.inputs.joinToString { "${it.id}: ${it.type}" }.ifBlank { "None" }, color = Muted)
                    Text("Outputs: " + spec.outputs.joinToString { "${it.id}: ${it.type}" }.ifBlank { "None" }, color = Muted)
                    latest[inspected.id]?.let { Text("Run: ${it.state} ${it.detail}", color = Bone) }
                    pipeline.edges.filter { it.from.node == inspected.id || it.to.node == inspected.id }.forEach { edge ->
                        TextButton(enabled = editable, onClick = { edit(pipeline.copy(edges = pipeline.edges - edge)) }) {
                            Text("Disconnect ${edge.from.port} → ${edge.to.port}")
                        }
                    }
                    TextButton(enabled = editable, onClick = {
                        edit(pipeline.copy(nodes = pipeline.nodes.filterNot { it.id == inspected.id },
                            edges = pipeline.edges.filterNot { it.from.node == inspected.id || it.to.node == inspected.id }))
                        clearSelection()
                    }) { Text("Delete node", color = if (editable) Amber else Muted) }
                    Spacer(Modifier.height(20.dp))
                }
            }
        }
        if (titleEdit) AlertDialog(onDismissRequest = { titleEdit = false }, title = { Text("Pipeline title") },
            text = { OutlinedTextField(value = newTitle, onValueChange = { newTitle = it.take(100) }, singleLine = true) },
            confirmButton = { TextButton(onClick = { edit(pipeline.copy(title = newTitle.trim())); titleEdit = false },
                enabled = editable && newTitle.isNotBlank()) { Text("Rename") } },
            dismissButton = { TextButton(onClick = { titleEdit = false }) { Text("Cancel") } })
        if (prompt) AlertDialog(onDismissRequest = { prompt = false }, title = { Text("Run pipeline") },
            text = {
                Column {
                    Text("Runs locally. Lite-RT nodes require an installed model.", color = Muted)
                    OutlinedTextField(value = input, onValueChange = { input = it.take(MAX_PIPELINE_TEXT) },
                        label = { Text("Input text") }, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = { TextButton(onClick = { prompt = false; vm.runPipeline(input) },
                enabled = input.isNotBlank() && !busy && validation.valid) { Text("Run") } },
            dismissButton = { TextButton(onClick = { prompt = false }) { Text("Cancel") } })
        if (showLog) AlertDialog(onDismissRequest = { showLog = false }, title = { Text("Run log") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    if (run.events.isEmpty()) Text("No node events recorded.")
                    run.events.forEach { e ->
                        Text("${pipeline.nodes.find { it.id == e.nodeId }?.title ?: e.nodeId}: ${e.state}", color = Bone)
                        if (e.detail.isNotBlank()) Text(e.detail, color = Muted)
                    }
                    run.error?.let { Text(it, color = Amber) }
                    run.output?.let { Text("Output", fontWeight = FontWeight.Bold); Text(it, color = Bone) }
                }
            },
            confirmButton = { TextButton(onClick = { showLog = false }) { Text("Close") } })
    }
}

@Composable
private fun PipelineCanvas(
    pipeline: Pipeline, modifier: Modifier, editable: Boolean, source: Endpoint?,
    nodeStates: Map<String, NodeEvent>,
    onSelect: (String) -> Unit, onMove: (String, Float, Float) -> Unit,
    onOutput: (Endpoint) -> Unit, onInput: (Endpoint) -> Unit
) {
    var zoom by remember { mutableFloatStateOf(0.8f) }
    var pan by remember { mutableStateOf(Offset(24f, 24f)) }
    val density = LocalDensity.current.density
    val move by rememberUpdatedState(onMove)
    BoxWithConstraints(modifier.background(Charcoal)) {
        fun fit() {
            if (pipeline.nodes.isEmpty()) { zoom = 1f; pan = Offset(24f,24f); return }
            val left = pipeline.nodes.minOf { it.x }
            val top = pipeline.nodes.minOf { it.y }
            val width = pipeline.nodes.maxOf { it.x } - left + NODE_WIDTH
            val height = pipeline.nodes.maxOf { it.y } - top + NODE_HEIGHT
            zoom = minOf((maxWidth.value - 32f) / width, (maxHeight.value - 32f) / height).coerceIn(0.15f, 1.8f)
            pan = Offset((maxWidth.value - width * zoom) / 2 - left * zoom,
                (maxHeight.value - height * zoom) / 2 - top * zoom)
        }
        fun changeZoom(factor: Float) {
            val center = Offset(maxWidth.value / 2, maxHeight.value / 2)
            val next = (zoom * factor).coerceIn(0.15f, 1.8f)
            pan = center - (center - pan) * (next / zoom)
            zoom = next
        }
        LaunchedEffect(Unit) { fit() }
        val nodes = remember(pipeline.nodes) { pipeline.nodes.associateBy { it.id } }
        Canvas(Modifier.fillMaxSize().pointerInput(density) {
            detectTransformGestures { centroid, displacement, factor, _ ->
                val at = centroid / density
                val next = (zoom * factor).coerceIn(0.15f, 1.8f)
                pan = at - (at - pan) * (next / zoom) + displacement / density
                zoom = next
            }
        }) {
            val step = (20f * zoom * density).coerceAtLeast(8f)
            var x = ((pan.x * density) % step + step) % step
            while (x < size.width) {
                var y = ((pan.y * density) % step + step) % step
                while (y < size.height) {
                    drawCircle(Muted.copy(alpha = 0.22f), 0.9.dp.toPx(), Offset(x,y))
                    y += step
                }
                x += step
            }
            fun port(endpoint: Endpoint, output: Boolean): Offset? {
                val n = nodes[endpoint.node] ?: return null
                val spec = NodeRegistry.spec(n.kind)
                val ports = if (output) spec.outputs else spec.inputs
                val index = ports.indexOfFirst { it.id == endpoint.port }
                if (index < 0) return null
                return (Offset(n.x + portX(index, ports.size), n.y + if (output) OUT_Y else IN_Y) * zoom + pan) * density
            }
            pipeline.edges.forEach { edge ->
                val a = port(edge.from, true) ?: return@forEach
                val b = port(edge.to, false) ?: return@forEach
                val bend = maxOf(24f * density, kotlin.math.abs(b.y-a.y) * 0.45f)
                drawPath(Path().apply {
                    moveTo(a.x,a.y)
                    cubicTo(a.x,a.y+bend,b.x,b.y-bend,b.x,b.y)
                }, Muted.copy(alpha=0.8f), style = androidx.compose.ui.graphics.drawscope.Stroke(1.6.dp.toPx()))
            }
        }
        for (node in pipeline.nodes) {
            val left = node.x * zoom + pan.x
            val top = node.y * zoom + pan.y
            // If it's off-screen, composing it is just charity for the battery.
            if (left + NODE_WIDTH*zoom < 0 || top + NODE_HEIGHT*zoom < 0 || left > maxWidth.value || top > maxHeight.value) continue
            val spec = NodeRegistry.spec(node.kind)
            val shade = nodeColor(node.kind)
            val state = nodeStates[node.id]?.state
            key(node.id) {
                Box(Modifier.offset { IntOffset((left*density).roundToInt(), (top*density).roundToInt()) }
                    .requiredSize(NODE_WIDTH.dp, NODE_HEIGHT.dp)
                    .graphicsLayer { scaleX = zoom; scaleY = zoom; transformOrigin = TransformOrigin(0f,0f) }
                    .background(Panel, RoundedCornerShape(8.dp))
                    .border(1.dp, if (state == NodeState.FAILED) Blood else if (state == NodeState.RUNNING) Amber else Muted, RoundedCornerShape(8.dp))) {
                    Column(Modifier.align(Alignment.Center).fillMaxWidth().height(54.dp)
                        .background(shade.copy(alpha = 0.20f))
                        .clickable { onSelect(node.id) }
                        .pointerInput(node.id, editable, density) {
                            if (editable) detectDragGestures { change, amount ->
                                change.consume()
                                move(node.id, amount.x / density, amount.y / density)
                            }
                        }.padding(horizontal = 5.dp, vertical = 2.dp),
                        verticalArrangement = Arrangement.Center) {
                        Text(kindLabel(node.kind), color = if (shade == Blood) Bone else shade, fontSize = 10.sp, maxLines = 1)
                        Text(node.title, color = Bone, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        state?.let { Text(it.name.lowercase(), color = Amber, fontSize = 10.sp, maxLines = 1) }
                    }
                    Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(22.dp)) {
                        spec.inputs.forEach { p ->
                            Box(Modifier.weight(1f).fillMaxHeight().clickable(enabled = editable) { onInput(Endpoint(node.id,p.id)) },
                                contentAlignment = Alignment.Center) {
                                Text("● ${p.id}", color = if (p.type == PortType.BOOLEAN) Bone else Amber, fontSize = 10.sp, maxLines = 1)
                            }
                        }
                    }
                    Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(22.dp)) {
                        spec.outputs.forEach { p ->
                            val endpoint = Endpoint(node.id,p.id)
                            Box(Modifier.weight(1f).fillMaxHeight().background(if (source == endpoint) Blood else Color.Transparent)
                                .clickable(enabled = editable) { onOutput(endpoint) }, contentAlignment = Alignment.Center) {
                                Text("● ${p.id}", color = if (p.type == PortType.BOOLEAN) Bone else Amber, fontSize = 10.sp, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
        Column(Modifier.align(Alignment.TopEnd).padding(8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Button(onClick = { changeZoom(1.25f) }, contentPadding = PaddingValues(8.dp)) { Text("Zoom +") }
            Button(onClick = { changeZoom(0.8f) }, contentPadding = PaddingValues(8.dp)) { Text("Zoom −") }
            Button(onClick = { fit() }, contentPadding = PaddingValues(8.dp)) { Text("Fit") }
        }
    }
}
