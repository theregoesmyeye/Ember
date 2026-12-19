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
    fun systemPrompt(persona: PersonaStore, online: Boolean): String {
        val soul = persona.read("SOUL.md").take(1200)
        val user = persona.read("USER.md").take(600)
        val memory = persona.read("MEMORY.md").take(1200)
        val now = SimpleDateFormat("EEEE, MMMM d, yyyy h:mm a z", Locale.US).format(Date())
        return """
            $soul

            $user

            $memory

            Current time: $now.
            You run on-device (Gemma 4 E2B). You are Ember, on-device only; don't claim capabilities you don't have here.

            ${ToolProtocol.instructions(online)}

            ${UiProtocol.instructions()}
        """.trimIndent()
    }

    private val blockRegex = Regex("```(ui|tool).*?```", RegexOption.DOT_MATCHES_ALL)

    /** History folded into the user turn; last 8 messages, blocks stripped.
     *  [history] must NOT include the new message — v1.6 sent it twice and
     *  ended the prompt with the wrong name. Both fixed, both embarrassing. */
    fun userPrompt(history: List<Message>, newMessage: String): String {
        val recent = history.takeLast(8)
        if (recent.isEmpty()) return newMessage
        val sb = StringBuilder("Conversation so far:\n")
        recent.forEach {
            val clean = blockRegex.replace(it.text, "[interface]").trim().take(400)
            sb.append("${if (it.role == "user") "Amy" else "Ember"}: $clean\n")
        }
        sb.append("\nAmy: $newMessage\nEmber:")
        return sb.toString().takeLast(4000)
    }
}
