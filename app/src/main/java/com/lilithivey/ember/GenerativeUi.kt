package com.lilithivey.ember

import org.json.JSONArray
import org.json.JSONObject

/**
 * Generative UI, Ember-style: the model emits a ```ui fenced JSON block,
 * the app renders real Compose components from it. Buttons talk back —
 * tapping one sends its message as Amy, or runs a tool directly.
 * A 2B model designing interfaces. What could possibly go sideways.
 */
object UiProtocol {
    fun instructions(): String = """
        GENERATIVE UI: You can build interface, not just text. Emit a fenced block:
        ```ui
        {"components":[
          {"type":"card","title":"Title","body":"text"},
          {"type":"button","label":"Do it","send":"message sent as Amy when tapped"},
          {"type":"button","label":"Search","tool":"web_search","args":{"query":"x"}},
          {"type":"slider","label":"Heat","min":0,"max":100,"value":50,"send":"Heat is {value}"},
          {"type":"toggle","label":"Enabled","value":true,"send":"Enabled: {value}"},
          {"type":"input","label":"Name","placeholder":"type here","send":"Name: {value}"},
          {"type":"list","items":["one","two"]},
          {"type":"chips","items":["yes","no"],"send":"{value}"},
          {"type":"progress","label":"Done","value":0.7},
          {"type":"divider"},
          {"type":"text","body":"plain text"}
        ]}
        ```
        Use it when buttons, choices, sliders, or a card beat a paragraph: options, confirmations, settings, results. Keep it small — a few components. Text outside the block still shows. {value} in send is replaced with the slider/toggle/input/chip value.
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
            if (comps.isNotEmpty()) out.add(Segment.Ui(comps))
            else out.add(Segment.Text(m.value))
            last = m.range.last + 1
        }
        if (last < text.length) {
            val t = text.substring(last).trim()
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
