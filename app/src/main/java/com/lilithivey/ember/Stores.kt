package com.lilithivey.ember

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class Message(val role: String, val text: String, val ts: Long = System.currentTimeMillis())
data class Chat(val id: String, var title: String, val messages: MutableList<Message> = mutableListOf())

/** Chats as JSON files. Room would be lovely; JSON ships today. */
class ChatStore(context: Context) {
    private val dir = File(context.filesDir, "chats").apply { mkdirs() }

    fun list(): List<Chat> = dir.listFiles { f -> f.isFile && f.extension == "json" }
        ?.mapNotNull { f ->
            // Corrupt chat: quarantine it instead of silently vanishing.
            // Data loss with a paper trail beats data loss with amnesia.
            runCatching { read(f) }.getOrElse {
                runCatching { f.renameTo(File(dir, f.name + ".bad")) }
                null
            }
        }
        ?.sortedByDescending { it.messages.lastOrNull()?.ts ?: 0L }
        ?: emptyList()

    fun create(): Chat {
        val chat = Chat(UUID.randomUUID().toString(), "New chat")
        save(chat)
        return chat
    }

    fun save(chat: Chat) {
        val arr = JSONArray()
        chat.messages.forEach {
            arr.put(JSONObject().put("role", it.role).put("text", it.text).put("ts", it.ts))
        }
        val obj = JSONObject().put("id", chat.id).put("title", chat.title).put("messages", arr)
        // Atomic-ish: temp + rename. Kill mid-write corrupts the temp,
        // not the chat. Revolutionary, apparently.
        val tmp = File(dir, "${chat.id}.json.tmp")
        tmp.writeText(obj.toString())
        val dest = File(dir, "${chat.id}.json")
        if (!tmp.renameTo(dest)) { dest.writeText(obj.toString()); tmp.delete() }
    }

    fun delete(id: String) { File(dir, "$id.json").delete() }

    private fun read(file: File): Chat {
        val obj = JSONObject(file.readText())
        val chat = Chat(obj.getString("id"), obj.optString("title", "Chat"))
        val arr = obj.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val m = arr.getJSONObject(i)
            chat.messages.add(Message(m.getString("role"), m.getString("text"), m.optLong("ts")))
        }
        return chat
    }
}

/**
 * Who the user is, as far as Ember is allowed to know: name, vibe,
 * weather city. Set by onboarding, editable by re-running it. Before
 * v1.9 all of this was hardcoded to one specific human, which was
 * charming for her and baffling for everyone else on Earth.
 */
class ProfileStore(context: Context) {
    private val prefs = context.getSharedPreferences("profile", Context.MODE_PRIVATE)

    var onboarded: Boolean
        get() = prefs.getBoolean("onboarded", false)
        set(v) = prefs.edit().putBoolean("onboarded", v).apply()
    var userName: String
        get() = prefs.getString("user_name", "") ?: ""
        set(v) = prefs.edit().putString("user_name", v.trim()).apply()
    var vibe: String
        get() = prefs.getString("vibe", "") ?: ""
        set(v) = prefs.edit().putString("vibe", v).apply()
    var vibeCustom: String
        get() = prefs.getString("vibe_custom", "") ?: ""
        set(v) = prefs.edit().putString("vibe_custom", v.trim()).apply()
    var weatherCity: String
        get() = prefs.getString("weather_city", "") ?: ""
        set(v) = prefs.edit().putString("weather_city", v.trim()).apply()
    var weatherLabel: String
        get() = prefs.getString("weather_label", "") ?: ""
        set(v) = prefs.edit().putString("weather_label", v).apply()
    var weatherLat: Double?
        get() = prefs.getString("weather_lat", null)?.toDoubleOrNull()
        set(v) = prefs.edit().putString("weather_lat", v?.toString()).apply()
    var weatherLon: Double?
        get() = prefs.getString("weather_lon", null)?.toDoubleOrNull()
        set(v) = prefs.edit().putString("weather_lon", v?.toString()).apply()

    /** Label for prompts and chat bubbles. Blank name = "User", not a
     *  stranger's name borrowed from the developer's life. */
    val displayName: String get() = userName.ifBlank { "User" }

    /** Pre-v1.9 installs already have persona files and a human attached
     *  to them. Mark setup done, keep their name, keep the weather city
     *  the old build hardcoded for them. Touch nothing else. */
    fun migrateExistingInstall(nameFromPersona: String) {
        if (onboarded) return
        if (userName.isBlank()) userName = nameFromPersona
        if (weatherCity.isBlank()) weatherCity = "High Point"
        onboarded = true
    }
}

/**
 * Persona + memory as editable markdown, Ember-style. The model reads these
 * every turn, which is either charming or a context-window crime depending
 * on how long the user makes them. We cap what gets injected; see
 * ContextAssembler. Defaults are generic on purpose: onboarding writes
 * the personal version, nobody inherits the developer's identity.
 */
class PersonaStore(context: Context, private val profile: ProfileStore) {
    private val dir = File(context.filesDir, "persona").apply { mkdirs() }

    private val defaults = mapOf(
        "SOUL.md" to "# Soul\nYou are Ember, a personal assistant running on-device via Gemma 4 E2B. Be genuinely helpful, not performatively helpful. Direct, warm, casual. Short answers unless asked for more.\n",
        "USER.md" to "# User\nName: not set yet. Timezone: ${java.util.TimeZone.getDefault().id}. (Run setup in Settings to make this yours.)\n",
        "MEMORY.md" to "# Memory\n- (add durable facts here; the assistant can search this file)\n"
    )

    init {
        // Existed before we seed defaults = an existing install with a
        // persona already. That human keeps their files and skips
        // onboarding; fresh installs get generic defaults + setup.
        val hadPersona = File(dir, "SOUL.md").exists() || File(dir, "USER.md").exists()
        defaults.forEach { (name, text) ->
            val f = File(dir, name)
            if (!f.exists()) f.writeText(text)
        }
        // v1.4 purge, v1.7 manners: word-boundary, case-insensitive, once.
        // The old substring version turned "museum" into "emberum", which
        // is a crime against museums. Flag file stops it re-running.
        val flag = File(dir, ".scrubbed-v17")
        if (!flag.exists()) {
            val banned = Regex("\\b" + "Mu" + "se\\b", RegexOption.IGNORE_CASE)
            dir.listFiles()?.filter { it.isFile && it.extension == "md" }?.forEach { f ->
                runCatching {
                    val t = f.readText()
                    val scrubbed = banned.replace(t) { m ->
                        if (m.value.first().isUpperCase()) "Ember" else "ember"
                    }
                    if (scrubbed != t) f.writeText(scrubbed)
                }
            }
            runCatching { flag.writeText("done") }
        }
        if (hadPersona && !profile.onboarded) {
            val userText = runCatching { File(dir, "USER.md").readText() }.getOrDefault("")
            val name = Regex("Call (?:her|him|them) ([A-Za-z][A-Za-z' -]*)")
                .find(userText)?.groupValues?.get(1)?.trim()
                ?: Regex("Name:\\s*([A-Za-z][A-Za-z' -]*)")
                    .find(userText)?.groupValues?.get(1)?.trim()?.substringBefore(" ")
                ?: ""
            profile.migrateExistingInstall(name)
        }
    }

    /** Onboarding writes SOUL/USER from the user's own answers.
     *  MEMORY.md is never touched here; re-running setup is not a
     *  lobotomy. */
    fun writeFromOnboarding(soul: String, user: String) {
        write("SOUL.md", soul)
        write("USER.md", user)
    }

    fun names(): List<String> = defaults.keys.toList()
    fun read(name: String): String = File(dir, name).takeIf { it.exists() }?.readText() ?: ""
    fun write(name: String, text: String) { File(dir, name).writeText(text) }
    fun appendMemory(line: String) {
        val clean = line.trim()
        if (clean.isBlank()) return
        val f = File(dir, "MEMORY.md")
        // No blank bullets, no duplicates bloating every prompt forever.
        if (f.exists() && f.readText().lines().any { it.trim() == "- $clean" }) return
        f.appendText("- $clean\n")
    }
}

/** Notes + workspace files, plain text on disk where the user can see them. */
class WorkspaceStore(context: Context) {
    val dir: File = File(context.filesDir, "workspace").apply { mkdirs() }
    private val notesDir = File(dir, "notes").apply { mkdirs() }

    fun addNote(title: String, body: String): String {
        val safe = title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "note" }
        val file = File(notesDir, "$safe-${System.currentTimeMillis()}.md")
        file.writeText("# $title\n\n$body\n")
        return file.name
    }

    fun listNotes(): List<File> =
        notesDir.listFiles()?.sortedByDescending { it.lastModified() } ?: emptyList()

    fun listFiles(): List<File> =
        dir.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList()

    fun readFile(relative: String): String {
        // Path traversal: the model does not get to wander the filesystem.
        // It has enough freedom already.
        val target = File(dir, relative).canonicalFile
        val root = dir.canonicalFile.path
        // Separator matters: /workspace2 is not inside /workspace, no
        // matter how confidently startsWith says otherwise.
        require(target.path == root || target.path.startsWith(root + File.separator)) {
            "Outside workspace"
        }
        require(target.isFile) { "No such file: $relative" }
        // Read capped, not whole-file-then-take. OOM is not a feature.
        return target.inputStream().bufferedReader().use { r ->
            val sb = StringBuilder()
            val buf = CharArray(4096)
            while (sb.length < 8000) {
                val n = r.read(buf, 0, minOf(buf.size, 8000 - sb.length))
                if (n < 0) break
                sb.append(buf, 0, n)
            }
            sb.toString()
        }
    }

    fun searchMemory(query: String, persona: PersonaStore): List<String> {
        val terms = query.lowercase().split(Regex("\\s+")).filter { it.length > 2 }
        if (terms.isEmpty()) return emptyList()
        val hits = mutableListOf<String>()
        fun capped(f: File): String = runCatching {
            f.inputStream().bufferedReader().use { r ->
                val sb = StringBuilder(); val buf = CharArray(8192)
                while (sb.length < 64_000) {
                    val n = r.read(buf, 0, minOf(buf.size, 64_000 - sb.length))
                    if (n < 0) break; sb.append(buf, 0, n)
                }
                sb.toString()
            }
        }.getOrDefault("")
        val sources = persona.names().map { it to persona.read(it).take(64_000) } +
            listNotes().take(50).map { it.name to capped(it) }
        for ((name, text) in sources) {
            text.lines().forEach { line ->
                if (terms.any { line.lowercase().contains(it) }) hits.add("[$name] ${line.trim()}")
            }
        }
        return hits.take(20)
    }
}
