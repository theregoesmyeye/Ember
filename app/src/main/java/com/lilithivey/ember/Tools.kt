package com.lilithivey.ember

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ToolCall(val name: String, val args: JSONObject)
data class ToolResult(val name: String, val ok: Boolean, val output: String, val blockedOffline: Boolean = false)

object ToolProtocol {
    val ONLINE_TOOLS = setOf("web_search", "web_fetch", "weather")
    val OFFLINE_TOOLS = setOf(
        "note_add", "note_list", "memory_search", "memory_add",
        "reminder_set", "file_list", "file_read", "device_info", "calculate", "datetime"
    )

    fun instructions(online: Boolean): String = """
        TOOLS: When you need a tool, reply with ONLY a fenced block like:
        ```tool
        {"tool": "note_add", "args": {"title": "x", "body": "y"}}
        ```
        One tool per reply. You will get the result back, then answer normally.
        NEVER claim you searched, checked, or did anything until you have emitted the tool block and received its result. No result yet = not done yet. Saying "done the search" without the block is lying.
        Offline tools (always available): note_add(title,body), note_list(), memory_search(query), memory_add(text), reminder_set(text, minutes_from_now), file_list(), file_read(path), device_info(), calculate(expression), datetime().
        Online tools: web_search(query), web_fetch(url), weather(city).
        CONNECTIVITY: You are currently ${if (online) "ONLINE. Online tools will work." else "OFFLINE. Online tools are BLOCKED by the app and will fail. Do not claim to browse, search, or check anything live. Say plainly that you're offline and offer what you can do locally."}
    """.trimIndent()

    fun parse(text: String): ToolCall? {
        val known = ONLINE_TOOLS + OFFLINE_TOOLS
        // Format 1: the JSON block we actually asked for.
        Regex("\\{.*?\\}", RegexOption.DOT_MATCHES_ALL).find(text)?.let { m ->
            runCatching {
                val obj = JSONObject(m.value)
                val name = obj.optString("tool")
                if (name in known) {
                    return ToolCall(name, obj.optJSONObject("args") ?: JSONObject())
                }
            }
        }
        // Format 2: what E2B actually emits when it feels creative —
        // web_search(query="flat metal chastity cage cheap")
        // Accept it. Arguing with a 2B model about syntax is a losing hobby.
        val call = Regex("([a-z_]+)\\s*\\((.*)\\)", RegexOption.DOT_MATCHES_ALL).find(text)
            ?: return null
        val name = call.groupValues[1]
        if (name !in known) return null
        val args = JSONObject()
        val argText = call.groupValues[2]
        Regex("""(\w+)\s*=\s*"([^"]*)"""").findAll(argText).forEach {
            args.put(it.groupValues[1], it.groupValues[2])
        }
        Regex("""(\w+)\s*=\s*'([^']*)'""").findAll(argText).forEach {
            if (!args.has(it.groupValues[1])) args.put(it.groupValues[1], it.groupValues[2])
        }
        Regex("""(\w+)\s*=\s*(-?\d+(?:\.\d+)?)""").findAll(argText).forEach {
            if (!args.has(it.groupValues[1])) {
                val v = it.groupValues[2]
                if (v.contains('.')) args.put(it.groupValues[1], v.toDouble())
                else args.put(it.groupValues[1], v.toLong())
            }
        }
        // Bare positional string: web_search("query")
        if (args.length() == 0) {
            Regex(""""([^"]+)"""").find(argText)?.let { m ->
                val key = when (name) {
                    "web_search", "memory_search" -> "query"
                    "web_fetch" -> "url"
                    "weather" -> "city"
                    "calculate" -> "expression"
                    "file_read" -> "path"
                    "memory_add", "reminder_set" -> "text"
                    else -> "query"
                }
                args.put(key, m.groupValues[1])
            }
        }
        return ToolCall(name, args)
    }
}

class Tools(
    private val context: Context,
    private val workspace: WorkspaceStore,
    private val persona: PersonaStore,
    private val connectivity: Connectivity
) {
    suspend fun execute(call: ToolCall): ToolResult {
        // The gate. Not a suggestion, not a vibe — a gate.
        if (call.name in ToolProtocol.ONLINE_TOOLS && !connectivity.currentlyOnline()) {
            return ToolResult(
                call.name, ok = false, blockedOffline = true,
                output = "BLOCKED: ${call.name} needs internet and the phone is offline. Tell Amy plainly; offer an offline alternative."
            )
        }
        return runCatching {
            when (call.name) {
                "note_add" -> "Saved note ${workspace.addNote(call.args.optString("title", "Note"), call.args.optString("body"))}"
                "note_list" -> workspace.listNotes().joinToString("\n") { it.name }.ifBlank { "No notes yet." }
                "memory_search" -> workspace.searchMemory(call.args.optString("query"), persona)
                    .joinToString("\n").ifBlank { "No memory hits." }
                "memory_add" -> { persona.appendMemory(call.args.optString("text")); "Remembered." }
                "reminder_set" -> setReminder(call.args.optString("text"), call.args.optLong("minutes_from_now", 60))
                "file_list" -> workspace.listFiles().joinToString("\n") {
                    it.path.removePrefix(workspace.dir.path + "/")
                }.ifBlank { "Workspace is empty." }
                "file_read" -> workspace.readFile(call.args.optString("path"))
                "device_info" -> deviceInfo()
                "calculate" -> calculate(call.args.optString("expression")).toString()
                "datetime" -> SimpleDateFormat("EEEE, MMMM d, yyyy h:mm a z", Locale.US).format(Date())
                "web_search" -> webSearch(call.args.optString("query"))
                "web_fetch" -> webFetch(call.args.optString("url"))
                "weather" -> weather(call.args.optString("city", "High Point"))
                else -> error("Unknown tool: ${call.name}")
            }
        }.fold(
            onSuccess = { ToolResult(call.name, true, it.take(6000)) },
            onFailure = { ToolResult(call.name, false, "Tool failed: ${it.message}") }
        )
    }

    private fun deviceInfo(): String {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.let {
            val l = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val s = it.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (l >= 0) "${l * 100 / s}%" else "unknown"
        } ?: "unknown"
        return "Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, battery $level, online=${connectivity.currentlyOnline()}"
    }

    /** Tiny arithmetic evaluator. The model is bad at math; this isn't.
     *  Inner class because Kotlin local functions can't forward-reference
     *  each other, and this parser is nothing but mutual recursion. */
    private class CalcParser(private val tokens: List<String>) {
        private var pos = 0
        private fun peek(): String? = tokens.getOrNull(pos)
        fun parseExpr(): Double {
            var v = parseTerm()
            while (peek() == "+" || peek() == "-") {
                val op = tokens[pos++]
                val rhs = parseTerm()
                v = if (op == "+") v + rhs else v - rhs
            }
            return v
        }
        private fun parseTerm(): Double {
            var v = parseFactor()
            while (peek() == "*" || peek() == "/") {
                val op = tokens[pos++]
                val rhs = parseFactor()
                v = if (op == "*") v * rhs else v / rhs
            }
            return v
        }
        private fun parseFactor(): Double = when (val t = tokens.getOrNull(pos++)) {
            "(" -> { val v = parseExpr(); pos++; v } // skip ')'
            "-" -> -parseFactor()
            null -> error("Bad expression")
            else -> t.toDouble()
        }
    }

    private fun calculate(expr: String): Double {
        val tokens = Regex("\\d+\\.?\\d*|[+\\-*/()]").findAll(expr).map { it.value }.toList()
        return CalcParser(tokens).parseExpr()
    }

    private fun setReminder(text: String, minutes: Long): String {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, ReminderReceiver::class.java).putExtra("text", text)
        val pi = PendingIntent.getBroadcast(
            context, text.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val at = System.currentTimeMillis() + minutes * 60_000
        // Inexact on purpose: exact-alarm permission is a whole saga and a
        // reminder that's 2 minutes late beats one that never fires.
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        return "Reminder set for ${SimpleDateFormat("h:mm a", Locale.US).format(Date(at))}: $text"
    }

    private suspend fun httpGet(url: String): String = withContext(Dispatchers.IO) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android) Ember/1.0")
        conn.inputStream.bufferedReader().use { it.readText() }
    }

    private suspend fun webSearch(query: String): String {
        // DuckDuckGo HTML endpoint: no key, no account, no subscription.
        // Amy's three favorite features.
        val html = httpGet("https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(query, "UTF-8"))
        val results = Regex(
            """<a[^>]*class="result__a"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""",
            RegexOption.DOT_MATCHES_ALL
        ).findAll(html).take(8).map { m ->
            val title = stripTags(m.groupValues[2])
            val href = m.groupValues[1].replace("&amp;", "&")
            "- $title\n  $href"
        }.toList()
        return if (results.isEmpty()) "No results parsed (DDG may have changed its HTML again)."
        else results.joinToString("\n")
    }

    private suspend fun webFetch(url: String): String {
        require(url.startsWith("http://") || url.startsWith("https://")) { "URL must start with http(s)://" }
        return stripTags(httpGet(url)).replace(Regex("\\s+"), " ").trim().take(6000)
    }

    private suspend fun weather(city: String): String {
        // Open-Meteo: free, no key. Geocode then forecast.
        val geo = JSONObject(httpGet(
            "https://geocoding-api.open-meteo.com/v1/search?name=" +
                URLEncoder.encode(city, "UTF-8") + "&count=1"
        ))
        val place = geo.optJSONArray("results")?.optJSONObject(0)
            ?: return "Couldn't find '$city'."
        val lat = place.getDouble("latitude"); val lon = place.getDouble("longitude")
        val name = place.optString("name", city)
        val fc = JSONObject(httpGet(
            "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                "&current=temperature_2m,weather_code,wind_speed_10m" +
                "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                "&temperature_unit=fahrenheit&wind_speed_unit=mph&timezone=auto&forecast_days=3"
        ))
        val cur = fc.getJSONObject("current")
        val daily = fc.getJSONObject("daily")
        val sb = StringBuilder("$name: ${cur.getDouble("temperature_2m")}°F now, wind ${cur.getDouble("wind_speed_10m")} mph.")
        for (i in 0 until daily.getJSONArray("time").length()) {
            sb.append("\n${daily.getJSONArray("time").getString(i)}: " +
                "${daily.getJSONArray("temperature_2m_min").getDouble(i)}–${daily.getJSONArray("temperature_2m_max").getDouble(i)}°F, " +
                "precip ${daily.getJSONArray("precipitation_probability_max").optInt(i)}%")
        }
        return sb.toString()
    }

    private fun stripTags(html: String): String = html
        .replace(Regex("(?is)<script.*?</script>"), " ")
        .replace(Regex("(?is)<style.*?</style>"), " ")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#x27;", "'").replace("&nbsp;", " ")
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra("text") ?: "Reminder"
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("reminders", "Reminders", NotificationManager.IMPORTANCE_HIGH)
        )
        val notification = NotificationCompat.Builder(context, "reminders")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Ember reminder")
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        nm.notify(text.hashCode(), notification)
    }
}
