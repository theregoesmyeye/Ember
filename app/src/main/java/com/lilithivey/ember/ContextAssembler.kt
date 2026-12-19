package com.lilithivey.ember

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Builds the system prompt. E2B's window is 4096 tokens on a good day, so
 * v1.7 put the prompt on a diet: tighter persona caps, 8 history messages,
 * ui/tool JSON stripped from history. Prefill is paid every turn; stop
 * tipping the model in tokens it doesn't need.
 */
object ContextAssembler {
    fun systemPrompt(persona: PersonaStore, online: Boolean, plugins: List<PluginTool> = emptyList()): String {
        val soul = persona.read("SOUL.md").take(1200)
        val user = persona.read("USER.md").take(600)
        val memory = persona.read("MEMORY.md").take(1200)
        // No clock in the system prompt: KV-cache reuse needs a stable
        // system instruction, and "current time" changes every minute.
        // Time rides in the user turn instead, where it belongs.
        return """
            $soul

            $user

            $memory

            You run on-device (Gemma 4 E2B). You are Ember, on-device only; don't claim capabilities you don't have here. Never output bracketed interface or tool placeholders; history notes in parentheses are narration, not words to repeat. Speak naturally.

            ${ToolProtocol.instructions(online, plugins)}

            ${UiProtocol.instructions()}
        """.trimIndent()
    }

    private val blockRegex = Regex("```(ui|tool)(.*?)```", RegexOption.DOT_MATCHES_ALL)

    /** Raw ui/tool JSON in history teaches E2B to re-emit the whole
     *  interface after the user already answered it (the chicken incident).
     *  Replace with a short placeholder carrying title/labels only. */
    private fun stripBlocks(text: String): String {
        val cut = listOf("```ui", "```tool").map { text.indexOf(it) }.filter { it >= 0 }.minOrNull()
        val src = if (cut != null && !blockRegex.containsMatchIn(text))
            text.substring(0, cut) + "(Ember started building an interface.)" else text
        return blockRegex.replace(src) { m ->
        if (m.groupValues[1] == "tool") return@replace "(Ember used a tool.)"
        val body = m.groupValues[2]
        val title = Regex("\"title\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)
        val labels = Regex("\"label\"\\s*:\\s*\"([^\"]+)\"").findAll(body)
            .map { it.groupValues[1] }.take(6).toList()
        // Natural prose, not a bracket template. v1.7's bracketed form
        // got parroted back verbatim as a reply. E2B copies formats;
        // give it nothing worth copying.
        buildString {
            append("(Ember showed ")
            if (title != null) append("a $title card")
            if (labels.isNotEmpty()) {
                if (title != null) append(" with ")
                append("buttons: ${labels.joinToString(", ")}")
            }
            if (title == null && labels.isEmpty()) append("an interface")
            append(".)")
        }
        }
    }

    /** History folded into the user turn; last 8 messages, blocks stripped.
     *  [history] must NOT include the new message — v1.6 sent it twice and
     *  ended the prompt with the wrong name. Both fixed, both embarrassing. */
    fun userPrompt(history: List<Message>, newMessage: String, userName: String = "User"): String {
        // The label is whoever onboarding said it is. Hardcoding the
        // developer's name here made every install cosplay as her.
        val who = userName.ifBlank { "User" }
        val recent = history.takeLast(8)
        val now = SimpleDateFormat("EEEE, MMMM d, yyyy h:mm a z", Locale.US).format(Date())
        if (recent.isEmpty()) return "[Current time: $now]\n$newMessage"
        val sb = StringBuilder("Conversation so far:\n")
        recent.forEach {
            val clean = stripBlocks(it.text).trim().take(400)
            sb.append("${if (it.role == "user") who else "Ember"}: $clean\n")
        }
        // Cap history, never the user's actual words. (N7)
        return sb.toString().takeLast(2500) + "\n[Current time: $now]\n$who: $newMessage\nEmber:"
    }
}
