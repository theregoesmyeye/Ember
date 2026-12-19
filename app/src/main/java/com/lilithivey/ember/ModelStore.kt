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
        set(v) = prefs.edit().putBoolean("use_imported", v).apply()

    fun activeFile(): File? = when {
        useImported && importedFile.exists() -> importedFile
        stockFile.exists() -> stockFile
        importedFile.exists() -> importedFile
        else -> null
    }

    fun statusLine(): String {
        val stock = if (stockFile.exists()) "E2B downloaded (${gb(stockFile)})" else "E2B not downloaded"
        val imp = if (importedFile.exists()) "imported model present (${gb(importedFile)})" else "no import"
        val active = activeFile()?.name ?: "none"
        return "$stock · $imp · active: $active"
    }

    private fun gb(f: File): String = "%.2f GB".format(f.length() / 1e9)

    suspend fun downloadStock(): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val part = File(context.filesDir, "$MODEL_FILE_NAME.part")
            val conn = URL(MODEL_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            // Resume if a previous attempt died. 2.58 GB on tent Wi-Fi is a
            // saga; nobody should have to start it over.
            val existing = if (part.exists()) part.length() else 0L
            if (existing > 0) conn.setRequestProperty("Range", "bytes=$existing-")
            conn.connect()
            val total = (conn.contentLengthLong.takeIf { it > 0 } ?: 0L) + existing
            conn.inputStream.use { input ->
                java.io.FileOutputStream(part, existing > 0).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var done = existing
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) _downloadProgress.value = done.toFloat() / total
                    }
                }
            }
            check(part.length() > 50_000_000) { "Download too small (${part.length()} bytes); not a model." }
            if (stockFile.exists()) stockFile.delete()
            check(part.renameTo(stockFile)) { "Could not finalize model file" }
            _downloadProgress.value = null
            stockFile
        }.onFailure { _downloadProgress.value = null }
    }

    suspend fun importModel(uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val tmp = File(context.filesDir, "$IMPORTED_FILE_NAME.tmp")
            if (tmp.exists()) tmp.delete()
            // Ask the picker how big this thing is so progress is real.
            var total = 0L
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst() && !c.isNull(idx)) total = c.getLong(idx)
            }
            _importProgress.value = 0f
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(1024 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) _importProgress.value = done.toFloat() / total
                    }
                }
            } ?: error("Could not open picked file")
            // Under 50 MB is not a language model, it's a screensaver.
            check(tmp.length() > 50_000_000) { "File too small to be a model (${tmp.length()} bytes)" }
            if (importedFile.exists()) importedFile.delete()
            check(tmp.renameTo(importedFile)) { "Could not finalize import" }
            importedFile
        }.also { _importProgress.value = null }
    }
}
