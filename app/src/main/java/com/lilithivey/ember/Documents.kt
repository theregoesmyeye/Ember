package com.lilithivey.ember

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.Inflater

/**
 * Document Q&A without pretending E2B has a vector database in its
 * pocket: chunk the text, keyword-score chunks against the question,
 * hand the model the best few with chunk numbers to cite. Honest
 * retrieval beats hallucinated retrieval.
 */
data class EmberDocument(
    val id: String,
    val name: String,
    val chunks: List<String>,
    val attachedAt: Long = System.currentTimeMillis()
)

class DocumentStore(private val context: Context) {
    private val dir = File(context.filesDir, "documents").apply { mkdirs() }

    fun attach(uri: Uri): EmberDocument {
        val name = displayName(uri)
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream(); val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf); if (n < 0) break
                total += n
                // 20 MB of text is a novel, not a question. Cap it.
                require(total <= 20_000_000) { "Document over 20 MB — trim it first." }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: error("Could not open picked file")
        val text = when {
            name.lowercase().endsWith(".pdf") ||
                (bytes.size > 4 && String(bytes, 0, 4, Charsets.US_ASCII) == "%PDF") ->
                extractPdfText(bytes)
            else -> String(bytes, Charsets.UTF_8)
        }.replace("\u0000", "").trim()
        require(text.length >= 20) {
            "Couldn't extract readable text from $name. " +
                "Scanned/image PDFs have no text layer to steal."
        }
        val doc = EmberDocument(
            id = UUID.randomUUID().toString(),
            name = name,
            chunks = chunk(text)
        )
        save(doc)
        return doc
    }

    private fun displayName(uri: Uri): String {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx)?.let { return it }
        }
        return uri.lastPathSegment ?: "document"
    }

    /** ~900-char chunks, paragraph-aware, small overlap so a fact
     *  straddling a boundary survives in at least one chunk. */
    private fun chunk(text: String): List<String> {
        val paragraphs = text.split(Regex("\n\\s*\n")).map { it.trim() }.filter { it.isNotEmpty() }
        val chunks = mutableListOf<String>()
        var current = StringBuilder()
        fun flush() {
            if (current.isNotBlank()) chunks.add(current.toString().trim())
            current = StringBuilder()
        }
        for (p in paragraphs) {
            if (p.length > 1800) {
                flush()
                var i = 0
                while (i < p.length) {
                    chunks.add(p.substring(i, minOf(p.length, i + 900)))
                    i += 750
                }
            } else if (current.length + p.length > 900 && current.isNotEmpty()) {
                val tail = current.toString().takeLast(120)
                flush()
                current.append(tail).append("\n\n").append(p)
            } else {
                if (current.isNotEmpty()) current.append("\n\n")
                current.append(p)
            }
            if (chunks.size >= 400) break
        }
        flush()
        return chunks.take(400)
    }

    private fun save(doc: EmberDocument) {
        val obj = JSONObject().put("id", doc.id).put("name", doc.name)
            .put("attachedAt", doc.attachedAt)
            .put("chunks", JSONArray(doc.chunks))
        File(dir, "${doc.id}.json").writeText(obj.toString())
    }

    fun load(id: String): EmberDocument? = runCatching {
        val obj = JSONObject(File(dir, "$id.json").readText())
        val arr = obj.getJSONArray("chunks")
        EmberDocument(
            id = obj.getString("id"), name = obj.optString("name", "document"),
            chunks = (0 until arr.length()).map { arr.getString(it) },
            attachedAt = obj.optLong("attachedAt")
        )
    }.getOrNull()

    fun delete(id: String) { File(dir, "$id.json").delete() }

    /**
     * Keyword retrieval with term-frequency scoring and a small
     * bonus for exact phrase hits. Returns cited context block.
     */
    fun contextFor(doc: EmberDocument, question: String, maxChunks: Int = 4): String {
        val terms = question.lowercase().split(Regex("[^a-z0-9]+"))
            .filter { it.length > 2 }.distinct()
        val scored = doc.chunks.mapIndexed { i, chunk ->
            val lower = chunk.lowercase()
            var score = terms.sumOf { t ->
                var count = 0; var idx = lower.indexOf(t)
                while (idx >= 0 && count < 5) { count++; idx = lower.indexOf(t, idx + t.length) }
                count
            }
            if (terms.size > 1 && lower.contains(question.lowercase().trim())) score += 5
            i to score
        }.sortedByDescending { it.second }
        val picked = scored.filter { it.second > 0 }.take(maxChunks)
            .ifEmpty { scored.take(2) }
            .sortedBy { it.first }
        return buildString {
            append("Document \"${doc.name}\" excerpts (cite as [chunk N]):\n")
            picked.forEach { (i, _) ->
                append("[chunk ${i + 1}] ${doc.chunks[i].take(900)}\n\n")
            }
            append("Answer from these excerpts. If they don't contain the answer, say so. Cite chunk numbers.")
        }
    }

    /**
     * Best-effort PDF text extraction, no library: inflate FlateDecode
     * streams, pull Tj/TJ string operands. Works on born-digital PDFs
     * with simple encodings; scanned or CID-font PDFs may yield
     * garbage, which the length check mostly catches. Honest effort,
     * not a promise.
     */
    private fun extractPdfText(bytes: ByteArray): String {
        val raw = String(bytes, Charsets.ISO_8859_1)
        val out = StringBuilder()
        var searchFrom = 0
        while (true) {
            val start = raw.indexOf("stream", searchFrom)
            if (start < 0) break
            var dataStart = start + "stream".length
            if (raw.startsWith("\r\n", dataStart)) dataStart += 2
            else if (dataStart < raw.length && (raw[dataStart] == '\n' || raw[dataStart] == '\r')) dataStart++
            val end = raw.indexOf("endstream", dataStart)
            if (end < 0) break
            val streamBytes = raw.substring(dataStart, end).trimEnd('\r', '\n')
                .toByteArray(Charsets.ISO_8859_1)
            val inflated = runCatching {
                val inflater = Inflater()
                inflater.setInput(streamBytes)
                val buf = ByteArray(64 * 1024)
                val bos = ByteArrayOutputStream()
                while (!inflater.finished()) {
                    val n = inflater.inflate(buf)
                    if (n <= 0) break
                    bos.write(buf, 0, n)
                    if (bos.size() > 5_000_000) break
                }
                inflater.end()
                bos.toByteArray()
            }.getOrNull()
            val content = String(inflated ?: streamBytes, Charsets.ISO_8859_1)
            if (content.contains("Tj") || content.contains("TJ")) {
                // (text) Tj and [(a) 10 (b)] TJ operands.
                Regex("\\((?:\\\\.|[^\\\\()])*\\)\\s*(?:Tj|'|\")")
                    .findAll(content).forEach { m ->
                        out.append(unescapePdf(m.value.substringBeforeLast(")"))).append(' ')
                    }
                Regex("\\[(.*?)]\\s*TJ", RegexOption.DOT_MATCHES_ALL)
                    .findAll(content).forEach { m ->
                        Regex("\\((?:\\\\.|[^\\\\()])*\\)").findAll(m.groupValues[1])
                            .forEach { s -> out.append(unescapePdf(s.value)) }
                        out.append(' ')
                    }
                out.append('\n')
            }
            searchFrom = end + "endstream".length
            if (out.length > 2_000_000) break
        }
        // Keep printable text; binary leftovers help nobody.
        return out.toString().filter { it == '\n' || it.code in 32..126 }
            .replace(Regex("[ \t]+"), " ")
    }

    private fun unescapePdf(s: String): String {
        var t = s.trim()
        if (t.startsWith("(")) t = t.substring(1)
        if (t.endsWith(")")) t = t.dropLast(1)
        return t.replace("\\(", "(").replace("\\)", ")")
            .replace("\\n", "\n").replace("\\r", "").replace("\\\\", "\\")
    }
}
