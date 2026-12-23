package com.phoneuse.elder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import kotlin.math.sqrt

/**
 * 100% on-device offline speech-to-text powered by `sherpa-onnx`.
 *
 * - Default: Built-in `SenseVoice-Small-int8` extracted once from `assets/sherpa-onnx/sense-voice/` to `filesDir`
 *   (passing `assetManager = null` avoids duplicating 230 MB in native JNI `AAsset` memory and keeps latency ~0.25s).
 * - Optional downloaded models: MediaTek `Breeze-ASR-26` (Taiwanese Hokkien + Mandarin) or `Breeze-ASR-25`
 *   (Taiwanese Mandarin + code-switching), loaded via `OfflineWhisperModelConfig` (`language = "zh"`,
 *   `task = "transcribe"`, `numThreads = 4`) exactly as specified in the architecture guide.
 * - Audio never leaves the phone.
 */
object SherpaOfflineAsr {
    private const val TAG = "SherpaOfflineAsr"
    const val SAMPLE_RATE = 16_000
    /** Sherpa-ONNX Whisper requires windows strictly shorter than 30.0s (<= 28.5s max). */
    private const val MAX_RECORD_SECONDS = 28

    private val mutex = Mutex()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var loadedChoice: OfflineAsrChoice? = null
    private var loadedLanguage: ElderLanguage? = null
    private var recognizer: OfflineRecognizer? = null

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private val _loadingMessage = MutableStateFlow<String?>(null)
    val loadingMessage: StateFlow<String?> = _loadingMessage.asStateFlow()

    fun modelsRoot(context: Context): File = File(context.applicationContext.filesDir, "sherpa-models")

    fun modelDir(context: Context, choice: OfflineAsrChoice): File =
        File(modelsRoot(context), choice.dirName)

    /** Checks whether [choice]'s required `.onnx` and `tokens.txt` files are present on disk. */
    fun isModelDownloaded(context: Context, choice: OfflineAsrChoice): Boolean {
        if (choice == OfflineAsrChoice.SENSE_VOICE_BUILTIN) return true
        val dir = modelDir(context, choice)
        val enc = File(dir, "encoder.onnx")
        val dec = File(dir, "decoder.onnx")
        val tok = File(dir, "tokens.txt")
        return enc.isFile && enc.length() > 100_000_000L &&
            dec.isFile && dec.length() > 100_000_000L &&
            tok.isFile && tok.length() > 10_000L
    }

    /** Preloads the configured offline recognizer in the background so the first push-to-talk has zero startup lag. */
    fun preloadAsync(context: Context) {
        val app = context.applicationContext
        bgScope.launch {
            runCatching { ensureLoaded(app) }
                .onFailure { Log.e(TAG, "Failed to preload offline ASR", it) }
        }
    }

    /** Reloads recognizer when the user switches between SenseVoice and Breeze-ASR in settings. */
    suspend fun reload(context: Context) = mutex.withLock {
        releaseUnlocked()
        ensureLoadedUnlocked(context.applicationContext)
    }

    suspend fun ensureLoaded(context: Context): OfflineRecognizer = mutex.withLock {
        ensureLoadedUnlocked(context.applicationContext)
    }

    private suspend fun ensureLoadedUnlocked(app: Context): OfflineRecognizer = withContext(Dispatchers.IO) {
        val cfg = ElderConfigStore.current(app)
        val desired = cfg.asrChoice
        val desiredLang = cfg.language
        val effective = if (isModelDownloaded(app, desired)) desired else OfflineAsrChoice.SENSE_VOICE_BUILTIN
        recognizer?.let { existing ->
            val langMatches = effective != OfflineAsrChoice.SENSE_VOICE_BUILTIN || loadedLanguage == desiredLang
            if (loadedChoice == effective && langMatches) return@withContext existing
        }
        releaseUnlocked()
        _ready.value = false
        _loadingMessage.value = when (effective) {
            OfflineAsrChoice.SENSE_VOICE_BUILTIN -> "正在準備內建離線語音引擎…"
            OfflineAsrChoice.BREEZE_ASR_26_TAIGI -> "正在載入聯發科國台語模型（首次約需 5～10 秒）…"
            OfflineAsrChoice.BREEZE_ASR_25_TW -> "正在載入聯發科台灣口音模型（首次約需 5～10 秒）…"
        }
        try {
            val rec = when (effective) {
                OfflineAsrChoice.SENSE_VOICE_BUILTIN -> buildSenseVoiceRecognizer(app, desiredLang)
                OfflineAsrChoice.BREEZE_ASR_26_TAIGI,
                OfflineAsrChoice.BREEZE_ASR_25_TW -> {
                    try {
                        buildWhisperRecognizer(app, effective)
                    } catch (e: Throwable) {
                        Log.e(TAG, "Whisper model failed to load, falling back to built-in SenseVoice", e)
                        ElderConfigStore.update(app) { it.copy(asrChoice = OfflineAsrChoice.SENSE_VOICE_BUILTIN) }
                        buildSenseVoiceRecognizer(app, desiredLang)
                    }
                }
            }
            recognizer = rec
            loadedChoice = ElderConfigStore.current(app).asrChoice.let {
                if (isModelDownloaded(app, it)) it else OfflineAsrChoice.SENSE_VOICE_BUILTIN
            }
            loadedLanguage = desiredLang
            _ready.value = true
            rec
        } finally {
            _loadingMessage.value = null
        }
    }

    private fun buildSenseVoiceRecognizer(app: Context, elderLanguage: ElderLanguage): OfflineRecognizer {
        val dir = modelDir(app, OfflineAsrChoice.SENSE_VOICE_BUILTIN).apply { mkdirs() }
        val modelFile = copyAssetOnce(app, "sherpa-onnx/sense-voice/model.int8.onnx", File(dir, "model.int8.onnx"))
        val tokensFile = copyAssetOnce(app, "sherpa-onnx/sense-voice/tokens.txt", File(dir, "tokens.txt"))

        val svConfig = OfflineSenseVoiceModelConfig().apply {
            model = modelFile.absolutePath
            language = elderLanguage.senseVoiceCode // "" = auto-detect zh/en/yue; "ja" = Japanese
            useInverseTextNormalization = true
        }
        val modelConfig = OfflineModelConfig().apply {
            senseVoice = svConfig
            tokens = tokensFile.absolutePath
            numThreads = 4
            provider = "cpu"
            debug = false
        }
        val recConfig = OfflineRecognizerConfig().apply {
            featConfig = FeatureConfig().apply {
                sampleRate = SAMPLE_RATE
                featureDim = 80
            }
            this.modelConfig = modelConfig
            decodingMethod = "greedy_search"
        }
        return OfflineRecognizer(null, recConfig)
    }

    private fun buildWhisperRecognizer(app: Context, choice: OfflineAsrChoice): OfflineRecognizer {
        val dir = modelDir(app, choice)
        val encoderFile = File(dir, "encoder.onnx")
        val decoderFile = File(dir, "decoder.onnx")
        val tokensFile = File(dir, "tokens.txt")
        val whisperConfig = OfflineWhisperModelConfig().apply {
            encoder = encoderFile.absolutePath
            decoder = decoderFile.absolutePath
            language = "zh"
            task = "transcribe"
        }
        val modelConfig = OfflineModelConfig().apply {
            whisper = whisperConfig
            tokens = tokensFile.absolutePath
            numThreads = 4
            provider = "cpu"
            debug = false
        }
        val recConfig = OfflineRecognizerConfig().apply {
            featConfig = FeatureConfig().apply {
                sampleRate = SAMPLE_RATE
                featureDim = 80
            }
            this.modelConfig = modelConfig
            decodingMethod = "greedy_search"
        }
        return OfflineRecognizer(null, recConfig)
    }

    private fun copyAssetOnce(app: Context, assetPath: String, dest: File): File {
        if (dest.isFile && dest.length() > 1024L) return dest
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        app.assets.open(assetPath).use { input ->
            FileOutputStream(tmp).use { output ->
                input.copyTo(output, bufferSize = 256 * 1024)
                output.fd.sync()
            }
        }
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        return dest
    }

    /** Transcribes 16 kHz mono normalized PCM samples `[-1.0f, 1.0f]` completely offline (or via Yating when configured). */
    suspend fun transcribe(context: Context, samples: FloatArray): String = withContext(Dispatchers.IO) {
        if (samples.size < SAMPLE_RATE / 5) return@withContext ""
        // Cap to 28.5 seconds so Whisper models never truncate silently at 30.000s
        val maxSamples = (SAMPLE_RATE * 28.5).toInt()
        val clipped = if (samples.size > maxSamples) samples.copyOf(maxSamples) else samples
        val app = context.applicationContext
        mutex.withLock {
            val cfg = ElderConfigStore.current(app)
            val pipeline = cfg.language.yatingPipeline
            val isJapanese = cfg.language == ElderLanguage.JA
            if (cfg.yatingFirst && cfg.yatingApiKey.isNotBlank()) {
                val cloud = YatingAsr.transcribe(cfg.yatingApiKey, clipped, pipeline)
                if (!cloud.isNullOrBlank()) return@withLock cleanTranscript(cloud)
                Log.i(TAG, "Yating-first failed or empty, falling back to on-device engines")
            }
            val rec = ensureLoadedUnlocked(app)
            val primary = decodeWith(rec, clipped)
            val isSense = loadedChoice == OfflineAsrChoice.SENSE_VOICE_BUILTIN
            if (cfg.hybridAsr && isSense && looksUnreliable(primary, clipped.size, isJapanese)) {
                Log.i(TAG, "SenseVoice result unreliable (lang=${primary.lang}, text='${primary.text}')")
                // 1) Yating cloud (fast, Taiwan/Japanese pipeline) when a key is configured and network works
                if (cfg.yatingApiKey.isNotBlank() && !cfg.yatingFirst) {
                    val cloud = YatingAsr.transcribe(cfg.yatingApiKey, clipped, pipeline)
                    if (!cloud.isNullOrBlank()) return@withLock cleanTranscript(cloud)
                }
                // 2) Downloaded Breeze (offline, slower; Chinese/Taiwanese only)
                if (!isJapanese) {
                    val backup = backupChoice(app)
                    if (backup != null) {
                        val second = runCatching { decodeWith(ensureBackupUnlocked(app, backup), clipped) }
                            .onFailure { Log.e(TAG, "Backup ASR failed", it) }
                            .getOrNull()
                        scheduleBackupRelease()
                        if (second != null && second.text.isNotBlank()) return@withLock second.text
                    }
                }
            }
            primary.text
        }
    }

    private class Decoded(val text: String, val lang: String)

    private fun decodeWith(rec: OfflineRecognizer, samples: FloatArray): Decoded {
        val stream = rec.createStream()
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            rec.decode(stream)
            val r = rec.getResult(stream)
            return Decoded(cleanTranscript(r.text), r.lang.orEmpty().replace(Regex("""[<|>]"""), "").lowercase())
        } finally {
            runCatching { stream.release() }
        }
    }

    // ---- Hybrid backup (Breeze) ----
    private var backupRecognizer: OfflineRecognizer? = null
    private var backupLoaded: OfflineAsrChoice? = null
    private var backupReleaseJob: kotlinx.coroutines.Job? = null

    /** First downloaded Breeze model (Taigi preferred), or null if none is installed. */
    private fun backupChoice(app: Context): OfflineAsrChoice? =
        listOf(OfflineAsrChoice.BREEZE_ASR_26_TAIGI, OfflineAsrChoice.BREEZE_ASR_25_TW)
            .firstOrNull { isModelDownloaded(app, it) }

    private fun ensureBackupUnlocked(app: Context, choice: OfflineAsrChoice): OfflineRecognizer {
        backupRecognizer?.let { if (backupLoaded == choice) return it }
        releaseBackupUnlocked()
        val rec = buildWhisperRecognizer(app, choice)
        backupRecognizer = rec
        backupLoaded = choice
        return rec
    }

    private fun releaseBackupUnlocked() {
        runCatching { backupRecognizer?.release() }
        backupRecognizer = null
        backupLoaded = null
    }

    /** Frees the ~2 GB Breeze model after 90 s idle so the phone does not keep it resident. */
    private fun scheduleBackupRelease() {
        backupReleaseJob?.cancel()
        backupReleaseJob = bgScope.launch {
            kotlinx.coroutines.delay(90_000)
            mutex.withLock { releaseBackupUnlocked() }
        }
    }

    /**
     * SenseVoice exposes no confidence score, so use cheap heuristics that flag likely misreads.
     * Pure function on text/lang/length so it is unit-testable.
     */
    private fun looksUnreliable(r: Decoded, sampleCount: Int, isJapanese: Boolean = false): Boolean =
        isUnreliable(r.text, r.lang, sampleCount / SAMPLE_RATE.toFloat(), isJapanese)

    internal fun isUnreliable(text: String, lang: String, seconds: Float, isJapanese: Boolean = false): Boolean {
        if (seconds < 0.8f) return false
        val t = text.filter { !it.isWhitespace() && it !in "，。？！、,.?!" }
        if (t.isEmpty()) return true
        if (isJapanese) {
            if (lang.isNotEmpty() && lang !in setOf("ja", "en")) return true
            if (Regex("[\\uac00-\\ud7af]").containsMatchIn(t)) return true
        } else {
            if (lang.isNotEmpty() && lang !in setOf("zh", "en")) return true
            if (Regex("[\\u3040-\\u30ff\\uac00-\\ud7af]").containsMatchIn(t)) return true
        }
        if (seconds >= 2f && t.length / seconds < 1.0f) return true
        if (Regex("(.)\\1{3,}").containsMatchIn(t)) return true
        return false
    }

    internal fun cleanTranscript(raw: String): String =
        raw.replace(Regex("""<\|[^|>]+\|>"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun releaseUnlocked() {
        runCatching { recognizer?.release() }
        recognizer = null
        loadedChoice = null
        loadedLanguage = null
        _ready.value = false
        releaseBackupUnlocked()
    }

    /**
     * Records 16 kHz mono PCM from the microphone.
     * - When [autoStopOnSilence] is `false` (Hold-to-Talk), keeps recording until [stopSignal] completes or 28s limit.
     * - When [autoStopOnSilence] is `true` (Tap-to-Talk / Volume-button / Unfold / Voice Confirmation), automatically
     *   stops once the elder finishes speaking (1.65s of silence after detected speech) or after [noSpeechTimeoutMs].
     */
    @SuppressLint("MissingPermission")
    suspend fun recordUtterance(
        context: Context,
        autoStopOnSilence: Boolean,
        noSpeechTimeoutMs: Long = 7_500L,
        postSpeechSilenceMs: Long = 1_650L,
        onRmsLevel: (Float) -> Unit = {},
        shouldContinue: () -> Boolean = { true },
    ): FloatArray = withContext(Dispatchers.IO) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return@withContext FloatArray(0)
        }
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(SAMPLE_RATE / 5 * 2)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2,
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord creation failed", e)
            return@withContext FloatArray(0)
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            return@withContext FloatArray(0)
        }

        val maxSamples = SAMPLE_RATE * MAX_RECORD_SECONDS
        val pcmAccumulator = ShortArray(maxSamples)
        var totalSamples = 0
        val chunk = ShortArray(1600) // 100 ms per chunk at 16 kHz

        var heardSpeech = false
        val startedAt = SystemClock.elapsedRealtime()
        var lastVoiceAt = startedAt

        try {
            record.startRecording()
            while (isActive && shouldContinue() && totalSamples < maxSamples) {
                val read = record.read(chunk, 0, chunk.size)
                if (read > 0) {
                    val copyLen = read.coerceAtMost(maxSamples - totalSamples)
                    System.arraycopy(chunk, 0, pcmAccumulator, totalSamples, copyLen)
                    totalSamples += copyLen

                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val norm = chunk[i] / 32768.0
                        sumSq += norm * norm
                    }
                    val rms = sqrt(sumSq / read).toFloat()
                    onRmsLevel((rms * 8f).coerceIn(0f, 1f))

                    val now = SystemClock.elapsedRealtime()
                    // Adaptive speech threshold (~0.018 RMS ~ normal elder speaking voice)
                    if (rms >= 0.018f) {
                        heardSpeech = true
                        lastVoiceAt = now
                    }
                    if (autoStopOnSilence) {
                        if (heardSpeech && now - lastVoiceAt >= postSpeechSilenceMs) {
                            break
                        }
                        if (!heardSpeech && now - startedAt >= noSpeechTimeoutMs) {
                            break
                        }
                    }
                } else {
                    delay(15)
                }
            }
        } finally {
            onRmsLevel(0f)
            runCatching { record.stop() }
            runCatching { record.release() }
        }

        if (autoStopOnSilence && !heardSpeech) {
            return@withContext FloatArray(0)
        }

        FloatArray(totalSamples) { i -> pcmAccumulator[i] / 32768.0f }
    }
}

/**
 * Resumable background downloader for optional MediaTek `Breeze-ASR-26` (Taigi+Mandarin) and `Breeze-ASR-25`
 * 1.77 GB models into `filesDir/sherpa-models/`, avoiding APK bloating and `AssetManager` limits.
 */
object ElderModelDownloader {
    sealed interface Status {
        data object Idle : Status
        data class Downloading(
            val choice: OfflineAsrChoice,
            val fileLabel: String,
            val percent: Int,
            val downloadedMb: Int,
            val totalMb: Int,
        ) : Status
        data class Completed(val choice: OfflineAsrChoice) : Status
        data class Error(val choice: OfflineAsrChoice, val message: String) : Status
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    private val _status = MutableStateFlow<Status>(Status.Idle)
    val status: StateFlow<Status> = _status.asStateFlow()

    fun startDownload(context: Context, http: OkHttpClient, choice: OfflineAsrChoice) {
        if (!choice.isWhisper || activeJob?.isActive == true) return
        val app = context.applicationContext
        activeJob = scope.launch {
            try {
                val dir = SherpaOfflineAsr.modelDir(app, choice).apply { mkdirs() }
                val items = listOf(
                    Triple("字典檔 (1/3)", choice.tokensUrl!!, File(dir, "tokens.txt")),
                    Triple("編碼器模型 (2/3)", choice.encoderUrl!!, File(dir, "encoder.onnx")),
                    Triple("解碼器模型 (3/3)", choice.decoderUrl!!, File(dir, "decoder.onnx")),
                )
                var completedBytesAll = 0L
                val estimatedTotalBytes = choice.approxSizeMb.toLong() * 1024L * 1024L

                for ((label, url, target) in items) {
                    completedBytesAll += downloadFileResumable(
                        http = http,
                        url = url,
                        dest = target,
                        onProgress = { currentFileBytes ->
                            val sum = completedBytesAll + currentFileBytes
                            val pct = ((sum * 100L) / estimatedTotalBytes.coerceAtLeast(1L)).toInt().coerceIn(0, 99)
                            _status.value = Status.Downloading(
                                choice = choice,
                                fileLabel = label,
                                percent = pct,
                                downloadedMb = (sum / (1024L * 1024L)).toInt(),
                                totalMb = choice.approxSizeMb,
                            )
                        },
                    )
                }
                ElderConfigStore.update(app) { it.copy(asrChoice = choice) }
                SherpaOfflineAsr.reload(app)
                _status.value = Status.Completed(choice)
            } catch (e: CancellationException) {
                _status.value = Status.Idle
                throw e
            } catch (e: Exception) {
                _status.value = Status.Error(choice, e.message ?: "下載失敗，請檢查網路與儲存空間")
            }
        }
    }

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        _status.value = Status.Idle
    }

    fun deleteModel(context: Context, choice: OfflineAsrChoice) {
        if (choice == OfflineAsrChoice.SENSE_VOICE_BUILTIN) return
        cancel()
        val app = context.applicationContext
        runCatching { SherpaOfflineAsr.modelDir(app, choice).deleteRecursively() }
        if (ElderConfigStore.current(app).asrChoice == choice) {
            ElderConfigStore.update(app) { it.copy(asrChoice = OfflineAsrChoice.SENSE_VOICE_BUILTIN) }
            SherpaOfflineAsr.preloadAsync(app)
        }
        _status.value = Status.Idle
    }

    private fun downloadFileResumable(
        http: OkHttpClient,
        url: String,
        dest: File,
        onProgress: (Long) -> Unit,
    ): Long {
        if (dest.isFile && dest.length() > 10_000L && !File(dest.parentFile, "${dest.name}.part").exists()) {
            onProgress(dest.length())
            return dest.length()
        }
        val part = File(dest.parentFile, "${dest.name}.part")
        val existing = if (part.isFile) part.length() else 0L
        val reqBuilder = Request.Builder().url(url)
        if (existing > 0L) {
            reqBuilder.header("Range", "bytes=$existing-")
        }
        http.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 416) {
                throw IllegalStateException("HTTP ${resp.code}")
            }
            if (resp.code == 416 && part.isFile) {
                part.renameTo(dest)
                return dest.length()
            }
            val append = resp.code == 206 && existing > 0L
            var written = if (append) existing else 0L
            val body = resp.body ?: throw IllegalStateException("空白回應")
            body.byteStream().use { input ->
                FileOutputStream(part, append).use { out ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        onProgress(written)
                    }
                    out.fd.sync()
                }
            }
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
            return dest.length()
        }
    }
}
