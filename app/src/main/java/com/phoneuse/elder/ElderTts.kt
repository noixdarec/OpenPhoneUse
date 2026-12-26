package com.phoneuse.elder

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.phoneuse.app.ReadAloud
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Slow, crystal-clear Taiwan Mandarin TTS (`Locale.TAIWAN`, default speech rate `0.85f`) + tactile/audio cues
 * tailored for an 80+ visually impaired elder.
 */
object ElderTts {
    private const val TAG = "ElderTts"
    private var tts: TextToSpeech? = null
    @Volatile
    private var ready = false
    private val seq = AtomicInteger(0)
    private val waiters = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    data class VoiceOption(
        val name: String,
        val label: String,
        val isJapanese: Boolean,
        val isTaiwan: Boolean,
        val requiresNetwork: Boolean,
    )

    @Volatile
    private var pendingUtterance: PendingSpeech? = null

    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    private val _availableVoices = MutableStateFlow<List<VoiceOption>>(emptyList())
    val availableVoices: StateFlow<List<VoiceOption>> = _availableVoices.asStateFlow()

    private val _activeEnginePackage = MutableStateFlow("")
    val activeEnginePackage: StateFlow<String> = _activeEnginePackage.asStateFlow()

    private data class PendingSpeech(
        val text: String,
        val rate: Float,
        val pitch: Float,
        val voiceName: String,
        val japanese: Boolean,
        val id: String,
    )

    @Synchronized
    fun warmUp(context: Context) {
        if (tts != null) return
        val app = context.applicationContext
        tts = TextToSpeech(app) { status -> onInit(app, status) }
    }

    /** Re-binds to the system default TTS engine and refreshes installed voices (after changing system TTS settings). */
    @Synchronized
    fun reloadEngine(context: Context) {
        val app = context.applicationContext
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
        tts = TextToSpeech(app) { status -> onInit(app, status) }
    }

    /** Speaks [rawText] aloud in slow Taiwan Mandarin (or Japanese when configured), replacing any previous speech. */
    fun speak(context: Context, rawText: String, maxVolume: Boolean = false) {
        val clean = ReadAloud.plain(rawText).trim()
        if (clean.isEmpty()) return
        val app = context.applicationContext
        ReadAloud.stop()
        if (maxVolume) boostMediaVolumeToMax(app)
        val cfg = ElderConfigStore.current(app)
        val id = "elder-tts-${seq.incrementAndGet()}"
        enqueue(app, clean, cfg.ttsSpeechRate, cfg.ttsPitch, cfg.ttsVoiceName, cfg.effectiveTtsJapanese, id, null)
    }

    /** Speaks [rawText] and suspends until TTS finishes speaking (or [timeoutMs] elapses), so the mic never hears TTS. */
    suspend fun speakAndAwait(
        context: Context,
        rawText: String,
        maxVolume: Boolean = false,
        timeoutMs: Long = 14_000L,
    ) {
        val clean = ReadAloud.plain(rawText).trim()
        if (clean.isEmpty()) return
        val app = context.applicationContext
        ReadAloud.stop()
        if (maxVolume) boostMediaVolumeToMax(app)
        val cfg = ElderConfigStore.current(app)
        val id = "elder-tts-${seq.incrementAndGet()}"
        val deferred = CompletableDeferred<Unit>()
        enqueue(app, clean, cfg.ttsSpeechRate, cfg.ttsPitch, cfg.ttsVoiceName, cfg.effectiveTtsJapanese, id, deferred)
        withTimeoutOrNull(timeoutMs) {
            deferred.await()
        }
        waiters.remove(id)
    }

    @Synchronized
    fun stop() {
        pendingUtterance = null
        tts?.stop()
        _speaking.value = false
        val active = waiters.keys.toList()
        for (k in active) {
            waiters.remove(k)?.complete(Unit)
        }
    }

    @Synchronized
    private fun enqueue(
        app: Context,
        text: String,
        rate: Float,
        pitch: Float,
        voiceName: String,
        japanese: Boolean,
        id: String,
        deferred: CompletableDeferred<Unit>?,
    ) {
        if (deferred != null) waiters[id] = deferred
        val engine = tts
        if (engine == null) {
            pendingUtterance = PendingSpeech(text, rate, pitch, voiceName, japanese, id)
            tts = TextToSpeech(app) { status -> onInit(app, status) }
            return
        }
        if (!ready) {
            pendingUtterance = PendingSpeech(text, rate, pitch, voiceName, japanese, id)
            return
        }
        speakNow(engine, text, rate, pitch, voiceName, japanese, id)
    }

    @Synchronized
    private fun onInit(app: Context, status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TextToSpeech init failed: $status")
            ready = false
            val p = pendingUtterance
            pendingUtterance = null
            if (p != null) waiters.remove(p.id)?.complete(Unit)
            return
        }
        _activeEnginePackage.value = runCatching { engine.defaultEngine.orEmpty() }.getOrDefault("")
        val cfg = ElderConfigStore.current(app)
        configureLocaleAndAudio(engine, cfg.effectiveTtsJapanese, cfg.ttsVoiceName)
        populateAvailableVoices(engine)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _speaking.value = true
            }

            override fun onDone(utteranceId: String?) {
                _speaking.value = false
                if (utteranceId != null) waiters.remove(utteranceId)?.complete(Unit)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                _speaking.value = false
                if (utteranceId != null) waiters.remove(utteranceId)?.complete(Unit)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                _speaking.value = false
                if (utteranceId != null) waiters.remove(utteranceId)?.complete(Unit)
            }
        })
        ready = true
        val p = pendingUtterance
        pendingUtterance = null
        if (p != null) {
            speakNow(engine, p.text, p.rate, p.pitch, p.voiceName, p.japanese, p.id)
        }
    }

    private fun populateAvailableVoices(engine: TextToSpeech) {
        val rawVoices = runCatching { engine.voices?.toList().orEmpty() }.getOrDefault(emptyList())
        val relevant = rawVoices.filter { v ->
            val lang = v.locale?.language?.lowercase().orEmpty()
            val notInstalled = v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true
            !notInstalled && lang in setOf("zh", "cmn", "yue", "ja", "jpn")
        }
        val sorted = relevant.sortedWith(
            compareBy<android.speech.tts.Voice>(
                { v ->
                    val country = v.locale?.country?.uppercase().orEmpty()
                    when {
                        country in setOf("TW", "TWN") -> 0
                        v.locale?.language?.lowercase() in setOf("ja", "jpn") -> 1
                        else -> 2
                    }
                },
                { it.isNetworkConnectionRequired },
                { it.name },
            ),
        )
        var twIdx = 0
        var zhIdx = 0
        var jaIdx = 0
        _availableVoices.value = sorted.map { v ->
            val lang = v.locale?.language?.lowercase().orEmpty()
            val country = v.locale?.country?.uppercase().orEmpty()
            val isJa = lang in setOf("ja", "jpn")
            val isTw = !isJa && country in setOf("TW", "TWN")
            val num = when {
                isJa -> ++jaIdx
                isTw -> ++twIdx
                else -> ++zhIdx
            }
            val region = when {
                isJa -> "日語"
                isTw -> "台灣華語"
                country == "HK" || lang == "yue" -> "粵語"
                else -> "華語"
            }
            val lowerName = v.name.lowercase()
            val gender = when {
                "female" in lowerName || "smtf" in lowerName || lowerName.contains("-f0") -> "・女聲"
                "male" in lowerName || "smtm" in lowerName || lowerName.contains("-m0") -> "・男聲"
                else -> ""
            }
            val net = if (v.isNetworkConnectionRequired) "網路" else "離線"
            val shortCode = v.name
                .substringAfterLast("-x-", v.name)
                .removeSuffix("-local")
                .removeSuffix("-network")
                .takeLast(8)
            VoiceOption(
                name = v.name,
                label = "$region $num$gender（$shortCode・$net）",
                isJapanese = isJa,
                isTaiwan = isTw,
                requiresNetwork = v.isNetworkConnectionRequired,
            )
        }
    }

    private fun configureLocaleAndAudio(engine: TextToSpeech, japanese: Boolean, preferredVoiceName: String) {
        val candidates = if (japanese) {
            listOf(Locale.JAPAN, Locale.JAPANESE, Locale.TAIWAN)
        } else {
            listOf(Locale.TAIWAN, Locale.TRADITIONAL_CHINESE, Locale("zh", "TW"), Locale.CHINESE)
        }
        for (loc in candidates) {
            val avail = runCatching { engine.isLanguageAvailable(loc) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (avail >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = loc
                break
            }
        }
        if (preferredVoiceName.isNotBlank()) {
            runCatching {
                val matched = engine.voices?.firstOrNull { v ->
                    if (v.name != preferredVoiceName) return@firstOrNull false
                    val vLang = v.locale?.language?.lowercase().orEmpty()
                    val vIsJa = vLang in setOf("ja", "jpn")
                    vIsJa == japanese
                }
                if (matched != null) {
                    engine.voice = matched
                }
            }
        }
        runCatching {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
        }
    }

    private fun speakNow(
        engine: TextToSpeech,
        text: String,
        rate: Float,
        pitch: Float,
        voiceName: String,
        japanese: Boolean,
        id: String,
    ) {
        configureLocaleAndAudio(engine, japanese, voiceName)
        engine.setSpeechRate(rate.coerceIn(0.6f, 1.2f))
        engine.setPitch(pitch.coerceIn(0.70f, 1.35f))
        val maxLen = (TextToSpeech.getMaxSpeechInputLength() - 10).coerceAtLeast(200)
        val chunks = text.chunked(maxLen)
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        chunks.forEachIndexed { idx, part ->
            val uttId = if (idx == chunks.lastIndex) id else "$id-part-$idx"
            val mode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val res = engine.speak(part, mode, params, uttId)
            if (res == TextToSpeech.ERROR && idx == chunks.lastIndex) {
                waiters.remove(id)?.complete(Unit)
            }
        }
    }

    fun boostMediaVolumeToMax(context: Context) {
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            for (stream in listOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_ACCESSIBILITY, AudioManager.STREAM_VOICE_CALL)) {
                val max = am.getStreamMaxVolume(stream)
                if (max > 0) {
                    am.setStreamVolume(stream, max, 0)
                }
            }
        }
    }

    /** Crisp tactile + high-contrast tone cue when microphone starts listening (eyes-free confirmation). */
    fun playStartListeningCue(context: Context) {
        vibrate(context, longArrayOf(0, 70), intArrayOf(0, 220))
        playTone(ToneGenerator.TONE_PROP_BEEP, 130)
    }

    /** Gentle double pulse when microphone finishes recording and starts processing. */
    fun playStopListeningCue(context: Context) {
        vibrate(context, longArrayOf(0, 45, 55, 45), intArrayOf(0, 180, 0, 180))
        playTone(ToneGenerator.TONE_PROP_ACK, 120)
    }

    /** Strong unmistakable triple vibration + alert tone when Emergency SOS triggers. */
    fun playEmergencyCue(context: Context) {
        vibrate(context, longArrayOf(0, 220, 100, 220, 100, 320), intArrayOf(0, 255, 0, 255, 0, 255))
        playTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 300)
    }

    private fun playTone(toneType: Int, durationMs: Int) {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 90)
            tg.startTone(toneType, durationMs)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching { tg.release() }
            }, durationMs + 150L)
        }
    }

    private fun vibrate(context: Context, timings: LongArray, amplitudes: IntArray) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                vibrator.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
            }
        }
    }
}
