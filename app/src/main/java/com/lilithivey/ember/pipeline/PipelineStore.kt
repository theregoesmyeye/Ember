package com.lilithivey.ember.pipeline

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object PipelineJson {
    fun encode(pipeline: Pipeline): String {
        fun endpoint(p: Endpoint) = JSONObject().put("node", p.node).put("port", p.port)
        val nodes = JSONArray()
        pipeline.nodes.forEach {
            nodes.put(JSONObject().put("id", it.id).put("kind", it.kind.name).put("title", it.title)
                .put("x", it.x.toDouble()).put("y", it.y.toDouble()).put("argument", it.argument))
        }
        val edges = JSONArray()
        pipeline.edges.forEach {
            edges.put(JSONObject().put("from", endpoint(it.from)).put("to", endpoint(it.to)))
        }
        return JSONObject().put("schema", pipeline.schema).put("title", pipeline.title)
            .put("nodes", nodes).put("edges", edges).toString(2)
    }

    fun decode(text: String): Pipeline {
        require(text.length <= 256_000) { "Pipeline file is too large" }
        val obj = JSONObject(text)
        val schema = obj.getInt("schema")
        require(schema == PIPELINE_SCHEMA) { "Unsupported pipeline schema: $schema" }
        val ns = obj.getJSONArray("nodes")
        val es = obj.getJSONArray("edges")
        require(ns.length() <= MAX_PIPELINE_NODES && es.length() <= MAX_PIPELINE_NODES * 2) { "Pipeline exceeds graph limits" }
        fun endpoint(o: JSONObject) = Endpoint(o.getString("node"), o.getString("port"))
        val nodes = (0 until ns.length()).map { i ->
            val n = ns.getJSONObject(i)
            PipelineNode(n.getString("id"), NodeKind.valueOf(n.getString("kind")), n.getString("title"),
                n.getDouble("x").toFloat(), n.getDouble("y").toFloat(), n.optString("argument"))
        }
        require(nodes.all { it.x.isFinite() && it.y.isFinite() && kotlin.math.abs(it.x) <= 100_000 && kotlin.math.abs(it.y) <= 100_000 }) {
            "Invalid canvas coordinates"
        }
        require(nodes.map { it.id }.distinct().size == nodes.size) { "Duplicate node IDs" }
        val edges = (0 until es.length()).map { i ->
            val e = es.getJSONObject(i)
            PipelineEdge(endpoint(e.getJSONObject("from")), endpoint(e.getJSONObject("to")))
        }
        // Invalid wiring may be a work in progress. Let the validator be the bearer of bad news.
        return Pipeline(obj.getString("title"), nodes, edges, schema)
    }
}

class PipelineStore(context: Context) {
    private val file = AtomicFile(File(File(context.filesDir, "pipelines").apply { mkdirs() }, "draft.json"))
    fun save(pipeline: Pipeline) {
        val bytes = PipelineJson.encode(pipeline).toByteArray(Charsets.UTF_8)
        require(bytes.size <= 256_000) { "Pipeline file is too large" }
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (t: Throwable) {
            file.failWrite(stream)
            throw t
        }
    }
    fun load(): Pipeline = PipelineJson.decode(file.readFully().toString(Charsets.UTF_8))
}
