package com.lilithivey.ember

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Voice in: push-to-talk recording, transcribed on-device by Whisper
 * (sherpa-onnx int8) once the user downloads a model they picked.
 * No Whisper model yet? Android's SpeechRecognizer fills in, with
 * the caveat that it may phone home depending on the device — the
 * UI says so instead of pretending otherwise.
 *
 * Model sizes below are the actual int8 file trios from the
 * csukuangfj Hugging Face exports (encoder+decoder+tokens), verified
 * Dec 19, 2026. Tiny is not that tiny; the decoder sees to that.
 */
enum class WhisperModel(
    val id: String,
    val label: String,
    val sizeMb: Int,
    val tradeoff: String,
    val files: List<String>
) {
    TINY(
        "tiny", "Tiny", 104, "Fastest, roughest. Fine for short commands in a quiet room.",
        listOf("tiny-encoder.int8.onnx", "tiny-decoder.int8.onnx", "tiny-tokens.txt")
    ),
    BASE(
        "base", "Base", 161, "The sensible default. Noticeably better, still quick.",
        listOf("base-encoder.int8.onnx", "base-decoder.int8.onnx", "base-tokens.txt")
    ),
    SMALL(
        "small", "Small", 375, "Best accuracy here, slowest, hungriest. For dictation you care about.",
        listOf("small-encoder.int8.onnx", "small-decoder.int8.onnx", "small-tokens.txt")
    );

    fun urlFor(file: String): String =
        "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-$id/resolve/main/$file?download=true"

    companion object {
        fun byId(id: String): WhisperModel = entries.firstOrNull { it.id == id } ?: BASE
    }
}

class VoiceStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("voice", Context.MODE_PRIVATE)
    private val root = File(context.filesDir, "whisper").apply { mkdirs() }

    var selected: WhisperModel
        get() = WhisperModel.byId(prefs.getString("model", "base") ?: "base")
        set(v) = prefs.edit().putString("model", v.id).apply()

    fun dir(model: WhisperModel): File = File(root, model.id).apply { mkdirs() }

    fun isDownloaded(model: WhisperModel): Boolean =
        model.files.all { File(dir(model), it).let { f -> f.exists() && f.length() > 1000 } }

    fun downloadedModels(): List<WhisperModel> = WhisperModel.entries.filter { isDownloaded(it) }

    fun delete(model: WhisperModel) {
        dir(model).deleteRecursively()
    }

    private val _progress = MutableStateFlow<Float?>(null)
    val progress: StateFlow<Float?> = _progress.asStateFlow()
    private val _downloading = MutableStateFlow<WhisperModel?>(null)
    val downloading: StateFlow<WhisperModel?> = _downloading.asStateFlow()

    // Downloading itself lives in the foreground service now
    // (Downloads.kt); the store just mirrors its state for the UI.
    internal fun setDownloadState(model: WhisperModel?, progress: Float?) {
        _downloading.value = model
        _progress.value = progress
    }

}

/** Records 16 kHz mono float PCM. Push-to-talk, capped at 60 s —
 *  Whisper's window and everyone's patience agree on that. */
class VoiceRecorder {
    @Volatile private var recording = false
    private var thread: Thread? = null
    private val samples = mutableListOf<Float>()

    val isRecording: Boolean get() = recording

    fun start(): Boolean {
        if (recording) return false
        val minBuf = AudioRecord.getMinBufferSize(
            16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT
        )
        if (minBuf <= 0) return false
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT,
                maxOf(minBuf, 16000 * 4)
            )
        } catch (_: SecurityException) {
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release(); return false
        }
        synchronized(samples) { samples.clear() }
        recording = true
        thread = Thread {
            val buf = FloatArray(1600)
            try {
                recorder.startRecording()
                while (recording) {
                    val n = recorder.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                    if (n > 0) synchronized(samples) {
                        for (i in 0 until n) samples.add(buf[i])
                        if (samples.size >= 16000 * 60) recording = false
                    }
                }
            } catch (_: Throwable) {
                // Mic yanked mid-record. Keep what we have.
            } finally {
                runCatching { recorder.stop() }
                recorder.release()
            }
        }.apply { isDaemon = true; start() }
        return true
    }

    /** Stop and return samples (may be empty if nothing was heard). */
    fun stop(): FloatArray {
        recording = false
        thread?.join(1500)
        thread = null
        return synchronized(samples) { samples.toFloatArray() }
    }
}

object WhisperTranscriber {
    private var recognizer: OfflineRecognizer? = null
    private var loadedModel: WhisperModel? = null

    /** Load on tap, release after: Whisper + Gemma E2B coexisting in
     *  RAM on a midrange phone is a negotiation, not a given. */
    @Synchronized
    fun transcribe(store: VoiceStore, model: WhisperModel, samples: FloatArray): String {
        require(samples.size > 1600) { "Too short — hold the mic and actually say something." }
        if (recognizer == null || loadedModel != model) {
            runCatching { recognizer?.release() }
            val dir = store.dir(model)
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = File(dir, model.files[0]).absolutePath,
                        decoder = File(dir, model.files[1]).absolutePath,
                        // Explicit language: auto-detect on a 2-second
                        // clip guesses creatively. English default;
                        // multilingual weights still translate if asked
                        // in text. tailPaddings -1 = auto; 0 gives
                        // empty transcripts, which is a fun bug to
                        // never ship.
                        language = "en",
                        task = "transcribe",
                        tailPaddings = -1
                    ),
                    tokens = File(dir, model.files[2]).absolutePath,
                    numThreads = 4,
                    provider = "cpu",
                    modelType = "whisper"
                )
            )
            recognizer = OfflineRecognizer(assetManager = null, config = config)
            loadedModel = model
        }
        val rec = recognizer ?: error("Whisper failed to load")
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(samples, sampleRate = 16000)
            rec.decode(stream)
            return rec.getResult(stream).text.trim()
        } finally {
            runCatching { stream.release() }
        }
    }

    @Synchronized
    fun release() {
        runCatching { recognizer?.release() }
        recognizer = null
        loadedModel = null
    }
}
