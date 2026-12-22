package com.lilithivey.ember.pipeline

import com.lilithivey.ember.LocalCalculator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

const val PIPELINE_SCHEMA = 1
const val MAX_PIPELINE_NODES = 64
const val MAX_PIPELINE_TEXT = 4000

enum class PortType { TEXT, BOOLEAN }
enum class NodeKind { INPUT, LITE_RT, CONTAINS, STARTS_WITH, STRIP_PREFIX, IF, MERGE, CALCULATE, OUTPUT }
data class Port(val id: String, val type: PortType, val required: Boolean = true)
data class NodeSpec(val inputs: List<Port>, val outputs: List<Port>)

object NodeRegistry {
    private fun text(id: String, required: Boolean = true) = Port(id, PortType.TEXT, required)
    private fun bool(id: String) = Port(id, PortType.BOOLEAN)
    val specs = mapOf(
        NodeKind.INPUT to NodeSpec(emptyList(), listOf(text("text"))),
        NodeKind.LITE_RT to NodeSpec(listOf(text("text")), listOf(text("text"))),
        NodeKind.CONTAINS to NodeSpec(listOf(text("text")), listOf(bool("matched"))),
        NodeKind.STARTS_WITH to NodeSpec(listOf(text("text")), listOf(bool("matched"))),
        NodeKind.STRIP_PREFIX to NodeSpec(listOf(text("text")), listOf(text("text"))),
        NodeKind.IF to NodeSpec(listOf(text("text"), bool("condition")), listOf(text("true"), text("false"))),
        NodeKind.MERGE to NodeSpec(listOf(text("first", false), text("second", false)), listOf(text("text"))),
        NodeKind.CALCULATE to NodeSpec(listOf(text("expression")), listOf(text("text"))),
        NodeKind.OUTPUT to NodeSpec(listOf(text("text")), emptyList())
    )
    fun spec(kind: NodeKind): NodeSpec = specs.getValue(kind)
}

data class PipelineNode(
    val id: String, val kind: NodeKind, val title: String,
    val x: Float, val y: Float, val argument: String = ""
)
data class PipelineViewport(val zoom: Float, val panX: Float, val panY: Float)
internal fun screenDeltaToCanvas(pixels: Float, density: Float, zoom: Float): Float = pixels / (density * zoom)
data class Endpoint(val node: String, val port: String)
data class PipelineEdge(val from: Endpoint, val to: Endpoint)
data class Pipeline(
    val title: String,
    val nodes: List<PipelineNode>,
    val edges: List<PipelineEdge>,
    val schema: Int = PIPELINE_SCHEMA
)

data class Validation(val issues: List<String>, val order: List<String>) {
    val wiringValid: Boolean get() = issues.isEmpty()
}

object PipelineValidator {
    fun validate(pipeline: Pipeline): Validation {
        val issues = mutableListOf<String>()
        val nodes = pipeline.nodes.associateBy { it.id }
        if (pipeline.schema != PIPELINE_SCHEMA) issues += "Unsupported pipeline schema"
        if (pipeline.title.isBlank() || pipeline.title.length > 100) issues += "Invalid pipeline title"
        if (pipeline.nodes.size !in 2..MAX_PIPELINE_NODES) issues += "Expected 2–$MAX_PIPELINE_NODES nodes"
        if (pipeline.edges.size > MAX_PIPELINE_NODES * 2) issues += "Too many edges"
        if (nodes.size != pipeline.nodes.size) issues += "Duplicate node IDs"
        if (pipeline.nodes.count { it.kind == NodeKind.INPUT } != 1) issues += "Exactly one Input is required"
        if (pipeline.nodes.count { it.kind == NodeKind.OUTPUT } != 1) issues += "Exactly one Output is required"
        for (node in pipeline.nodes) {
            if (!node.id.matches(Regex("[a-zA-Z0-9_-]{1,64}"))) issues += "Invalid node ID: ${node.id}"
            if (node.title.isBlank() || node.title.length > 80) issues += "Invalid node title: ${node.id}"
            if (!node.x.isFinite() || !node.y.isFinite() || kotlin.math.abs(node.x) > 100_000 || kotlin.math.abs(node.y) > 100_000)
                issues += "Invalid position: ${node.id}"
            if (node.kind in setOf(NodeKind.LITE_RT, NodeKind.CONTAINS, NodeKind.STARTS_WITH, NodeKind.STRIP_PREFIX) && node.argument.isBlank())
                issues += "${node.title}: argument is required"
            if (node.argument.length > 1000) issues += "${node.title}: argument exceeds 1000 characters"
        }
        val usable = mutableListOf<PipelineEdge>()
        val inputCounts = pipeline.edges.groupingBy { it.to }.eachCount()
        for (edge in pipeline.edges) {
            val source = nodes[edge.from.node]
            val target = nodes[edge.to.node]
            val out = source?.let { NodeRegistry.spec(it.kind).outputs.find { p -> p.id == edge.from.port } }
            val input = target?.let { NodeRegistry.spec(it.kind).inputs.find { p -> p.id == edge.to.port } }
            if (out == null || input == null) {
                issues += "Unknown endpoint: ${edge.from} → ${edge.to}"
                continue
            }
            val duplicate = inputCounts.getValue(edge.to) > 1
            val mismatch = out.type != input.type
            if (duplicate) issues += "Multiple connections to ${target?.title ?: edge.to.node}.${input.id}"
            if (mismatch) issues += "Type mismatch: ${out.type} → ${input.type}"
            // No arbitrary winner. A contested input has no valid incoming edge.
            if (!duplicate && !mismatch) usable += edge
        }
        for (node in pipeline.nodes) {
            val incoming = usable.filter { it.to.node == node.id }
            for (port in NodeRegistry.spec(node.kind).inputs.filter { it.required }) {
                if (incoming.none { it.to.port == port.id }) issues += "${node.title}: missing ${port.id}"
            }
            if (node.kind == NodeKind.MERGE && incoming.isEmpty()) issues += "${node.title}: connect at least one input"
        }

        // Kahn's algorithm. A loop is a mistake, not an invitation to heat the phone.
        val degrees = nodes.keys.associateWith { id -> usable.count { it.to.node == id } }.toMutableMap()
        val ready = ArrayDeque(nodes.keys.filter { degrees[it] == 0 })
        val order = mutableListOf<String>()
        while (ready.isNotEmpty()) {
            val id = ready.removeFirst()
            order += id
            for (edge in usable.filter { it.from.node == id }) {
                val next = edge.to.node
                val degree = degrees.getValue(next) - 1
                degrees[next] = degree
                if (degree == 0) ready.addLast(next)
            }
        }
        if (order.size != nodes.size) issues += "Cycle detected"
        fun reachable(start: List<String>, backwards: Boolean): Set<String> {
            val seen = start.toMutableSet()
            val pending = ArrayDeque(start)
            while (pending.isNotEmpty()) {
                val id = pending.removeFirst()
                usable.forEach {
                    val a = if (backwards) it.to.node else it.from.node
                    val b = if (backwards) it.from.node else it.to.node
                    if (a == id && seen.add(b)) pending.addLast(b)
                }
            }
            return seen
        }
        val fromInput = reachable(pipeline.nodes.filter { it.kind == NodeKind.INPUT }.map { it.id }, false)
        val toOutput = reachable(pipeline.nodes.filter { it.kind == NodeKind.OUTPUT }.map { it.id }, true)
        for (node in pipeline.nodes) {
            if (node.id !in fromInput) issues += "${node.title}: unreachable from Input"
            if (node.id !in toOutput) issues += "${node.title}: cannot reach Output"
        }
        return Validation(issues.distinct(), order)
    }
}

sealed interface PipelineValue {
    data class Text(val value: String) : PipelineValue
    data class Flag(val value: Boolean) : PipelineValue
}

enum class NodeState { RUNNING, SUCCEEDED, SKIPPED, FAILED, CANCELLED }
data class NodeEvent(val nodeId: String, val state: NodeState, val detail: String = "")

interface PipelineRuntime {
    suspend fun generate(instruction: String, input: String): String
}

class PipelineExecutor(private val runtime: PipelineRuntime) {
    suspend fun run(pipeline: Pipeline, input: String, event: (NodeEvent) -> Unit): String {
        val validation = PipelineValidator.validate(pipeline)
        require(validation.wiringValid) { validation.issues.joinToString("; ") }
        require(input.isNotBlank() && input.length <= MAX_PIPELINE_TEXT) { "Input must be 1–$MAX_PIPELINE_TEXT characters" }
        val values = mutableMapOf<Endpoint, PipelineValue>()
        val nodes = pipeline.nodes.associateBy { it.id }
        var result: String? = null
        for (id in validation.order) {
            currentCoroutineContext().ensureActive()
            val node = nodes.getValue(id)
            val incoming = pipeline.edges.filter { it.to.node == id }.mapNotNull { edge ->
                values[edge.from]?.let { edge.to.port to it }
            }.toMap()
            val spec = NodeRegistry.spec(node.kind)
            if (spec.inputs.any { it.required && it.id !in incoming } ||
                (node.kind == NodeKind.MERGE && incoming.isEmpty())) {
                event(NodeEvent(id, NodeState.SKIPPED, "No active input"))
                continue
            }
            event(NodeEvent(id, NodeState.RUNNING))
            try {
                fun text(port: String) = (incoming.getValue(port) as PipelineValue.Text).value
                fun put(port: String, value: PipelineValue) { values[Endpoint(id, port)] = value }
                fun putText(port: String, text: String) {
                    require(text.isNotBlank() && text.length <= MAX_PIPELINE_TEXT) { "Empty or oversized node output" }
                    put(port, PipelineValue.Text(text))
                }
                when (node.kind) {
                    NodeKind.INPUT -> putText("text", input)
                    NodeKind.LITE_RT -> putText("text", runtime.generate(node.argument, text("text")))
                    NodeKind.CONTAINS -> put("matched", PipelineValue.Flag(text("text").contains(node.argument, ignoreCase = true)))
                    NodeKind.STARTS_WITH -> put("matched", PipelineValue.Flag(text("text").startsWith(node.argument, ignoreCase = true)))
                    NodeKind.STRIP_PREFIX -> {
                        val value = text("text")
                        require(value.startsWith(node.argument, ignoreCase = true)) { "Expected prefix was not present" }
                        putText("text", value.drop(node.argument.length).trimStart())
                    }
                    NodeKind.IF -> {
                        val condition = (incoming.getValue("condition") as PipelineValue.Flag).value
                        putText(if (condition) "true" else "false", text("text"))
                    }
                    NodeKind.MERGE -> {
                        require(incoming.size == 1) { "Merge received two active branches; choose exactly one" }
                        putText("text", (incoming.values.single() as PipelineValue.Text).value)
                    }
                    NodeKind.CALCULATE -> {
                        // Direct local arithmetic. A user plugin named calculate is still not a calculator.
                        val expression = text("expression")
                        require(expression.length <= 256) { "Calculator input exceeds 256 characters" }
                        putText("text", LocalCalculator.evaluate(expression).toString())
                    }
                    NodeKind.OUTPUT -> result = text("text")
                }
                currentCoroutineContext().ensureActive()
                event(NodeEvent(id, NodeState.SUCCEEDED))
            } catch (cancelled: CancellationException) {
                event(NodeEvent(id, NodeState.CANCELLED))
                throw cancelled
            } catch (failure: Exception) {
                event(NodeEvent(id, NodeState.FAILED, failure.message ?: "Node failed"))
                throw failure
            }
        }
        return checkNotNull(result) { "Wiring valid, but no active path reached Output at runtime" }
    }
}

object ShowcasePipeline {
    fun create(): Pipeline {
        fun node(id: String, kind: NodeKind, title: String, x: Int, y: Int, argument: String = "") =
            PipelineNode(id, kind, title, x.toFloat(), y.toFloat(), argument)
        fun edge(a: String, ap: String, b: String, bp: String) = PipelineEdge(Endpoint(a, ap), Endpoint(b, bp))
        return Pipeline(
            title = "Showcase — offline",
            nodes = listOf(
                node("in", NodeKind.INPUT, "Input", 200, 24),
                node("check", NodeKind.STARTS_WITH, "Echo request?", 24, 224, "echo:"),
                node("branch", NodeKind.IF, "Choose path", 224, 424),
                node("strip", NodeKind.STRIP_PREFIX, "Strip echo prefix", 24, 624, "echo:"),
                node("reply", NodeKind.LITE_RT, "Chat reply", 424, 624,
                    "Answer the supplied text concisely. Do not call tools or claim online access."),
                node("merge", NodeKind.MERGE, "Join selected path", 224, 824),
                node("out", NodeKind.OUTPUT, "Output", 224, 1024)
            ),
            edges = listOf(
                edge("in", "text", "check", "text"),
                edge("in", "text", "branch", "text"),
                edge("check", "matched", "branch", "condition"),
                edge("branch", "true", "strip", "text"),
                edge("strip", "text", "merge", "first"),
                edge("branch", "false", "reply", "text"),
                edge("reply", "text", "merge", "second"),
                edge("merge", "text", "out", "text")
            )
        )
    }
}
