package com.lilithivey.ember

import org.json.JSONArray
import org.json.JSONObject

/**
 * Generative UI, Ember-style: the model emits a ```ui fenced JSON block,
 * the app renders real Compose components from it. Buttons talk back —
 * tapping one sends its message as the user, or runs a tool directly.
 * A 2B model designing interfaces. What could possibly go sideways.
 */
object UiProtocol {
    fun instructions(): String = """
        GENERATIVE UI: build interface, not just text. Emit:
        ```ui
        {"components":[{"type":"card","title":"T","body":"text"},{"type":"button","label":"Do it","send":"sent as the user when tapped"},{"type":"button","label":"Search","tool":"web_search","args":{"query":"x"}},{"type":"slider","label":"Heat","min":0,"max":100,"value":50,"send":"Heat is {value}"},{"type":"toggle","label":"On","value":true,"send":"On: {value}"},{"type":"input","label":"Name","send":"Name: {value}"},{"type":"list","items":["one","two"]},{"type":"chips","items":["yes","no"],"send":"{value}"},{"type":"progress","label":"Done","value":0.7},{"type":"divider"},{"type":"text","body":"plain"}]}
        ```
        Use for options/confirmations/settings/results. Few components. {value} = slider/toggle/input/chip value. NEVER re-emit an interface the user already answered; acknowledge their choice in text instead. Every button's send must carry a meaningful choice (e.g. send:"Dinner: Pizza"); never a lone Next/Continue/OK button with no actual option. If you need a follow-up, ask in plain text or offer real choices as buttons.
    """.trimIndent()

    /** Split a message into plain-text and ui-block segments, in order. */
    fun segments(text: String): List<Segment> {
        val out = mutableListOf<Segment>()
        val regex = Regex("```ui\\s*(\\{.*?\\})\\s*```", RegexOption.DOT_MATCHES_ALL)
        var last = 0
        regex.findAll(text).forEach { m ->
            if (m.range.first > last) {
                val t = text.substring(last, m.range.first).trim()
                if (t.isNotEmpty()) out.add(Segment.Text(t))
            }
            val comps = runCatching {
                val arr = JSONObject(m.groupValues[1]).optJSONArray("components") ?: JSONArray()
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            }.getOrDefault(emptyList())
            // Malformed ui JSON renders as a placeholder, not raw JSON
            // dumped on the user like a debug log with ambitions.
            if (comps.isNotEmpty()) out.add(Segment.Ui(comps.take(12)))
            else out.add(Segment.Text("(that interface didn't render)"))
            last = m.range.last + 1
        }
        if (last < text.length) {
            var t = text.substring(last).trim()
            val cut = t.indexOf("```ui")
            if (cut >= 0) t = (t.substring(0, cut).trim() + "\n(that interface didn't render)").trim()
            if (t.isNotEmpty()) out.add(Segment.Text(t))
        }
        if (out.isEmpty()) out.add(Segment.Text(text))
        return out
    }

    sealed class Segment {
        data class Text(val text: String) : Segment()
        data class Ui(val components: List<JSONObject>) : Segment()
    }
}
