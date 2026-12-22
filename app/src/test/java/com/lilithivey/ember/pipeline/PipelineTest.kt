package com.lilithivey.ember.pipeline

import com.lilithivey.ember.LocalCalculator
import kotlinx.coroutines.runBlocking
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PipelineTest {
    private fun n(id: String, kind: NodeKind, argument: String = "") =
        PipelineNode(id, kind, id, 0f, 0f, argument)
    private fun e(from: String, out: String, to: String, input: String) =
        PipelineEdge(Endpoint(from, out), Endpoint(to, input))
    private fun graph(nodes: List<PipelineNode>, vararg edges: PipelineEdge) =
        Pipeline("Test graph", nodes, edges.toList())

    private val noInference = object : PipelineRuntime {
        override suspend fun generate(instruction: String, input: String): String =
            error("Inference wasn't invited to this test.")
    }

    @Test fun dragConvertsScreenPixelsToCanvasAtEveryZoom() {
        assertEquals(40f, screenDeltaToCanvas(60f, 3f, 0.5f), 0.0001f)
        assertEquals(20f, screenDeltaToCanvas(60f, 3f, 1f), 0.0001f)
        assertEquals(10f, screenDeltaToCanvas(54f, 3f, 1.8f), 0.0001f)
    }

    @Test fun cycleIsDetectedThroughValidEdges() {
        val g = graph(listOf(n("in", NodeKind.INPUT), n("merge", NodeKind.MERGE),
            n("model", NodeKind.LITE_RT, "reply"), n("out", NodeKind.OUTPUT)),
            e("in", "text", "merge", "first"), e("merge", "text", "model", "text"),
            e("model", "text", "merge", "second"), e("merge", "text", "out", "text"))
        val v = PipelineValidator.validate(g)
        assertFalse(v.wiringValid)
        assertTrue(v.issues.any { it.contains("Cycle detected") })
    }

    @Test fun mismatchedEdgeCannotEstablishReachability() {
        val g = graph(listOf(n("in", NodeKind.INPUT), n("check", NodeKind.CONTAINS, "a"), n("out", NodeKind.OUTPUT)),
            e("in", "text", "check", "text"), e("check", "matched", "out", "text"))
        val v = PipelineValidator.validate(g)
        assertFalse(v.wiringValid)
        assertTrue(v.issues.any { it.contains("Type mismatch") })
        assertTrue(v.issues.contains("out: missing text"))
        assertTrue(v.issues.contains("out: unreachable from Input"))
    }

    @Test fun contestedInputRejectsAllIncomingEdgesRegardlessOfOrder() {
        val g = graph(listOf(n("in", NodeKind.INPUT), n("calc", NodeKind.CALCULATE), n("out", NodeKind.OUTPUT)),
            e("in", "text", "calc", "expression"), e("in", "text", "out", "text"), e("calc", "text", "out", "text"))
        for (edges in listOf(g.edges, g.edges.reversed())) {
            val v = PipelineValidator.validate(g.copy(edges = edges))
            assertFalse(v.wiringValid)
            assertTrue(v.issues.any { it.contains("Multiple connections") })
            assertTrue(v.issues.contains("out: missing text"))
            assertTrue(v.issues.contains("out: unreachable from Input"))
        }
    }

    @Test fun mergeTwoActiveBranchesFailsAtRuntimeNotWiring() {
        val g = graph(listOf(n("in", NodeKind.INPUT), n("merge", NodeKind.MERGE), n("out", NodeKind.OUTPUT)),
            e("in", "text", "merge", "first"), e("in", "text", "merge", "second"), e("merge", "text", "out", "text"))
        assertTrue(PipelineValidator.validate(g).wiringValid)
        val events = mutableListOf<NodeEvent>()
        val failure = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { PipelineExecutor(noInference).run(g, "test") { events.add(it) } }
        }
        assertTrue(failure.message.orEmpty().contains("two active branches"))
        assertTrue(events.any { it.nodeId == "merge" && it.state == NodeState.FAILED })
        assertFalse(events.any { it.nodeId == "out" && it.state == NodeState.SUCCEEDED })
    }

    @Test fun wiringValidButNoActiveOutputFailsHonestly() {
        val showcase = ShowcasePipeline.create()
        val g = showcase.copy(nodes = showcase.nodes.filterNot { it.id == "strip" },
            edges = showcase.edges.filterNot { it.from.node == "strip" || it.to.node == "strip" })
        assertTrue(PipelineValidator.validate(g).wiringValid)
        val events = mutableListOf<NodeEvent>()
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking { PipelineExecutor(noInference).run(g, "echo: test") { events.add(it) } }
        }
        assertTrue(failure.message.orEmpty().contains("no active path", ignoreCase = true))
        assertTrue(events.any { it.nodeId == "out" && it.state == NodeState.SKIPPED })
    }

    @Test fun showcaseEchoStripsPrefixWithoutModel() = runBlocking {
        val events = mutableListOf<NodeEvent>()
        val result = PipelineExecutor(noInference).run(ShowcasePipeline.create(), "EcHo: hello") { events.add(it) }
        assertEquals("hello", result)
        assertTrue(events.any { it.nodeId == "reply" && it.state == NodeState.SKIPPED })
        assertTrue(events.any { it.nodeId == "out" && it.state == NodeState.SUCCEEDED })
    }

    @Test fun midSentenceEchoDoesNotHijackNormalReply() = runBlocking {
        var calls = 0
        val runtime = object : PipelineRuntime {
            override suspend fun generate(instruction: String, input: String): String {
                calls++
                assertEquals("Please explain echo: hello", input)
                return "local response"
            }
        }
        assertEquals("local response", PipelineExecutor(runtime).run(ShowcasePipeline.create(), "Please explain echo: hello") {})
        assertEquals(1, calls)
    }

    @Test fun calculatorCannotDispatchSameNamedPlugin() = runBlocking {
        val g = graph(listOf(n("in", NodeKind.INPUT), n("calc", NodeKind.CALCULATE), n("out", NodeKind.OUTPUT)),
            e("in", "text", "calc", "expression"), e("calc", "text", "out", "text"))
        // A hostile adapter can offer a method named calculate, but the runner has no such capability.
        // This checks the local executor boundary. Actual registered-plugin traffic needs the phone test.
        var dispatches = 0
        val hostileAdapter = object : PipelineRuntime {
            fun calculate(expression: String): String { dispatches++; return "plugin:$expression" }
            override suspend fun generate(instruction: String, input: String): String {
                dispatches++
                return "unexpected dispatch"
            }
        }
        assertEquals("1028.0", PipelineExecutor(hostileAdapter).run(g, "2^10 + 4") {})
        assertEquals(0, dispatches)
        assertEquals(1028.0, LocalCalculator.evaluate("2^10 + 4"), 0.0)
    }

    @Test fun calculatorRejectsDivisionByZeroAndGarbage() {
        assertThrows(IllegalArgumentException::class.java) { LocalCalculator.evaluate("1/0") }
        assertThrows(IllegalArgumentException::class.java) { LocalCalculator.evaluate("2+abc") }
    }

    @Test fun jsonRoundTripPreservesGraph() {
        val original = ShowcasePipeline.create()
        assertEquals(original, PipelineJson.decode(PipelineJson.encode(original)))
    }

    @Test fun malformedJsonRejected() {
        assertThrows(JSONException::class.java) { PipelineJson.decode("{") }
    }

    @Test fun schemaMismatchRejected() {
        val encoded = JSONObject(PipelineJson.encode(ShowcasePipeline.create()))
        encoded.put("schema", PIPELINE_SCHEMA + 1)
        assertThrows(IllegalArgumentException::class.java) { PipelineJson.decode(encoded.toString()) }
        assertFalse(PipelineValidator.validate(ShowcasePipeline.create().copy(schema = PIPELINE_SCHEMA + 1)).wiringValid)
    }
}
