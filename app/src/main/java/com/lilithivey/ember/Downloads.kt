package com.lilithivey.ember

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Background downloads. Everything big Ember fetches — the model,
 * Whisper, her own update APK — used to live and die with the
 * foreground UI, and "Software caused connection abort" at 11% was
 * the predictable obituary. Now a foreground service owns the work,
 * Range resume owns the interruptions, and the notification owns
 * the cancel button. The UI just watches.
 */
enum class DownloadKind { MODEL, WHISPER, UPDATE }

data class DownloadFileSpec(
    val url: String,
    val partPath: String,
    val destPath: String,
    /** Exact expected bytes, 0 when the server gets to decide. */
    val expectedSize: Long = 0,
    /** "sha256:<hex>" when the source advertises one. */
    val digest: String? = null,
    val headers: Map<String, String> = emptyMap()
)

data class DownloadSpec(
    val id: String,
    val title: String,
    val kind: DownloadKind,
    val files: List<DownloadFileSpec>,
    /** Denominator for progress; approximate is fine, lying is not. */
    val progressTotal: Long,
    /** Whisper model id, update tag, whatever completion needs. */
    val meta: String = ""
)

enum class DownloadStatus { RUNNING, DONE, FAILED, CANCELLED }

data class DownloadState(
    val id: String,
    val title: String,
    val kind: DownloadKind,
    val status: DownloadStatus,
    val progress: Float? = null,
    val message: String? = null,
    val destPath: String? = null,
    val meta: String = ""
)

object DownloadCenter {
    private val _states = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    val states: StateFlow<Map<String, DownloadState>> = _states.asStateFlow()

    internal fun put(state: DownloadState) {
        _states.value = _states.value + (state.id to state)
    }

    fun isRunning(id: String): Boolean =
        _states.value[id]?.status == DownloadStatus.RUNNING

    /** Hand the job to the foreground service. Called from a tap, so
     *  the app is foreground and allowed to start it. */
    fun start(context: Context, spec: DownloadSpec): Boolean {
        if (isRunning(spec.id)) return true
        put(DownloadState(spec.id, spec.title, spec.kind,
            DownloadStatus.RUNNING, progress = 0f, meta = spec.meta))
        val intent = Intent(context, DownloadService::class.java).apply {
            action = DownloadService.ACTION_START
            putExtra(DownloadService.EXTRA_ID, spec.id)
            putExtra(DownloadService.EXTRA_TITLE, spec.title)
            putExtra(DownloadService.EXTRA_KIND, spec.kind.name)
            putExtra(DownloadService.EXTRA_META, spec.meta)
            putExtra(DownloadService.EXTRA_TOTAL, spec.progressTotal)
            putExtra(DownloadService.EXTRA_URLS, spec.files.map { it.url }.toTypedArray())
            putExtra(DownloadService.EXTRA_PARTS, spec.files.map { it.partPath }.toTypedArray())
            putExtra(DownloadService.EXTRA_DESTS, spec.files.map { it.destPath }.toTypedArray())
            putExtra(DownloadService.EXTRA_SIZES, spec.files.map { it.expectedSize }.toLongArray())
            putExtra(DownloadService.EXTRA_DIGESTS,
                spec.files.map { it.digest ?: "" }.toTypedArray())
        }
        return runCatching {
            ContextCompat.startForegroundService(context, intent)
        }.onFailure {
            put(DownloadState(spec.id, spec.title, spec.kind,
                DownloadStatus.FAILED,
                message = "Could not start background download: ${it.message}",
                meta = spec.meta))
        }.isSuccess
    }

    fun cancel(context: Context, id: String) {
        val intent = Intent(context, DownloadService::class.java).apply {
            action = DownloadService.ACTION_CANCEL
            putExtra(DownloadService.EXTRA_ID, id)
        }
        // The service is already running; a plain start is enough and
        // does not need foreground privileges to say "stop".
        runCatching { context.startService(intent) }
    }
}

/**
 * One file, resumable, retrying. Range resume only on 206 with a
 * Content-Range that starts where we asked; a 200 means the server
 * ignored Range and appending would splice two files into soup
 * (the v1.6 corrupt-model trick). Connection aborts retry with
 * backoff and resume from the .part, because networks are weather.
 */
internal object ResumableDownloader {
    private const val MAX_ATTEMPTS = 6 // first try + ~5 retries

    suspend fun download(
        spec: DownloadFileSpec,
        alreadyDone: Long,
        progressTotal: Long,
        onProgress: (doneBytes: Long) -> Unit
    ) {
        val part = File(spec.partPath)
        part.parentFile?.mkdirs()
        var attempt = 0
        var lastError: Throwable? = null
        while (attempt < MAX_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            try {
                downloadOnce(spec, part, alreadyDone, progressTotal, onProgress)
                verify(spec, part)
                return
            } catch (ce: CancellationException) {
                throw ce // Cancel means cancel. The .part stays for resume.
            } catch (t: Throwable) {
                lastError = t
                attempt++
                val retryable = t is IOException ||
                    (t is HttpStatusException && t.code in RETRYABLE_CODES)
                if (!retryable || attempt >= MAX_ATTEMPTS) throw t
                // 1s, 2s, 4s, 8s, 16s. Patient, not immortal.
                delay(1000L shl (attempt - 1))
            }
        }
        throw lastError ?: IOException("Download failed")
    }

    private val RETRYABLE_CODES = setOf(408, 425, 429, 500, 502, 503, 504)

    class HttpStatusException(val code: Int) : IOException("Download HTTP $code")

    private suspend fun downloadOnce(
        spec: DownloadFileSpec,
        part: File,
        alreadyDone: Long,
        progressTotal: Long,
        onProgress: (Long) -> Unit
    ) {
        var existing = if (part.exists()) part.length() else 0L
        if (spec.expectedSize > 0 && existing > spec.expectedSize) {
            // Bigger than the finished file is not a partial, it's soup.
            part.delete(); existing = 0
        }
        if (spec.expectedSize > 0 && existing == spec.expectedSize) {
            onProgress(alreadyDone + existing)
            return // Already whole; killed between download and rename.
        }
        val conn = URL(spec.url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = true
            spec.headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (existing > 0) conn.setRequestProperty("Range", "bytes=$existing-")
            val code = conn.responseCode
            if (code == 416) {
                // Range unsatisfiable: partial is already complete (or
                // stale). Caller-side size checks sort out which.
                if (existing > 0) { onProgress(alreadyDone + existing); return }
                part.delete()
                throw IOException("Stale partial discarded — retrying")
            }
            if (code != 200 && code != 206) throw HttpStatusException(code)
            val resuming = existing > 0 && code == 206
            if (resuming) {
                val range = conn.getHeaderField("Content-Range") ?: ""
                val start = Regex("bytes (\\d+)-").find(range)
                    ?.groupValues?.get(1)?.toLongOrNull()
                if (start != existing) {
                    throw IOException(
                        "Server resumed at $start, expected $existing. Partial kept; retrying.")
                }
            }
            if (existing > 0 && !resuming) existing = 0 // 200: start over
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(part, resuming).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var done = existing
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (progressTotal > 0) {
                            val pct = ((alreadyDone + done) * 100 / progressTotal)
                                .toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(alreadyDone + done)
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun verify(spec: DownloadFileSpec, part: File) {
        if (spec.expectedSize > 0) {
            check(part.length() == spec.expectedSize) {
                "Download truncated: ${part.length()} of ${spec.expectedSize} bytes. Resume will retry."
            }
        } else {
            check(part.length() > 1000) { "Downloaded file is suspiciously small" }
        }
        val digest = spec.digest?.removePrefix("sha256:")?.takeIf { it.isNotBlank() }
        if (digest != null) {
            val md = MessageDigest.getInstance("SHA-256")
            part.inputStream().use { input ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            val actual = md.digest().joinToString("") { "%02x".format(it) }
            check(actual.equals(digest, ignoreCase = true)) {
                "Checksum mismatch — download corrupted, not using it."
            }
        }
    }
}

class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<String, Job>()
    private val specs = mutableMapOf<String, DownloadSpec>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Channel first, always. A foreground notification posted to a
        // channel that does not exist is a fatal "bad notification"
        // crash, and onboarding found that out the hard way.
        runCatching { notificationManager() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A download failing must never take the app down with it.
        // Worst case: FAILED state, service stops, user retries.
        return runCatching { handleStart(intent) }
            .getOrElse { e ->
                val id = intent?.getStringExtra(EXTRA_ID)
                if (id != null) {
                    val spec = specs.remove(id)
                    jobs.remove(id)?.cancel()
                    DownloadCenter.put(DownloadState(id,
                        spec?.title ?: "Download",
                        spec?.kind ?: DownloadKind.MODEL,
                        DownloadStatus.FAILED,
                        message = "Download could not start: ${e.message}",
                        meta = spec?.meta ?: ""))
                }
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf()
                START_NOT_STICKY
            }
    }

    private fun handleStart(intent: Intent?): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                val id = intent.getStringExtra(EXTRA_ID) ?: return START_NOT_STICKY
                jobs.remove(id)?.cancel()
                specs.remove(id)?.let { spec ->
                    DownloadCenter.put(DownloadState(id, spec.title, spec.kind,
                        DownloadStatus.CANCELLED,
                        message = "Cancelled — partial kept, resume anytime.",
                        meta = spec.meta))
                    notifyDone(spec, "Download cancelled",
                        "Partial kept. Tap download to resume.", null)
                }
                stopIfIdle()
            }
            ACTION_START -> {
                val spec = specFrom(intent) ?: run {
                    // Started as FGS but nothing to do: stop, or Android
                    // kills us for not showing a notification in time.
                    stopSelf(); return START_NOT_STICKY
                }
                if (jobs[spec.id]?.isActive == true) return START_NOT_STICKY
                specs[spec.id] = spec
                // Foreground immediately, before any network. Android
                // gives a started FGS seconds to show itself or kills it.
                startForegroundCompat(spec, 0)
                jobs[spec.id] = scope.launch { runJob(spec) }
            }
            else -> stopIfIdle()
        }
        return START_NOT_STICKY
    }

    private suspend fun runJob(spec: DownloadSpec) {
        try {
            var doneBytes = 0L
            for (file in spec.files) {
                val dest = File(file.destPath)
                if (dest.exists() && file.expectedSize > 0 &&
                    dest.length() == file.expectedSize) {
                    doneBytes += dest.length()
                    continue
                }
                if (dest.exists() && file.expectedSize == 0L && dest.length() > 1000 &&
                    spec.kind == DownloadKind.WHISPER) {
                    doneBytes += dest.length()
                    continue // Whisper trio member already landed earlier.
                }
                ResumableDownloader.download(file, doneBytes, spec.progressTotal) { done ->
                    val pct = if (spec.progressTotal > 0)
                        (done * 100 / spec.progressTotal).toInt().coerceIn(0, 100) else 0
                    DownloadCenter.put(DownloadState(spec.id, spec.title, spec.kind,
                        DownloadStatus.RUNNING, progress = pct / 100f, meta = spec.meta))
                    updateNotification(spec, pct)
                }
                doneBytes += File(file.partPath).length()
            }
            val destPath = finish(spec)
            DownloadCenter.put(DownloadState(spec.id, spec.title, spec.kind,
                DownloadStatus.DONE, progress = 1f, destPath = destPath, meta = spec.meta))
            when (spec.kind) {
                DownloadKind.UPDATE -> notifyDone(spec, "Update ready to install",
                    "Tap to install the new Ember build.",
                    destPath?.let { installIntent(File(it)) })
                DownloadKind.MODEL -> notifyDone(spec, "Model downloaded",
                    "Gemma 4 E2B is ready. Say something.", null)
                DownloadKind.WHISPER -> notifyDone(spec, "Whisper ready",
                    "${spec.title} downloaded. Hold the mic and talk.", null)
            }
        } catch (ce: CancellationException) {
            // Cancel path already published state + notification.
        } catch (t: Throwable) {
            DownloadCenter.put(DownloadState(spec.id, spec.title, spec.kind,
                DownloadStatus.FAILED,
                message = "Download failed: ${t.message}",
                meta = spec.meta))
            notifyDone(spec, "Download failed",
                "${t.message} Partial kept — tap download to resume.", null)
        } finally {
            jobs.remove(spec.id)
            specs.remove(spec.id)
            stopIfIdle()
        }
    }

    /** Rename .part files into place and run kind-specific checks.
     *  Returns the main destination path, if any. */
    private fun finish(spec: DownloadSpec): String? {
        return when (spec.kind) {
            DownloadKind.MODEL -> {
                val store = ModelStore(this)
                store.finalizeDownloadedStock(File(spec.files[0].partPath))
                store.stockFile.absolutePath
            }
            DownloadKind.WHISPER -> {
                for (file in spec.files) {
                    val part = File(file.partPath)
                    val dest = File(file.destPath)
                    if (!part.exists()) continue // already finalized earlier
                    if (dest.exists()) dest.delete()
                    check(part.renameTo(dest)) { "Could not finalize ${dest.name}" }
                }
                val store = VoiceStore(this)
                val model = WhisperModel.byId(spec.meta)
                check(store.isDownloaded(model)) { "Whisper ${model.label} incomplete" }
                store.selected = model
                null
            }
            DownloadKind.UPDATE -> {
                val file = spec.files[0]
                val part = File(file.partPath)
                val dest = File(file.destPath)
                if (part.exists()) {
                    if (dest.exists()) dest.delete()
                    check(part.renameTo(dest)) { "Could not finalize update file" }
                }
                // Verify it's actually a newer Ember before anyone
                // installs anything. Trust, then check the label.
                Updater(this).verifyApk(dest)
                dest.absolutePath
            }
        }
    }

    private fun installIntent(file: File): PendingIntent? = runCatching {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        PendingIntent.getActivity(this, file.name.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }.getOrNull()

    // --- notifications ---------------------------------------------
    private fun notificationManager(): NotificationManager =
        getSystemService(NotificationManager::class.java).also { nm ->
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Downloads",
                    NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Model, voice, and update downloads"
                }
            )
        }

    private fun progressNotification(spec: DownloadSpec, pct: Int): android.app.Notification {
        notificationManager() // channel must exist before posting. See onCreate.
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(spec.title)
            .setContentText("Downloading… $pct%")
            .setProgress(100, pct, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(0, "Cancel", cancelIntent(spec.id))
            .build()
    }

    private fun startForegroundCompat(spec: DownloadSpec, pct: Int) {
        val notification = progressNotification(spec, pct)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(notificationId(spec.id), notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(notificationId(spec.id), notification)
        }
    }

    private fun updateNotification(spec: DownloadSpec, pct: Int) {
        // Re-posting the FGS notification keeps progress honest even
        // when several downloads share one service.
        runCatching {
            notificationManager().notify(notificationId(spec.id),
                progressNotification(spec, pct))
        }
    }

    private fun notifyDone(spec: DownloadSpec, title: String, text: String,
                           contentIntent: PendingIntent?) {
        notificationManager()
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(contentIntent ?: openAppIntent())
            .build()
        runCatching {
            notificationManager().notify(notificationId(spec.id) + DONE_OFFSET, notification)
        }
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun cancelIntent(id: String): PendingIntent {
        val intent = Intent(this, DownloadService::class.java).apply {
            action = ACTION_CANCEL
            putExtra(EXTRA_ID, id)
        }
        return PendingIntent.getService(this, id.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun notificationId(id: String): Int = 4200 + (id.hashCode() and 0x3FF)

    @Synchronized
    private fun stopIfIdle() {
        if (jobs.values.none { it.isActive }) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        jobs.values.forEach { it.cancel() }
        super.onDestroy()
    }

    private fun specFrom(intent: Intent): DownloadSpec? {
        val id = intent.getStringExtra(EXTRA_ID) ?: return null
        val urls = intent.getStringArrayExtra(EXTRA_URLS) ?: return null
        val parts = intent.getStringArrayExtra(EXTRA_PARTS) ?: return null
        val dests = intent.getStringArrayExtra(EXTRA_DESTS) ?: return null
        val sizes = intent.getLongArrayExtra(EXTRA_SIZES) ?: LongArray(urls.size)
        val digests = intent.getStringArrayExtra(EXTRA_DIGESTS) ?: Array(urls.size) { "" }
        val kind = runCatching {
            DownloadKind.valueOf(intent.getStringExtra(EXTRA_KIND) ?: "")
        }.getOrNull() ?: return null
        val files = urls.indices.map { i ->
            DownloadFileSpec(
                url = urls[i],
                partPath = parts[i],
                destPath = dests[i],
                expectedSize = sizes.getOrElse(i) { 0L },
                digest = digests.getOrElse(i) { "" }.ifBlank { null },
                headers = mapOf("User-Agent" to "Ember/${BuildConfig.VERSION_NAME}")
            )
        }
        return DownloadSpec(
            id = id,
            title = intent.getStringExtra(EXTRA_TITLE) ?: "Downloading",
            kind = kind,
            files = files,
            progressTotal = intent.getLongExtra(EXTRA_TOTAL, 0L),
            meta = intent.getStringExtra(EXTRA_META) ?: ""
        )
    }

    companion object {
        const val ACTION_START = "com.lilithivey.ember.DOWNLOAD_START"
        const val ACTION_CANCEL = "com.lilithivey.ember.DOWNLOAD_CANCEL"
        const val EXTRA_ID = "id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_KIND = "kind"
        const val EXTRA_META = "meta"
        const val EXTRA_TOTAL = "total"
        const val EXTRA_URLS = "urls"
        const val EXTRA_PARTS = "parts"
        const val EXTRA_DESTS = "dests"
        const val EXTRA_SIZES = "sizes"
        const val EXTRA_DIGESTS = "digests"
        private const val CHANNEL = "downloads"
        private const val DONE_OFFSET = 10_000
    }
}
