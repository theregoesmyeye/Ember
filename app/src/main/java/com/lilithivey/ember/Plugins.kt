package com.lilithivey.ember

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * User-defined HTTP tools. The user writes them, the user owns the
 * consequences; Ember just refuses localhost/LAN and caps the reply.
 * Online-gated like every other network tool. Stored locally only.
 */
data class PluginTool(
    val name: String,
    val description: String,
    val urlTemplate: String,
    val method: String = "GET",
    val headers: String = "",
    val enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name).put("description", description)
        .put("url", urlTemplate).put("method", method)
        .put("headers", headers).put("enabled", enabled)

    companion object {
        fun fromJson(o: JSONObject): PluginTool? {
            val name = o.optString("name").trim().lowercase()
            // Tool names are identifiers the model emits; keep them
            // boring so the parser stays bored too.
            if (!Regex("[a-z][a-z0-9_]{1,30}").matches(name)) return null
            val url = o.optString("url").trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) return null
            return PluginTool(
                name = name,
                description = o.optString("description").take(200),
                urlTemplate = url,
                method = if (o.optString("method").uppercase() == "POST") "POST" else "GET",
                headers = o.optString("headers").take(2000),
                enabled = o.optBoolean("enabled", true)
            )
        }
    }
}

class PluginStore(context: Context) {
    private val prefs = context.getSharedPreferences("plugins", Context.MODE_PRIVATE)

    fun list(): List<PluginTool> {
        val arr = runCatching { JSONArray(prefs.getString("list", "[]")) }
            .getOrDefault(JSONArray())
        return (0 until arr.length()).mapNotNull {
            arr.optJSONObject(it)?.let { o -> PluginTool.fromJson(o) }
        }
    }

    fun enabled(): List<PluginTool> = list().filter { it.enabled }
    fun find(name: String): PluginTool? = enabled().firstOrNull { it.name == name }

    fun save(plugins: List<PluginTool>) {
        val arr = JSONArray()
        plugins.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("list", arr.toString()).apply()
    }

    fun upsert(plugin: PluginTool) {
        save(list().filter { it.name != plugin.name } + plugin)
    }

    fun delete(name: String) = save(list().filter { it.name != name })

    fun exportJson(): String {
        val arr = JSONArray()
        list().forEach { arr.put(it.toJson()) }
        return arr.toString(2)
    }

    /** Import replaces nothing silently: returns count added/updated. */
    fun importJson(text: String): Int {
        val arr = JSONArray(text.trim())
        var count = 0
        val current = list().toMutableList()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i)?.let { PluginTool.fromJson(it) } ?: continue
            current.removeAll { it.name == p.name }
            current.add(p); count++
        }
        require(count > 0) { "No valid plugin tools in that JSON" }
        save(current)
        return count
    }
}

object PluginRunner {
    /** Same SSRF guard as web_fetch. User-defined does not mean
     *  model-defined; the model picks the input, so LAN stays off. */
    fun requirePublicHost(url: String) {
        val host = URL(url).host.lowercase()
        require(host != "localhost" && !host.endsWith(".local") &&
            !Regex("^(127\\.|10\\.|192\\.168\\.|172\\.(1[6-9]|2\\d|3[01])\\.|0\\.|\\[?::1)")
                .containsMatchIn(host)) {
            "Refusing local/private address: $host"
        }
    }

    fun run(plugin: PluginTool, input: String): String {
        val encoded = URLEncoder.encode(input, "UTF-8")
        val url = plugin.urlTemplate.replace("{input}", encoded)
        requirePublicHost(url)
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.instanceFollowRedirects = true
        conn.requestMethod = plugin.method
        conn.setRequestProperty("User-Agent", "Ember/2.0 plugin/${plugin.name}")
        plugin.headers.lines().forEach { line ->
            val idx = line.indexOf(':')
            if (idx > 0) conn.setRequestProperty(
                line.substring(0, idx).trim(), line.substring(idx + 1).trim()
            )
        }
        if (plugin.method == "POST") {
            conn.doOutput = true
            if (conn.getRequestProperty("Content-Type") == null)
                conn.setRequestProperty("Content-Type", "application/json")
            val body = JSONObject().put("input", input).toString()
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { r ->
            val sb = StringBuilder(); val buf = CharArray(8192)
            while (sb.length < 64_000) {
                val n = r.read(buf); if (n < 0) break; sb.append(buf, 0, n)
            }
            sb.toString()
        } ?: ""
        require(code in 200..299) { "Plugin ${plugin.name} HTTP $code: ${text.take(300)}" }
        return text.take(6000).ifBlank { "(empty response)" }
    }
}
