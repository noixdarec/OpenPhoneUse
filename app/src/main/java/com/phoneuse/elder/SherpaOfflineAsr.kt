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
 * 100% on-device offline speech-to-text:
 * - Default: Built-in `SenseVoice-Small-int8` (`sherpa-onnx`, ~0.25s ultra-low latency).
 * - Optional downloaded models: MediaTek `Breeze-ASR-26` (Taiwanese Hokkien + Mandarin) or `Breeze-ASR-25`
 *   in `whisper.cpp` GGML `Q5_0` format (~1.03 GB) with dynamic `audio_ctx` encoder window trimming (~2.5–3.5x faster
 *   on short voice commands than full 30-second ONNX Whisper).
 * - Automatically purges any legacy 1.77 GB ONNX Whisper files (`encoder.onnx`, `decoder.onnx`, `tokens.txt`) from
 *   earlier versions on startup to reclaim phone storage.
 */
object SherpaOfflineAsr {
    private const val TAG = "SherpaOfflineAsr"
    const val SAMPLE_RATE = 16_000
    const val GGML_FILENAME = "ggml-model-q5_0.bin"
    /** Whisper requires windows strictly shorter than 30.0s (<= 28.5s max). */
    private const val MAX_RECORD_SECONDS = 28

    private val LEGACY_WHISPER_ONNX_FILES = listOf(
        "encoder.onnx",
        "encoder.onnx.part",
        "decoder.onnx",
        "decoder.onnx.part",
        "tokens.txt",
        "tokens.txt.part",
    )

    private val mutex = Mutex()
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var loadedChoice: OfflineAsrChoice? = null
    private var loadedLanguage: ElderLanguage? = null
    private var recognizer: OfflineRecognizer? = null

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private val _loadingMessage = MutableStateFlow<String?>(null)
    val loadingMessage: StateFlow<String?> = _loadingMessage.asStateFlow()

    /** Non-zero MB freed during this session if legacy 1.77 GB ONNX files were auto-cleaned on startup. */
    private val _purgedLegacyMb = MutableStateFlow(0)
    val purgedLegacyMb: StateFlow<Int> = _purgedLegacyMb.asStateFlow()

    fun consumePurgedLegacyNotice() {
        _purgedLegacyMb.value = 0
    }

    fun modelsRoot(context: Context): File = File(context.applicationContext.filesDir, "sherpa-models")

    fun modelDir(context: Context, choice: OfflineAsrChoice): File =
        File(modelsRoot(context), choice.dirName)

    fun ggmlModelFile(context: Context, choice: OfflineAsrChoice): File =
        File(modelDir(context, choice), GGML_FILENAME)

    /**
     * Deletes obsolete 1.77 GB ONNX Whisper files (`encoder.onnx`, `decoder.onnx`, `tokens.txt` and `.part` files)
     * inside `breeze-asr-26` and `breeze-asr-25` while preserving built-in `sense-voice` and new `ggml-model-q5_0.bin`.
     * Returns total bytes freed.
     */
    internal fun purgeLegacyWhisperOnnxInRoot(root: File): Long {
        if (!root.isDirectory) return 0L
        var freed = 0L
        for (choice in OfflineAsrChoice.entries) {
            if (!choice.isWhisper) continue
            val dir = File(root, choice.dirName)
            if (!dir.isDirectory) continue
            for (name in LEGACY_WHISPER_ONNX_FILES) {
                val f = File(dir, name)
                if (f.isFile) {
                    val len = f.length()
                    if (runCatching { f.delete() }.getOrDefault(false)) {
                        freed += len
                    }
                }
            }
        }
        return freed
    }

    fun purgeLegacyWhisperOnnx(context: Context): Long {
        val app = context.applicationContext
        val freed = purgeLegacyWhisperOnnxInRoot(modelsRoot(app))
        if (freed > 0L) {
            val mb = (freed / (1024L * 1024L)).toInt().coerceAtLeast(1)
            Log.i(TAG, "Auto-purged legacy ONNX Whisper files: freed $mb MB ($freed bytes)")
            _purgedLegacyMb.value = mb
        }
        return freed
    }

    /** Checks whether [choice]'s required model file is completely downloaded on disk. */
    fun isModelDownloaded(context: Context, choice: OfflineAsrChoice): Boolean {
        if (choice == OfflineAsrChoice.SENSE_VOICE_BUILTIN) return true
        val dir = modelDir(context, choice)
        val ggml = File(dir, GGML_FILENAME)
        val part = File(dir, "$GGML_FILENAME.part")
        return ggml.isFile && ggml.length() > 500_000_000L && !part.exists()
    }

    /** Returns the preferred downloaded Breeze model (or the other downloaded Breeze variant as fallback), or null. */
    fun activeBreezeChoice(context: Context, cfg: ElderConfig = ElderConfigStore.current(context)): OfflineAsrChoice? {
        val preferred = cfg.breezeModel.takeIf { it.isWhisper } ?: OfflineAsrChoice.BREEZE_ASR_26_TAIGI
        if (isModelDownloaded(context, preferred)) return preferred
        return listOf(OfflineAsrChoice.BREEZE_ASR_26_TAIGI, OfflineAsrChoice.BREEZE_ASR_25_TW)
            .firstOrNull { isModelDownloaded(context, it) }
    }

    /** Picks the highest-priority enabled on-device engine to keep warm in memory. */
    private fun primaryOfflineChoice(app: Context, cfg: ElderConfig): OfflineAsrChoice {
        val isJapanese = cfg.language == ElderLanguage.JA
        for (entry in cfg.asrEngines) {
            if (!entry.enabled) continue
            when (entry.id) {
                AsrEngineId.SENSE_VOICE -> return OfflineAsrChoice.SENSE_VOICE_BUILTIN
                AsrEngineId.BREEZE -> {
                    if (!isJapanese) {
                        val breeze = activeBreezeChoice(app, cfg)
                        if (breeze != null) return breeze
                    }
                }
                AsrEngineId.YATING -> Unit // Cloud engine, not preloaded on-device
            }
        }
        return OfflineAsrChoice.SENSE_VOICE_BUILTIN
    }

    /** Purges any obsolete 1.77 GB ONNX files and preloads the configured offline recognizer in the background. */
    fun preloadAsync(context: Context) {
        val app = context.applicationContext
        bgScope.launch {
            runCatching { purgeLegacyWhisperOnnx(app) }
                .onFailure { Log.w(TAG, "Legacy ONNX cleanup check failed", it) }
            runCatching { ensureLoaded(app) }
                .onFailure { Log.e(TAG, "Failed to preload offline ASR", it) }
        }
    }

    /** Reloads recognizer when the user changes ASR engine order, language, or downloaded models in settings. */
    suspend fun reload(context: Context) = mutex.withLock {
        releaseUnlocked()
        ensureLoadedUnlocked(context.applicationContext)
    }

    suspend fun ensureLoaded(context: Context) = mutex.withLock {
        ensureLoadedUnlocked(context.applicationContext)
    }

    private suspend fun ensureLoadedUnlocked(app: Context) = withContext(Dispatchers.IO) {
        val cfg = ElderConfigStore.current(app)
        val desiredLang = cfg.language
        val effective = primaryOfflineChoice(app, cfg)
        val langMatches = effective != OfflineAsrChoice.SENSE_VOICE_BUILTIN || loadedLanguage == desiredLang
        if (_ready.value && loadedChoice == effective && langMatches) {
            if (effective == OfflineAsrChoice.SENSE_VOICE_BUILTIN && recognizer != null) return@withContext
            if (effective.isWhisper) return@withContext
        }
        releaseUnlocked()
        _ready.value = false
        _loadingMessage.value = when (effective) {
            OfflineAsrChoice.SENSE_VOICE_BUILTIN -> "正在準備內建離線語音引擎…"
            OfflineAsrChoice.BREEZE_ASR_26_TAIGI -> "正在載入聯發科國台語 Q5_0 極速模型…"
            OfflineAsrChoice.BREEZE_ASR_25_TW -> "正在載入聯發科台灣口音 Q5_0 極速模型…"
        }
        try {
            when (effective) {
                OfflineAsrChoice.SENSE_VOICE_BUILTIN -> {
                    recognizer = buildSenseVoiceRecognizer(app, desiredLang)
                    loadedChoice = OfflineAsrChoice.SENSE_VOICE_BUILTIN
                }
                OfflineAsrChoice.BREEZE_ASR_26_TAIGI,
                OfflineAsrChoice.BREEZE_ASR_25_TW -> {
                    val ok = runCatching { WhisperCppAsr.ensureLoaded(ggmlModelFile(app, effective)) }.getOrDefault(false)
                    if (ok) {
                        loadedChoice = effective
                    } else {
                        Log.e(TAG, "whisper.cpp model failed to load, falling back to built-in SenseVoice")
                        recognizer = buildSenseVoiceRecognizer(app, desiredLang)
                        loadedChoice = OfflineAsrChoice.SENSE_VOICE_BUILTIN
                    }
                }
            }
            loadedLanguage = desiredLang
            _ready.value = true
        } finally {
            _loadingMessage.value = null
        }
    }

    private fun ensureSenseVoiceUnlocked(app: Context, desiredLang: ElderLanguage): OfflineRecognizer {
        val current = recognizer
        if (current != null && loadedLanguage == desiredLang) return current
        runCatching { current?.release() }
        val built = buildSenseVoiceRecognizer(app, desiredLang)
        recognizer = built
        loadedLanguage = desiredLang
        return built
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

    /**
     * Transcribes 16 kHz mono normalized PCM samples `[-1.0f, 1.0f]` following the user's ordered
     * [ElderConfig.asrEngines] list. Falls back to the next enabled engine when an engine is
     * unavailable/offline/blank, or when SenseVoice produces an unreliable result.
     */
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
            val activeBreeze = if (isJapanese) null else activeBreezeChoice(app, cfg)
            val hasYating = cfg.yatingApiKey.isNotBlank()
            val primaryOffline = primaryOfflineChoice(app, cfg)

            val enabledList = cfg.asrEngines.filter { it.enabled }
            val runOrder = if (enabledList.isNotEmpty()) enabledList else listOf(AsrEngineEntry(AsrEngineId.SENSE_VOICE, true))

            var fallbackText = ""
            var triedSenseVoice = false

            for (idx in runOrder.indices) {
                val entry = runOrder[idx]
                when (entry.id) {
                    AsrEngineId.YATING -> {
                        if (!hasYating) continue
                        val cloud = YatingAsr.transcribe(cfg.yatingApiKey, clipped, pipeline)
                        if (!cloud.isNullOrBlank()) return@withLock cleanTranscript(cloud)
                        Log.i(TAG, "Yating ASR returned blank/failed, trying next enabled engine")
                    }

                    AsrEngineId.BREEZE -> {
                        if (activeBreeze == null) continue
                        val text = runCatching {
                            WhisperCppAsr.transcribe(ggmlModelFile(app, activeBreeze), clipped, "zh")
                        }.onFailure { Log.e(TAG, "Breeze whisper.cpp ASR failed", it) }.getOrNull()
                        if (primaryOffline == OfflineAsrChoice.SENSE_VOICE_BUILTIN) {
                            scheduleBackupRelease()
                        }
                        if (!text.isNullOrBlank()) return@withLock text
                        Log.i(TAG, "Breeze ASR returned blank/failed, trying next enabled engine")
                    }

                    AsrEngineId.SENSE_VOICE -> {
                        triedSenseVoice = true
                        val rec = ensureSenseVoiceUnlocked(app, cfg.language)
                        val primary = decodeWith(rec, clipped)
                        val hasNextUsable = runOrder.drop(idx + 1).any { next ->
                            when (next.id) {
                                AsrEngineId.YATING -> hasYating
                                AsrEngineId.BREEZE -> activeBreeze != null
                                AsrEngineId.SENSE_VOICE -> false
                            }
                        }
                        if (primary.text.isNotBlank()) {
                            if (hasNextUsable && looksUnreliable(primary, clipped.size, isJapanese)) {
                                Log.i(TAG, "SenseVoice result unreliable (lang=${primary.lang}, text='${primary.text}'), trying next engine")
                                if (fallbackText.isBlank()) fallbackText = primary.text
                            } else {
                                return@withLock primary.text
                            }
                        }
                    }
                }
            }

            if (fallbackText.isNotBlank()) return@withLock fallbackText
            if (!triedSenseVoice) {
                // Offline safety net: never leave the elder stranded if cloud/Breeze fails.
                val rec = ensureSenseVoiceUnlocked(app, cfg.language)
                return@withLock decodeWith(rec, clipped).text
            }
            ""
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

    // ---- Idle memory release for Breeze when it is not the primary on-device engine ----
    private var backupReleaseJob: kotlinx.coroutines.Job? = null

    /** Frees the ~2 GB Breeze whisper.cpp context after 90 s idle when SenseVoice is the primary on-device engine. */
    private fun scheduleBackupRelease() {
        backupReleaseJob?.cancel()
        backupReleaseJob = bgScope.launch {
            kotlinx.coroutines.delay(90_000)
            mutex.withLock {
                if (loadedChoice == OfflineAsrChoice.SENSE_VOICE_BUILTIN) {
                    runCatching { WhisperCppAsr.release() }
                }
            }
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

    private suspend fun releaseUnlocked() {
        backupReleaseJob?.cancel()
        runCatching { recognizer?.release() }
        recognizer = null
        runCatching { WhisperCppAsr.release() }
        loadedChoice = null
        loadedLanguage = null
        _ready.value = false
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
 * `whisper.cpp` GGML `Q5_0` (~1.03 GB) models into `filesDir/sherpa-models/`.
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
        val url = choice.ggmlUrl
        if (!choice.isWhisper || url.isNullOrBlank() || activeJob?.isActive == true) return
        val app = context.applicationContext
        activeJob = scope.launch {
            try {
                // Reclaim any lingering 1.77 GB ONNX files before writing the new 1.03 GB GGML file.
                runCatching { SherpaOfflineAsr.purgeLegacyWhisperOnnx(app) }
                val dir = SherpaOfflineAsr.modelDir(app, choice).apply { mkdirs() }
                val target = File(dir, SherpaOfflineAsr.GGML_FILENAME)
                val estimatedTotalBytes = choice.approxSizeMb.toLong() * 1024L * 1024L

                downloadFileResumable(
                    http = http,
                    url = url,
                    dest = target,
                    onProgress = { currentFileBytes ->
                        val pct = ((currentFileBytes * 100L) / estimatedTotalBytes.coerceAtLeast(1L)).toInt().coerceIn(0, 99)
                        _status.value = Status.Downloading(
                            choice = choice,
                            fileLabel = "GGML Q5_0 模型檔",
                            percent = pct,
                            downloadedMb = (currentFileBytes / (1024L * 1024L)).toInt(),
                            totalMb = choice.approxSizeMb,
                        )
                    },
                )
                ElderConfigStore.update(app) { cur ->
                    val updatedEngines = cur.asrEngines.map { entry ->
                        if (entry.id == AsrEngineId.BREEZE) entry.copy(enabled = true) else entry
                    }
                    cur.copy(breezeModel = choice, asrEngines = updatedEngines)
                }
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
        scope.launch {
            runCatching { WhisperCppAsr.release() }
            runCatching { SherpaOfflineAsr.modelDir(app, choice).deleteRecursively() }
            SherpaOfflineAsr.preloadAsync(app)
            _status.value = Status.Idle
        }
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
