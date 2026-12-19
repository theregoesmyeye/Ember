package com.lilithivey.ember

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Model files: downloaded stock E2B in one slot, imported anything in
 * another. Import never touches the stock file, because Dec 17 taught us
 * what happens when a bad import eats the only brain in the house.
 */
class ModelStore(private val context: Context) {
    companion object {
        // Verified from TheRealEve's ModelDownloader, Dec 19, 2026.
        // Plain filename = Android. The -gpu/-web variants are for browsers
        // and will ruin your afternoon.
        const val MODEL_URL =
            "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm?download=true"
        const val MODEL_FILE_NAME = "gemma-4-E2B-it.litertlm"
        const val IMPORTED_FILE_NAME = "imported-model.litertlm"
        const val MODEL_SIZE_GB = 2.58
    }

    val stockFile: File get() = File(context.filesDir, MODEL_FILE_NAME)
    val importedFile: File get() = File(context.filesDir, IMPORTED_FILE_NAME)

    private val prefs = context.getSharedPreferences("model_prefs", Context.MODE_PRIVATE)

    private val _downloadProgress = MutableStateFlow<Float?>(null)
    val downloadProgress: StateFlow<Float?> = _downloadProgress.asStateFlow()

    // Import copies gigabytes. Silent copying looks exactly like a dead
    // button, which is how v1.2 got reported broken while working.
    private val _importProgress = MutableStateFlow<Float?>(null)
    val importProgress: StateFlow<Float?> = _importProgress.asStateFlow()

    var useImported: Boolean
        get() = prefs.getBoolean("use_imported", false)
        set(v) { prefs.edit().putBoolean("use_imported", v).apply(); refreshStatus() }

    // Status as a flow: composition should not stat files for fun (P5).
    private val _statusLine = MutableStateFlow("")
    val statusLineFlow: StateFlow<String> = _statusLine.asStateFlow()
    private val _hasModel = MutableStateFlow(false)
    val hasModel: StateFlow<Boolean> = _hasModel.asStateFlow()

    init { refreshStatus() }

    fun refreshStatus() {
        _statusLine.value = statusLine()
        _hasModel.value = activeFile() != null
    }

    fun activeFile(): File? = when {
        // Imported only when explicitly chosen AND validated. v1.6 fell
        // back to a known-bad import and called it "stock". It was not.
        useImported && importedFile.exists() -> importedFile
        stockFile.exists() -> stockFile
        else -> null
    }

    val pendingImportFile: File get() = File(context.filesDir, "$IMPORTED_FILE_NAME.pending")

    /** Promote a validated pending import into the import slot. */
    fun promotePendingImport(): File {
        // Keep the old import until the new one is safely in place.
        val old = File(context.filesDir, "$IMPORTED_FILE_NAME.old")
        if (old.exists()) old.delete()
        if (importedFile.exists()) importedFile.renameTo(old)
        if (!pendingImportFile.renameTo(importedFile)) {
            if (old.exists()) old.renameTo(importedFile)
            error("Could not finalize import")
        }
        old.delete()
        refreshStatus()
        return importedFile
    }

    fun discardPendingImport() { runCatching { pendingImportFile.delete() } }

    fun statusLine(): String {
        val stock = if (stockFile.exists()) "E2B downloaded (${gb(stockFile)})" else "E2B not downloaded"
        val imp = if (importedFile.exists()) "imported model present (${gb(importedFile)})" else "no import"
        val active = activeFile()?.name ?: "none"
        return "$stock · $imp · active: $active"
    }

    private fun gb(f: File): String = "%.2f GB".format(f.length() / 1e9)

    /** Swap .part into place keeping the old stock until rename succeeds. */
    private fun finalizeStock(part: File) {
        val old = File(context.filesDir, "$MODEL_FILE_NAME.old")
        if (old.exists()) old.delete()
        if (stockFile.exists()) stockFile.renameTo(old)
        if (!part.renameTo(stockFile)) {
            if (old.exists()) old.renameTo(stockFile)
            error("Could not finalize model file")
        }
        old.delete()
        refreshStatus()
    }

    suspend fun downloadStock(): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val part = File(context.filesDir, "$MODEL_FILE_NAME.part")
            var existing = if (part.exists()) part.length() else 0L
            // A partial bigger than the model is not a partial, it's soup.
            if (existing > 3_200_000_000L) { part.delete(); existing = 0 }
            val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = true
            if (existing > 0) conn.setRequestProperty("Range", "bytes=$existing-")
            conn.connect()
            val code = conn.responseCode
            // Resume only on 206. A 200 means the server ignored Range and
            // is sending the whole file; appending it to the partial made
            // a corrupt 5 GB "model" in v1.6. Restart instead.
            // 416 = partial already complete (killed before rename).
            // Verify and promote it instead of bricking forever. (N3)
            if (code == 416 && existing in 2_300_000_000L..2_900_000_000L) {
                finalizeStock(part); return@runCatching stockFile
            }
            if (code == 416) { part.delete(); error("Stale partial discarded — tap download again.") }
            val resuming = existing > 0 && code == 206
            require(code == 200 || code == 206) { "Download HTTP $code" }
            if (resuming) {
                // 206 must actually start where we asked, or it's a splice.
                val range = conn.getHeaderField("Content-Range") ?: ""
                val start = Regex("bytes (\\d+)-").find(range)?.groupValues?.get(1)?.toLongOrNull()
                require(start == existing) { "Server resumed at $start, expected $existing. Partial kept; retry." }
            }
            if (existing > 0 && !resuming) existing = 0
            val lengthKnown = conn.contentLengthLong > 0
            val total = (conn.contentLengthLong.takeIf { it > 0 } ?: 0L) + existing
            var lastPct = -1
            conn.inputStream.use { input ->
                java.io.FileOutputStream(part, resuming).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var done = existing
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) { // P7: 1% steps, not 10k updates
                                lastPct = pct
                                _downloadProgress.value = pct / 100f
                            }
                        }
                    }
                }
            }
            // Verify size: against Content-Length when known, else against
            // the known ~2.58 GB with tolerance. ">50 MB" accepted truncated
            // downloads and error pages alike. Generous, not correct.
            // Exact check only when length was actually known; chunked
            // resume made total==existing and bricked the partial. (N3)
            if (lengthKnown) check(part.length() == total) {
                "Download truncated: ${part.length()} of $total bytes. Resume will retry."
            } else check(part.length() in 2_300_000_000L..2_900_000_000L) {
                "Download size ${part.length()} is not the E2B model."
            }
            finalizeStock(part)
            stockFile
        }.also { _downloadProgress.value = null }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    suspend fun importModel(uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val tmp = pendingImportFile // validated before promotion (B6)
            if (tmp.exists()) tmp.delete()
            // Ask the picker how big this thing is so progress is real.
            var total = 0L
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) total = c.getLong(idx)
            }
            _importProgress.value = 0f
            var lastPct = -1
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(1024 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) { lastPct = pct; _importProgress.value = pct / 100f }
                        }
                    }
                }
            } ?: error("Could not open picked file")
            // Under 50 MB is not a language model, it's a screensaver.
            check(tmp.length() > 50_000_000) { "File too small to be a model (${tmp.length()} bytes)" }
            if (total > 0) check(tmp.length() == total) { "Import truncated: ${tmp.length()} of $total bytes" }
            tmp // pending; VM validates load, then promotes or discards
        }.also { _importProgress.value = null }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }
}
