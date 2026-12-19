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
data class ToolResult(val name: String, val ok: Boolean, val output: String, val blockedOffline: Boolean = false, val needsPermission: String? = null)

object ToolProtocol {
    val ONLINE_TOOLS = setOf("web_search", "web_fetch", "weather")
    val OFFLINE_TOOLS = setOf(
        "note_add", "note_list", "memory_search", "memory_add",
        "reminder_set", "file_list", "file_read", "device_info", "calculate", "datetime",
        "copy_to_clipboard", "read_clipboard", "calendar_events", "contact_lookup",
        "notifications_summary", "doc_search"
    )
    // Plugin tools are user-defined; the registry is refreshed whenever
    // the prompt is built so the parser knows their names too.
    @Volatile var pluginNames: Set<String> = emptySet()

    fun instructions(online: Boolean, plugins: List<PluginTool> = emptyList()): String {
        pluginNames = plugins.map { it.name }.toSet()
        val pluginLine = if (plugins.isEmpty()) "" else
            "\nUser plugin tools (online): " + plugins.joinToString(" ") {
                "${it.name}(input) — ${it.description}"
            }
        return """
        TOOLS: need one? Reply ONLY:
        ```tool
        {"tool":"note_add","args":{"title":"x","body":"y"}}
        ```
        One per reply; result comes back, then answer. NEVER claim you searched/checked/did anything before the tool result exists. No result = not done.
        Offline: note_add(title,body) note_list() memory_search(query) memory_add(text) reminder_set(text,minutes_from_now) file_list() file_read(path) device_info() calculate(expression) datetime() copy_to_clipboard(text) read_clipboard() calendar_events(days) contact_lookup(name) notifications_summary() doc_search(query).
        Online: web_search(query) web_fetch(url) weather(city). weather with no city uses the user's saved location.$pluginLine
        CONNECTIVITY: ${if (online) "ONLINE, online tools work." else "OFFLINE. Online tools are BLOCKED and will fail. Say so plainly, offer local alternatives. Never claim to browse."}
        """.trimIndent()
    }

    fun parse(text: String): ToolCall? {
        val known = ONLINE_TOOLS + OFFLINE_TOOLS + pluginNames
        val trimmed = text.trim()
        // Format 1: JSON, fenced or bare. The fence anchor makes the
        // non-greedy match backtrack to the OUTER brace; v1.6 matched the
        // first inner } and every tool with args silently died.
        val jsonText = Regex("```tool\\s*(\\{.*\\})\\s*```", RegexOption.DOT_MATCHES_ALL)
            .find(trimmed)?.groupValues?.get(1)
            ?: trimmed.takeIf { it.startsWith("{") && it.endsWith("}") }
        if (jsonText != null) {
            runCatching {
                val obj = JSONObject(jsonText)
                val name = obj.optString("tool")
                if (name in known) return ToolCall(name, obj.optJSONObject("args") ?: JSONObject())
            }
        }
        // Format 2: function-call syntax E2B actually emits. ONLY when the
        // reply is (mostly) just the call — v1.6 executed tool names
        // mentioned in prose, which is how explanations become actions.
        val callText = Regex("```tool\\s*(.*?)\\s*```", RegexOption.DOT_MATCHES_ALL)
            .find(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed
        val call = Regex("^([a-z_]+)\\s*\\((.*)\\)\\s*$", RegexOption.DOT_MATCHES_ALL)
            .find(callText) ?: return null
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
        if (args.length() == 0) {
            Regex("\"([^\"]+)\"").find(argText)?.let { m ->
                val key = when (name) {
                    "web_search", "memory_search", "doc_search" -> "query"
                    "contact_lookup" -> "name"
                    "copy_to_clipboard" -> "text"
                    "web_fetch" -> "url"
                    "weather" -> "city"
                    "calculate" -> "expression"
                    "file_read" -> "path"
                    "memory_add", "reminder_set" -> "text"
                    else -> "input"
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
    private val connectivity: Connectivity,
    private val profile: ProfileStore,
    private val plugins: PluginStore = PluginStore(context),
    private val documents: DocumentStore = DocumentStore(context)
) {
    // Set by the VM when a document is attached to the chat.
    @Volatile var attachedDocument: EmberDocument? = null
    suspend fun execute(call: ToolCall): ToolResult = withContext(Dispatchers.IO) { executeIo(call) }

    private suspend fun executeIo(call: ToolCall): ToolResult {
        // Plugin tools are online tools wearing a name tag.
        val plugin = plugins.find(call.name)
        // The gate. Not a suggestion, not a vibe — a gate.
        if ((call.name in ToolProtocol.ONLINE_TOOLS || plugin != null) &&
            !connectivity.currentlyOnline()) {
            return ToolResult(
                call.name, ok = false, blockedOffline = true,
                output = "BLOCKED: ${call.name} needs internet and the phone is offline. Tell the user plainly; offer an offline alternative."
            )
        }
        // Lazy permissions: asked only when the feature is first used,
        // with an explanation dialog before the system prompt. The VM
        // turns needsPermission into that dialog; denial is graceful.
        val permissionFor = mapOf(
            "calendar_events" to android.Manifest.permission.READ_CALENDAR,
            "contact_lookup" to android.Manifest.permission.READ_CONTACTS
        )
        permissionFor[call.name]?.let { perm ->
            if (!DeviceTools.hasPermission(context, perm)) {
                return ToolResult(
                    call.name, ok = false,
                    output = "PERMISSION_NEEDED: Ember doesn't have access yet. " +
                        "The user will be asked; tell them why in one sentence.",
                    needsPermission = perm
                )
            }
        }
        return runCatching {
            when {
                plugin != null -> PluginRunner.run(
                    plugin, call.args.optString("input").ifBlank { call.args.optString("query") }
                )
                else -> when (call.name) {
                "note_add" -> "Saved note ${workspace.addNote(call.args.optString("title", "Note"), call.args.optString("body"))}"
                "note_list" -> workspace.listNotes().joinToString("\n") { it.name }.ifBlank { "No notes yet." }
                "memory_search" -> workspace.searchMemory(call.args.optString("query"), persona)
                    .joinToString("\n").ifBlank { "No memory hits." }
                "memory_add" -> { val tx = call.args.optString("text").trim(); require(tx.isNotBlank()) { "Nothing to remember" }; persona.appendMemory(tx); "Remembered." }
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
                "weather" -> weather(call.args.optString("city"))
                "copy_to_clipboard" -> withContext(Dispatchers.Main) {
                    DeviceTools.copyToClipboard(context, call.args.optString("text"))
                }
                "read_clipboard" -> withContext(Dispatchers.Main) {
                    DeviceTools.readClipboard(context)
                }
                "calendar_events" -> DeviceTools.calendarEvents(
                    context, call.args.optInt("days", 7)
                )
                "contact_lookup" -> DeviceTools.contactLookup(
                    context, call.args.optString("name").ifBlank { call.args.optString("query") }
                )
                "notifications_summary" -> NotificationStore.recent(context)
                "doc_search" -> {
                    val doc = attachedDocument
                        ?: return@runCatching "No document attached. Tell the user to tap the attach button and pick a file first."
                    documents.contextFor(doc, call.args.optString("query"))
                }
                else -> error("Unknown tool: ${call.name}")
                }
            }
        }.fold(
            onSuccess = { ToolResult(call.name, true, it.take(6000)) },
            onFailure = {
                if (it is kotlinx.coroutines.CancellationException) throw it
                ToolResult(call.name, false, "Tool failed: ${it.message}")
            }
        )
    }

    private fun deviceInfo(): String {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.let {
            val l = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val s = it.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (l >= 0 && s > 0) "${l * 100 / s}%" else "unknown"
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
                v = if (op == "*") v * rhs else { require(rhs != 0.0) { "Division by zero" }; v / rhs }
            }
            return v
        }
        private fun parseFactor(): Double {
            val base = when (val t = tokens.getOrNull(pos++)) {
                "(" -> { val v = parseExpr(); require(peek() == ")") { "Unbalanced parens" }; pos++; v }
                "-" -> -parseFactor()
                "+" -> parseFactor()
                null -> error("Bad expression")
                else -> t.toDoubleOrNull() ?: error("Bad token: $t")
            }
            // ^ exists. 2^10 is 1024, not 2. v1.6 disagreed, silently.
            return if (peek() == "^") { pos++; Math.pow(base, parseFactor()) } else base
        }
        fun atEnd(): Boolean = pos >= tokens.size
    }

    private fun calculate(expr: String): Double {
        val cleaned = expr.trim()
        require(cleaned.isNotEmpty()) { "Empty expression" }
        val tokens = Regex("\\d+\\.?\\d*|\\.\\d+|[+\\-*/()^]").findAll(cleaned).map { it.value }.toList()
        // Trailing garbage is an error, not a rounding suggestion.
        require(tokens.joinToString("") == cleaned.replace(" ", "")) { "Unrecognized characters in: $expr" }
        val parser = CalcParser(tokens)
        val v = parser.parseExpr()
        require(parser.atEnd()) { "Trailing garbage in: $expr" }
        require(v.isFinite()) { "Result is not finite" }
        return v
    }

    private fun setReminder(text: String, minutes: Long): String {
        require(text.isNotBlank()) { "Reminder text is blank" }
        require(minutes in 1..(60L * 24 * 365)) { "Minutes must be 1..525600, got $minutes" }
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) error("Reminder NOT set: notification permission is denied, it would never show.")
        val at = System.currentTimeMillis() + minutes * 60_000
        // Unique id per reminder. hashCode(text) meant two "call mom"
        // reminders ate each other. Persisted so reboot isn't amnesia.
        val id = ((System.currentTimeMillis() % 1_000_000_000L) * 1000 + (0..999).random()).toInt()
        ReminderStore.add(context, id, at, text)
        scheduleReminder(context, id, at, text)
        return "Reminder set for ${SimpleDateFormat("h:mm a", Locale.US).format(Date(at))}: $text"
    }

    private suspend fun httpGet(url: String): String = withContext(Dispatchers.IO) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android) Ember/1.7")
        val code = conn.responseCode
        require(code in 200..299) { "HTTP $code for $url" }
        // Capped streamed read. Whole-page readText is how a 40 MB page
        // becomes a very brief, very final memory spike.
        conn.inputStream.bufferedReader().use { r ->
            val sb = StringBuilder()
            val buf = CharArray(8192)
            while (sb.length < 512_000) {
                val n = r.read(buf)
                if (n < 0) break
                sb.append(buf, 0, n)
            }
            sb.toString()
        }
    }

    private suspend fun webSearch(query: String): String {
        // DuckDuckGo HTML endpoint: no key, no account, no subscription.
        // No key, no account: the whole point.
        val html = httpGet("https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(query, "UTF-8"))
        val results = Regex(
            """<a[^>]*class="result__a"[^>]*href="([^"]+)"[^>]*>(.*?)</a>""",
            RegexOption.DOT_MATCHES_ALL
        ).findAll(html).take(8).map { m ->
            val title = stripTags(m.groupValues[2])
            var href = m.groupValues[1].replace("&amp;", "&")
            // DDG wraps results in a redirect; unwrap uddg= to the real URL.
            Regex("[?&]uddg=([^&]+)").find(href)?.let {
                href = java.net.URLDecoder.decode(it.groupValues[1], "UTF-8")
            }
            "- $title\n  $href"
        }.toList()
        return if (results.isEmpty()) "No results parsed (DDG may have changed its HTML again)."
        else results.joinToString("\n")
    }

    private suspend fun webFetch(url: String): String {
        require(url.startsWith("http://") || url.startsWith("https://")) { "URL must start with http(s)://" }
        // The model does not get to poke localhost/LAN. Personal phone,
        // still no.
        PluginRunner.requirePublicHost(url)
        return stripTags(httpGet(url)).replace(Regex("\\s+"), " ").trim().take(6000)
    }

    /** City name to coordinates via Open-Meteo geocoding. Onboarding
     *  uses this once and stores the result; weather reuses it. */
    suspend fun geocode(city: String): Triple<String, Double, Double>? {
        if (city.isBlank()) return null
        val geo = JSONObject(httpGet(
            "https://geocoding-api.open-meteo.com/v1/search?name=" +
                URLEncoder.encode(city, "UTF-8") + "&count=1"
        ))
        val place = geo.optJSONArray("results")?.optJSONObject(0) ?: return null
        val label = listOf(place.optString("name"), place.optString("admin1"),
            place.optString("country")).filter { it.isNotBlank() }.joinToString(", ")
        return Triple(label.ifBlank { city }, place.getDouble("latitude"),
            place.getDouble("longitude"))
    }

    private suspend fun weather(cityArg: String): String {
        // Open-Meteo: free, no key. No hardcoded hometown: explicit
        // city wins, then the onboarding location, then honesty.
        val city = cityArg.trim()
        val resolved: Triple<String, Double, Double> = when {
            city.isNotBlank() -> geocode(city) ?: return "Couldn't find '$city'."
            profile.weatherLat != null && profile.weatherLon != null ->
                Triple(profile.weatherLabel.ifBlank { profile.weatherCity },
                    profile.weatherLat!!, profile.weatherLon!!)
            profile.weatherCity.isNotBlank() ->
                geocode(profile.weatherCity)
                    ?: return "Couldn't find '${profile.weatherCity}'."
            else -> return "No weather location set. Ask the user which city, " +
                "or tell them to set one in Settings (Run setup again)."
        }
        val (name, lat, lon) = resolved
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
                "precip ${daily.getJSONArray("precipitation_probability_max").let { a -> if (a.isNull(i)) "?" else a.optInt(i).toString() }}%")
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

/** Persisted reminders, because reboot shouldn't be a memory wipe. */
object ReminderStore {
    private fun prefs(c: Context) = c.getSharedPreferences("reminders", Context.MODE_PRIVATE)
    fun add(c: Context, id: Int, at: Long, text: String) {
        val arr = org.json.JSONArray(prefs(c).getString("list", "[]"))
        arr.put(JSONObject().put("id", id).put("at", at).put("text", text))
        prefs(c).edit().putString("list", arr.toString()).commit()
    }
    fun remove(c: Context, id: Int) {
        val arr = org.json.JSONArray(prefs(c).getString("list", "[]"))
        val out = org.json.JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optInt("id") != id) out.put(o)
        }
        prefs(c).edit().putString("list", out.toString()).apply()
    }
    fun all(c: Context): List<Triple<Int, Long, String>> {
        val arr = org.json.JSONArray(prefs(c).getString("list", "[]"))
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { Triple(it.optInt("id"), it.optLong("at"), it.optString("text")) }
        }
    }
}

fun scheduleReminder(context: Context, id: Int, at: Long, text: String) {
    val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    val intent = Intent(context, ReminderReceiver::class.java)
        .putExtra("text", text).putExtra("id", id)
    val pi = PendingIntent.getBroadcast(
        context, id, intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    // Inexact on purpose: exact-alarm permission is a whole saga and a
    // reminder that's 2 minutes late beats one that never fires.
    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra("text") ?: "Reminder"
        val id = intent.getIntExtra("id", text.hashCode())
        ReminderStore.remove(context, id)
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
        nm.notify(id, notification)
    }
}

/** Re-arm future reminders after reboot; drop the expired ones quietly. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val now = System.currentTimeMillis()
        ReminderStore.all(context).forEach { (id, at, text) ->
            if (at > now) scheduleReminder(context, id, at, text)
            else ReminderStore.remove(context, id)
        }
    }
}
