package com.lilithivey.ember

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File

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

    // MUST end in .litertlm: LiteRT-LM decides the format from the
    // path extension, not the contents. The old ".pending" suffix
    // made every import since v1.7 fail validation with
    // INVALID_ARGUMENT "unsupported or unknown file format" on a
    // perfectly good file. The file was fine. The name was a lie.
    val pendingImportFile: File get() = File(context.filesDir, "pending-import.litertlm")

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

    fun discardPendingImport() {
        runCatching { pendingImportFile.delete() }
        // Legacy v1.7-v2.1.1 pending name; sweep it so a stale
        // multi-GB corpse does not squat in filesDir forever.
        runCatching { File(context.filesDir, "$IMPORTED_FILE_NAME.pending").delete() }
    }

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

    /** Service finished downloading the .part; verify size sanity
     *  and swap into place. Background service owns the fetching now
     *  (Downloads.kt); this owns the label-checking. */
    fun finalizeDownloadedStock(part: File) {
        if (part.length() !in 2_300_000_000L..2_900_000_000L) {
            val size = part.length()
            part.delete()
            error("Download size $size is not the E2B model. Partial discarded.")
        }
        finalizeStock(part)
    }

    internal fun setDownloadProgress(v: Float?) { _downloadProgress.value = v }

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
            // Magic check before engine validation, so a wrong file
            // gets a human error instead of native INVALID_ARGUMENT.
            // .litertlm bundles start with the LITERTLM header.
            val header = ByteArray(8)
            val read = tmp.inputStream().use { it.read(header) }
            check(read == 8 && String(header, Charsets.US_ASCII) == "LITERTLM") {
                "That file is not a .litertlm model (bad header). " +
                    "Pick the plain .litertlm file, not a .task, .gguf, or -gpu/-web variant."
            }
            tmp // pending; VM validates load, then promotes or discards
        }.also { _importProgress.value = null }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }
}
