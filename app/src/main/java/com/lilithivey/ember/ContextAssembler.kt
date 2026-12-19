package com.lilithivey.ember

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Builds the system prompt. E2B's window is 4096 tokens on a good day, so
 * persona files get capped and history gets trimmed to the last dozen
 * turns. A cloud assistant can afford to remember everything; Ember-in-a-tent
 * remembers what's in MEMORY.md and the recent thread. Honest trade.
 */
object ContextAssembler {
    fun systemPrompt(persona: PersonaStore, online: Boolean): String {
        val soul = persona.read("SOUL.md").take(1800)
        val user = persona.read("USER.md").take(900)
        val memory = persona.read("MEMORY.md").take(1800)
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

    /** History folded into the user turn; last 12 messages, capped. */
    fun userPrompt(chat: Chat, newMessage: String): String {
        val recent = chat.messages.takeLast(12)
        if (recent.isEmpty()) return newMessage
        val sb = StringBuilder("Conversation so far:\n")
        recent.forEach { sb.append("${if (it.role == "user") "Amy" else "Ember"}: ${it.text.take(600)}\n") }
        sb.append("\nAmy: $newMessage\nClaude:")
        return sb.toString().takeLast(6000)
    }
}
