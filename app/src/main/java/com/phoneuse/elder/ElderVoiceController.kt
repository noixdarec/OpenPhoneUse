package com.phoneuse.elder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import com.phoneuse.agent.UserGate
import com.phoneuse.app.AppGraph
import com.phoneuse.app.AuthMode
import com.phoneuse.app.Source
import com.phoneuse.chat.MessageRole
import com.phoneuse.risk.RiskCategory
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Central eyes-free voice session controller for Elderly Mode.
 * Coordinates:
 * - Hold-to-Talk & Tap-to-Talk on the 60% main screen button
 * - Hardware Volume-Down 3-second blind trigger from any app
 * - Galaxy Z Flip 5G flip-open optional zero-touch auto-listen
 * - Offline Emergency SOS keyword interception before any cloud call
 * - Spoken progress & completion feedback via [ElderTts]
 * - Hands-free secondary voice confirmation ([ElderVoiceConfirmGate])
 */
object ElderVoiceController {
    private const val TAG = "ElderVoiceController"

    enum class Phase {
        IDLE,
        LISTENING_HOLD,
        LISTENING_AUTO,
        TRANSCRIBING,
        EXECUTING,
        CONFIRMING,
    }

    data class PendingConfirmUi(
        val prompt: String,
        val summary: String,
        val onDecision: (Boolean) -> Unit,
    )

    data class PendingQuestionUi(
        val question: String,
        val options: List<String>,
        val onSelect: (String) -> Unit,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var recordJob: Job? = null
    private var watchRunJob: Job? = null
    private val keepRecordingFlag = AtomicBoolean(false)
    private var pressStartedElapsed = 0L

    private val _phase = MutableStateFlow(Phase.IDLE)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    private val _rmsLevel = MutableStateFlow(0f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private val _statusText = MutableStateFlow("按住上方大按鈕說話\n或長按「音量下鍵 3 秒」說話")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _lastHeardText = MutableStateFlow("")
    val lastHeardText: StateFlow<String> = _lastHeardText.asStateFlow()

    private val _pendingConfirm = MutableStateFlow<PendingConfirmUi?>(null)
    val pendingConfirm: StateFlow<PendingConfirmUi?> = _pendingConfirm.asStateFlow()

    private val _pendingQuestion = MutableStateFlow<PendingQuestionUi?>(null)
    val pendingQuestion: StateFlow<PendingQuestionUi?> = _pendingQuestion.asStateFlow()

    private var elderConversationId: Long? = null

    /** Returns true while voice recording, transcribing, executing, confirming, or TTS playback is active. */
    fun isActiveOrSpeaking(): Boolean =
        _phase.value != Phase.IDLE || ElderTts.speaking.value || AppGraph.runner.running.value

    /**
     * Immediately stops all active work and cuts off TTS speech without starting a new listening session
     * (e.g., when the user folds Galaxy Z Flip shut or flips the phone face-down).
     */
    fun stopEverythingSilently(context: Context) {
        if (!isActiveOrSpeaking()) return
        Log.i(TAG, "stopEverythingSilently triggered (phase=${_phase.value}, speaking=${ElderTts.speaking.value})")
        cancelCurrentWork(resetToIdle = true)
        _statusText.value = "已停止"
    }

    private fun cancelCurrentWork(resetToIdle: Boolean) {
        ElderTts.stop()
        keepRecordingFlag.set(false)
        recordJob?.cancel()
        recordJob = null
        watchRunJob?.cancel()
        watchRunJob = null
        _pendingConfirm.value?.let { confirm ->
            _pendingConfirm.value = null
            runCatching { confirm.onDecision(false) }
        }
        _pendingQuestion.value?.let { q ->
            _pendingQuestion.value = null
            runCatching { q.onSelect("取消") }
        }
        if (AppGraph.runner.running.value) {
            AppGraph.runner.stop()
        }
        _rmsLevel.value = 0f
        if (resetToIdle) {
            _phase.value = Phase.IDLE
        }
    }

    /**
     * Called when the elder presses down on the giant "按住說話" button.
     * Supports BOTH:
     * - Classic Hold-to-Talk (hold > 450 ms, release to transcribe)
     * - Quick Tap (< 450 ms): automatically switches into hands-free auto-silence listening (or finishes if already auto-listening)
     * - Barge-in: pressing while transcribing, executing, confirming, or speaking immediately cancels current work,
     *   cuts off TTS, and starts listening for the new command.
     */
    fun onBigButtonPressDown(context: Context) {
        val app = context.applicationContext

        // If already auto-listening, tapping again finishes recording immediately and transcribes.
        if (_phase.value == Phase.LISTENING_AUTO) {
            keepRecordingFlag.set(false)
            return
        }
        if (_phase.value == Phase.LISTENING_HOLD) return

        // Barge-in: cut off any ongoing TTS, transcription, confirmation, or running agent task.
        if (_phase.value != Phase.IDLE || ElderTts.speaking.value || AppGraph.runner.running.value) {
            cancelCurrentWork(resetToIdle = false)
        }

        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _phase.value = Phase.IDLE
            _statusText.value = "請先允許麥克風權限才能聽您說話"
            return
        }

        pressStartedElapsed = SystemClock.elapsedRealtime()
        startRecordingSession(app, autoStopOnSilence = false, fromOutsideApp = false, announceVoicePrompt = false)
    }

    /** Called when the elder lifts their finger from the giant button. */
    fun onBigButtonRelease(context: Context) {
        if (_phase.value != Phase.LISTENING_HOLD) return
        val heldMs = SystemClock.elapsedRealtime() - pressStartedElapsed
        if (heldMs < 450L) {
            // Elder tapped quickly instead of holding: seamlessly upgrade to hands-free auto-stop listening!
            val app = context.applicationContext
            recordJob?.cancel()
            keepRecordingFlag.set(false)
            startRecordingSession(app, autoStopOnSilence = true, fromOutsideApp = false, announceVoicePrompt = false)
        } else {
            // Finished holding: stop recording and immediately transcribe!
            keepRecordingFlag.set(false)
        }
    }

    /**
     * Triggered by holding hardware Volume-Down for 3 seconds (from ANY screen via AccessibilityService)
     * or by flipping open Galaxy Z Flip 5G when zero-touch auto-listen is enabled.
     */
    fun toggleHandsFreeListening(context: Context, fromOutsideApp: Boolean, spokenPrompt: String? = "請說") {
        val app = context.applicationContext

        if (_phase.value == Phase.LISTENING_AUTO || _phase.value == Phase.LISTENING_HOLD) {
            keepRecordingFlag.set(false)
            return
        }
        if (_phase.value != Phase.IDLE || ElderTts.speaking.value || AppGraph.runner.running.value) {
            cancelCurrentWork(resetToIdle = false)
        }
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _phase.value = Phase.IDLE
            _statusText.value = "請先開啟麥克風權限"
            return
        }
        startRecordingSession(
            app = app,
            autoStopOnSilence = true,
            fromOutsideApp = fromOutsideApp,
            announceVoicePrompt = !spokenPrompt.isNullOrBlank(),
            customPrompt = spokenPrompt ?: "請說",
        )
    }

    private fun startRecordingSession(
        app: Context,
        autoStopOnSilence: Boolean,
        fromOutsideApp: Boolean,
        announceVoicePrompt: Boolean,
        customPrompt: String = "請說",
    ) {
        recordJob?.cancel()
        ElderTts.stop()
        keepRecordingFlag.set(true)
        _phase.value = if (autoStopOnSilence) Phase.LISTENING_AUTO else Phase.LISTENING_HOLD
        _statusText.value = if (autoStopOnSilence) {
            "正在聽您說話…（說完自動處理，再點一下可立即結束）"
        } else {
            "正在聽您說話…（說完請放開手指）"
        }

        recordJob = scope.launch {
            try {
                if (announceVoicePrompt) {
                    ElderTts.speakAndAwait(app, customPrompt, timeoutMs = 2_500L)
                    delay(120)
                }
                ElderTts.playStartListeningCue(app)

                val samples = SherpaOfflineAsr.recordUtterance(
                    context = app,
                    autoStopOnSilence = autoStopOnSilence,
                    noSpeechTimeoutMs = 8_000L,
                    postSpeechSilenceMs = 1_700L,
                    onRmsLevel = { _rmsLevel.value = it },
                    shouldContinue = { keepRecordingFlag.get() },
                )

                // < 200ms: silently ignore accidental brief touches without cue or speech.
                if (samples.size < SherpaOfflineAsr.SAMPLE_RATE / 5) {
                    _phase.value = Phase.IDLE
                    _statusText.value = "按住上方大按鈕說話\n或長按「音量下鍵 3 秒」說話"
                    return@launch
                }

                ElderTts.playStopListeningCue(app)
                val isJaTts = ElderConfigStore.current(app).effectiveTtsJapanese
                // 200ms..333ms: brief sound but too short to transcribe -> keep gentle retry prompt.
                if (samples.size < SherpaOfflineAsr.SAMPLE_RATE / 3) {
                    _phase.value = Phase.IDLE
                    _statusText.value = "沒有聽清楚您的聲音，請再按一次說話"
                    ElderTts.speak(app, if (isJaTts) "聞き取れませんでした。もう一度お願いします。" else "沒有聽清楚，請再說一次")
                    return@launch
                }

                _phase.value = Phase.TRANSCRIBING
                _statusText.value = "正在辨識語音…"
                val rawText = SherpaOfflineAsr.transcribe(app, samples)

                if (rawText.isBlank()) {
                    _phase.value = Phase.IDLE
                    _statusText.value = "沒有辨識出文字，請靠近麥克風再說一次"
                    ElderTts.speak(app, if (isJaTts) "聞き取れませんでした。もう一度お願いします。" else "沒有聽清楚，請再說一次")
                    return@launch
                }

                val cfg = ElderConfigStore.current(app)
                val text = ElderConfigStore.applyPronunciationRules(rawText, cfg.pronunciationRules)
                _lastHeardText.value = if (text != rawText) "$rawText → $text" else text
                handleTranscribedCommand(app, text, fromOutsideApp)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Voice recording/transcription error", e)
                _phase.value = Phase.IDLE
                // Errors are displayed on screen only, never spoken aloud.
                _statusText.value = "語音辨識發生錯誤：${e.localizedMessage ?: "請重試"}"
            }
        }
    }

    /**
     * Routes the transcript:
     * 1. Highest-priority offline Emergency SOS check (never touches LLM or network!).
     * 2. Normal daily phone assistance via OpenRouter + AccessibilityService.
     */
    private suspend fun handleTranscribedCommand(app: Context, transcript: String, fromOutsideApp: Boolean) {
        // 1. Offline Emergency SOS Guard (0ms cloud dependency)
        val emergency = EmergencyDetector.detect(transcript)
        if (emergency.isEmergency) {
            _phase.value = Phase.IDLE
            _statusText.value = "偵測到緊急求救（「$transcript」），立即撥號並傳送定位！"
            EmergencySosExecutor.execute(app, "語音求救：$transcript")
            return
        }

        // 2. Daily phone control via OpenRouter + Accessibility
        val hasAccessibility = PhoneUseAccessibilityService.connected.value
        val apiKeyConfigured = checkOpenRouterReady()
        if (!apiKeyConfigured) {
            _phase.value = Phase.IDLE
            _statusText.value = "請家人先點選右上角齒輪，填入 OpenRouter 金鑰後才能幫您操作手機。"
            return
        }
        if (!hasAccessibility) {
            _phase.value = Phase.IDLE
            _statusText.value = "請家人先點選右上角齒輪，開啟無障礙服務權限，才能操作手機。"
            return
        }

        _phase.value = Phase.EXECUTING
        _statusText.value = "您說：「$transcript」\n正在幫您操作手機…"

        // Act immediately in silence; speak only when asking a question/confirmation or after completing the task.
        // If a previous task was just interrupted by barge-in, wait briefly for its runner slot to finish cleaning up.
        if (AppGraph.runner.running.value) {
            kotlinx.coroutines.withTimeoutOrNull(2_000L) {
                AppGraph.runner.running.first { !it }
            }
        }

        val source = if (fromOutsideApp) Source.ASSIST else Source.APP
        val launched = AppGraph.runner.send(
            conversationId = elderConversationId,
            text = transcript,
            source = source,
        )
        if (!launched) {
            _phase.value = Phase.IDLE
            _statusText.value = "目前正在執行上一項任務，請稍候"
            return
        }

        observeRunnerAndSpeakResult(app)
    }

    private suspend fun checkOpenRouterReady(): Boolean {
        val mode = AppGraph.settings.authMode.first()
        if (mode == AuthMode.COMPATIBLE) {
            val key = AppGraph.settings.providerKey(AuthMode.COMPATIBLE).first()
            if (key.isNotBlank()) return true
        }
        // Also allow if the user configured another provider (OpenAI / Gemini / Claude) in advanced settings
        return when (mode) {
            AuthMode.API_KEY -> AppGraph.settings.apiKey.first().isNotBlank()
            AuthMode.GEMINI, AuthMode.CLAUDE, AuthMode.GROK -> AppGraph.settings.providerKey(mode).first().isNotBlank()
            AuthMode.CHATGPT -> true
            AuthMode.COMPATIBLE -> false
        }
    }

    private fun observeRunnerAndSpeakResult(app: Context) {
        watchRunJob?.cancel()
        watchRunJob = scope.launch {
            // Wait briefly for runner to claim the slot
            delay(150)
            var lastSpokenStepCount = 0
            while (AppGraph.runner.running.value) {
                val steps = AppGraph.runner.liveSteps.value
                if (steps.size > lastSpokenStepCount && _phase.value != Phase.CONFIRMING) {
                    val latest = steps.lastOrNull()?.text.orEmpty()
                    lastSpokenStepCount = steps.size
                    if (latest.isNotBlank()) {
                        _statusText.value = "正在幫您操作：$latest"
                    }
                }
                delay(400)
            }

            val succeeded = AppGraph.runner.lastRunSucceeded
            val convId = AppGraph.runner.activeConversation.value
            if (convId != null) {
                elderConversationId = convId
                val msgs = runCatching { AppGraph.chats.messages(convId).first() }.getOrDefault(emptyList())
                val lastAssistant = msgs.lastOrNull { it.role == MessageRole.ASSISTANT }?.text?.trim()
                if (!lastAssistant.isNullOrBlank()) {
                    _statusText.value = lastAssistant
                    // Only speak normal completed replies; never speak error/failure messages aloud.
                    if (succeeded && _phase.value != Phase.CONFIRMING) {
                        ElderTts.speak(app, lastAssistant)
                    }
                } else if (succeeded) {
                    _statusText.value = "已經幫您完成操作"
                }
            }
            if (_phase.value == Phase.EXECUTING) {
                _phase.value = Phase.IDLE
            }
        }
    }

    /**
     * Hands-free Voice Secondary Confirmation Gate for high-risk actions
     * (撥出、傳送、發送、刪除、付款、轉帳, etc.).
     *
     * Speaks: 「請問確定要執行〇〇嗎？請說好或不要」, listens offline via [SherpaOfflineAsr],
     * AND simultaneously displays giant on-screen Yes/No buttons as a dual backup.
     */
    suspend fun confirmByVoiceAndScreen(
        context: Context,
        category: RiskCategory,
        summary: String,
    ): Boolean = coroutineScope {
        val app = context.applicationContext
        val previousPhase = _phase.value
        _phase.value = Phase.CONFIRMING

        val friendlyAction = summary.replace('\n', ' ').trim().take(80)
        val questionSpeech = "請問確定要執行「$friendlyAction」嗎？請說「好」或「不要」。"
        _statusText.value = "安全確認：\n確定要執行「$friendlyAction」嗎？\n請直接說「好」或「不要」"

        val manualDecision = CompletableDeferred<Boolean>()
        _pendingConfirm.value = PendingConfirmUi(
            prompt = "請問確定要執行以下動作嗎？",
            summary = friendlyAction,
            onDecision = { approved -> manualDecision.complete(approved) },
        )

        val voiceDecisionJob = async(Dispatchers.IO) {
            try {
                for (attempt in 1..2) {
                    if (manualDecision.isCompleted) break
                    val prompt = if (attempt == 1) questionSpeech else "沒有聽清楚，確定要執行嗎？請說「好」或「不要」。"
                    ElderTts.speakAndAwait(app, prompt, timeoutMs = 11_000L)
                    if (manualDecision.isCompleted) break

                    if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        // Without mic permission, wait for on-screen button tap (up to 25s)
                        delay(25_000L)
                        return@async false
                    }

                    ElderTts.playStartListeningCue(app)
                    val samples = SherpaOfflineAsr.recordUtterance(
                        context = app,
                        autoStopOnSilence = true,
                        noSpeechTimeoutMs = 6_500L,
                        postSpeechSilenceMs = 1_350L,
                        onRmsLevel = { _rmsLevel.value = it },
                        shouldContinue = { !manualDecision.isCompleted },
                    )
                    if (manualDecision.isCompleted) break
                    ElderTts.playStopListeningCue(app)

                    val heard = SherpaOfflineAsr.transcribe(app, samples)
                    Log.i(TAG, "Confirmation heard (attempt $attempt, category=$category): '$heard'")
                    if (heard.isNotBlank()) {
                        _lastHeardText.value = heard
                    }
                    when (EmergencyDetector.parseConfirmation(heard)) {
                        EmergencyDetector.ConfirmDecision.YES -> return@async true
                        EmergencyDetector.ConfirmDecision.NO -> return@async false
                        EmergencyDetector.ConfirmDecision.EMERGENCY -> {
                            EmergencySosExecutor.trigger(app, "確認途中語音求救：$heard")
                            return@async false
                        }
                        EmergencyDetector.ConfirmDecision.UNCLEAR -> continue
                    }
                }
                false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Voice confirmation error", e)
                false
            }
        }

        val approved = try {
            // Race between spoken voice answer and giant on-screen Yes/No button tap
            kotlinx.coroutines.selects.select<Boolean> {
                manualDecision.onAwait { it }
                voiceDecisionJob.onAwait { it }
            }
        } finally {
            voiceDecisionJob.cancel()
            _pendingConfirm.value = null
            _rmsLevel.value = 0f
            _phase.value = if (previousPhase == Phase.CONFIRMING) Phase.EXECUTING else previousPhase
        }

        if (approved) {
            _statusText.value = "已確認，正在為您執行：$friendlyAction"
            ElderTts.speakAndAwait(app, "好的，馬上幫您執行", timeoutMs = 3_500L)
        } else {
            _statusText.value = "已取消動作：$friendlyAction"
            ElderTts.speakAndAwait(app, "好的，已經幫您取消", timeoutMs = 3_500L)
        }
        approved
    }

    private val CHINESE_OPTION_NUMBERS = listOf("一", "二", "三", "四", "五", "六", "七", "八", "九")

    /**
     * Parses a spoken numbered choice such as "一", "第一個", "2", "選二", "二號", "兩個", "第三".
     * Returns:
     * - `0 until optionCount` when a valid option number is recognized
     * - `-1` when an explicit cancellation word ("不要", "取消", "算了", "毋免") is spoken
     * - `null` when no number or cancel keyword was detected
     */
    internal fun parseSpokenOptionIndex(heard: String, optionCount: Int): Int? {
        if (optionCount <= 0) return null
        val clean = heard.trim().lowercase()
            .replace(Regex("""[\s,，。、!！?？「」『』]"""), "")
        if (clean.isEmpty()) return null

        val cancelWords = listOf("取消", "不要", "算了", "不用", "不用了", "毋免", "免啦", "免了", "cancel")
        if (cancelWords.any { clean.contains(it) }) return -1

        // Explicit digit match (1..9), preferring short utterances or "第N/選N/N號/N個"
        val digitPattern = Regex("""(?:第|選|按|撥|號碼|number|option)?([1-9])(?:個|號|支|條|項)?""")
        val digitMatch = digitPattern.find(clean)
        if (digitMatch != null && clean.length <= 8) {
            val n = digitMatch.groupValues[1].toIntOrNull()
            if (n != null && n in 1..optionCount) return n - 1
        }

        // Chinese / Taiwanese spoken numeral match
        val numeralGroups = listOf(
            listOf("第一", "選一", "一號", "一個", "壹", "一", "伊"),
            listOf("第二", "選二", "二號", "二個", "兩個", "貳", "二", "兩"),
            listOf("第三", "選三", "三號", "三個", "參", "叁", "三"),
            listOf("第四", "選四", "四號", "四個", "肆", "四"),
            listOf("第五", "選五", "五號", "五個", "伍", "五"),
            listOf("第六", "選六", "六號", "六個", "陸", "六"),
            listOf("第七", "選七", "七號", "七個", "柒", "七"),
            listOf("第八", "選八", "八號", "八個", "捌", "八"),
            listOf("第九", "選九", "九號", "九個", "玖", "九"),
        )
        // Check longer/more-specific forms first (e.g. "第二" before "一")
        for (idx in 0 until minOf(optionCount, numeralGroups.size)) {
            val specific = numeralGroups[idx].filter { it.length >= 2 }
            if (specific.any { clean.contains(it) }) return idx
        }
        if (clean.length <= 4) {
            for (idx in 0 until minOf(optionCount, numeralGroups.size)) {
                val single = numeralGroups[idx].filter { it.length == 1 }
                if (single.any { clean.contains(it) }) return idx
            }
        }
        return null
    }

    /**
     * Hands-free voice + giant numeric keypad question gate when the LLM needs clarification
     * (e.g. choosing between multiple contacts or confirming a foreign-only phone number).
     */
    suspend fun askByVoiceOrFallback(
        context: Context,
        question: String,
        options: List<String>,
        fallbackGate: UserGate,
    ): String = kotlinx.coroutines.coroutineScope {
        val app = context.applicationContext
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return@coroutineScope fallbackGate.ask(question, options)
        }

        if (options.isEmpty()) {
            _statusText.value = "$question\n請直接說出您的回答。"
            ElderTts.speakAndAwait(app, "$question。請直接說出您的回答。", timeoutMs = 10_000L)
            ElderTts.playStartListeningCue(app)
            val samples = SherpaOfflineAsr.recordUtterance(
                context = app,
                autoStopOnSilence = true,
                noSpeechTimeoutMs = 7_500L,
                postSpeechSilenceMs = 1_500L,
                onRmsLevel = { _rmsLevel.value = it },
            )
            ElderTts.playStopListeningCue(app)
            val heard = SherpaOfflineAsr.transcribe(app, samples)
            if (EmergencyDetector.detect(heard).isEmergency) {
                EmergencySosExecutor.trigger(app, "問答途中語音求救：$heard")
                return@coroutineScope "取消"
            }
            if (heard.isNotBlank()) _lastHeardText.value = heard
            return@coroutineScope heard
        }

        val numberedSpeech = options.mapIndexed { i, opt ->
            val num = CHINESE_OPTION_NUMBERS.getOrElse(i) { "${i + 1}" }
            "$num、$opt"
        }.joinToString("；")
        val hintNumbers = options.indices.take(3).joinToString("、") {
            "「${CHINESE_OPTION_NUMBERS.getOrElse(it) { "${it + 1}" }}」"
        }
        val fullSpeech = "$question。$numberedSpeech。請直接說$hintNumbers，也可以點畫面上的大數字。"

        val touchChoice = CompletableDeferred<String>()
        val prevPhase = _phase.value
        _phase.value = Phase.CONFIRMING
        _statusText.value = "$question\n請說「一」、「二」…或點畫面大數字"
        _pendingQuestion.value = PendingQuestionUi(
            question = question,
            options = options,
            onSelect = { chosen ->
                ElderTts.stop()
                touchChoice.complete(chosen)
            },
        )

        val voiceChoiceJob = async(Dispatchers.IO) {
            try {
                for (attempt in 1..2) {
                    val prompt = if (attempt == 1) fullSpeech else "沒有聽清楚，請說$hintNumbers，或直接點畫面上的數字。"
                    ElderTts.speakAndAwait(app, prompt, timeoutMs = 14_000L)
                    if (touchChoice.isCompleted) return@async touchChoice.await()
                    delay(120)
                    ElderTts.playStartListeningCue(app)
                    val samples = SherpaOfflineAsr.recordUtterance(
                        context = app,
                        autoStopOnSilence = true,
                        noSpeechTimeoutMs = 7_000L,
                        postSpeechSilenceMs = 1_400L,
                        onRmsLevel = { _rmsLevel.value = it },
                    )
                    if (touchChoice.isCompleted) return@async touchChoice.await()
                    ElderTts.playStopListeningCue(app)
                    val heard = SherpaOfflineAsr.transcribe(app, samples)
                    if (heard.isNotBlank()) _lastHeardText.value = heard
                    if (EmergencyDetector.detect(heard).isEmergency) {
                        EmergencySosExecutor.trigger(app, "問答途中語音求救：$heard")
                        return@async "取消"
                    }
                    when (val idx = parseSpokenOptionIndex(heard, options.size)) {
                        -1 -> return@async "取消"
                        in options.indices -> return@async options[idx!!]
                        else -> {
                            val matched = options.firstOrNull { opt ->
                                heard.isNotBlank() && (heard.contains(opt, ignoreCase = true) || opt.contains(heard, ignoreCase = true))
                            }
                            if (matched != null) return@async matched
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "Voice option selection error", e)
            }
            "取消"
        }

        val chosen = try {
            kotlinx.coroutines.selects.select<String> {
                touchChoice.onAwait { it }
                voiceChoiceJob.onAwait { it }
            }
        } finally {
            voiceChoiceJob.cancel()
            ElderTts.stop()
            _pendingQuestion.value = null
            _phase.value = if (prevPhase == Phase.EXECUTING) Phase.EXECUTING else Phase.IDLE
        }
        chosen
    }
}

/**
 * [UserGate] wrapper active when Elderly Mode is enabled: routes every risky action confirmation
 * ("撥出、傳送、發送、刪除、付款、轉帳") through hands-free TTS + offline STT confirmation!
 */
class ElderVoiceUserGate(
    private val context: Context,
    private val delegate: UserGate,
) : UserGate {
    override suspend fun confirm(category: RiskCategory, summary: String): Boolean {
        if (!ElderConfigStore.current(context).elderlyModeEnabled) {
            return delegate.confirm(category, summary)
        }
        return ElderVoiceController.confirmByVoiceAndScreen(context, category, summary)
    }

    override suspend fun ask(question: String, options: List<String>): String {
        if (!ElderConfigStore.current(context).elderlyModeEnabled) {
            return delegate.ask(question, options)
        }
        return ElderVoiceController.askByVoiceOrFallback(context, question, options, delegate)
    }

    override suspend fun handToUser(reason: String) {
        if (ElderConfigStore.current(context).elderlyModeEnabled) {
            ElderTts.speak(context, "這個步驟需要輸入密碼或驗證，請請家人協助：$reason")
        }
        delegate.handToUser(reason)
    }
}
