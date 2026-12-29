package com.phoneuse.elder

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.launch
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.service.PhoneUseAccessibilityService

private val BgObsidian = Color(0xFF080B12)
private val TalkIdleBlue = Color(0xFF0D47A1)
private val TalkIdleBorder = Color(0xFF82B1FF)
private val TalkListeningGreen = Color(0xFF00893E)
private val TalkListeningBorder = Color(0xFF69F0AE)
private val TalkWorkingAmber = Color(0xFFD85A00)
private val TalkWorkingBorder = Color(0xFFFFCC80)
private val SosCrimson = Color(0xFFC62828)
private val SosBorder = Color(0xFFFF8A80)
private val TextPureWhite = Color(0xFFFFFFFF)
private val TextWarmYellow = Color(0xFFFFF59D)

/**
 * Ultra-simplified, high-contrast home screen designed specifically for an 80+ visually impaired Taiwanese elder.
 * - Top ~10%: Status bar + subtle top-right Gear icon for family setup.
 * - Upper ~60%: Giant **「按住說話」** button (supports both Hold-to-Talk & quick Tap-to-Talk; ≥36sp bold text).
 * - Lower ~30%: Vivid red **「緊急求救」** button (100% offline speakerphone call + GPS SMS; ≥36sp bold text).
 * - Layout adapts naturally to Galaxy Z Flip 5G (top half of flip screen = Talk, bottom half = SOS).
 */
@Composable
fun ElderlyHomeScreen(
    resumeTick: Int,
    onSwitchToAdvancedChat: () -> Unit,
) {
    val context = LocalContext.current
    val config by ElderConfigStore.state.collectAsState()
    val phase by ElderVoiceController.phase.collectAsState()
    val rmsLevel by ElderVoiceController.rmsLevel.collectAsState()
    val statusText by ElderVoiceController.statusText.collectAsState()
    val lastHeard by ElderVoiceController.lastHeardText.collectAsState()
    val pendingConfirm by ElderVoiceController.pendingConfirm.collectAsState()
    val pendingQuestion by ElderVoiceController.pendingQuestion.collectAsState()
    val loadingModelMsg by SherpaOfflineAsr.loadingMessage.collectAsState()
    val purgedLegacyMb by SherpaOfflineAsr.purgedLegacyMb.collectAsState()
    val accessibilityOn by PhoneUseAccessibilityService.connected.collectAsState()

    var showSettings by rememberSaveable { mutableStateOf(false) }
    var batchPermAsked by rememberSaveable { mutableStateOf(false) }
    var permCheckTick by remember { mutableStateOf(0) }

    LaunchedEffect(purgedLegacyMb) {
        if (purgedLegacyMb > 0) {
            android.widget.Toast.makeText(
                context,
                "已自動清理舊版 ONNX 台語模型，釋放 $purgedLegacyMb MB 空間",
                android.widget.Toast.LENGTH_LONG,
            ).show()
            SherpaOfflineAsr.consumePurgedLegacyNotice()
        }
    }

    val requiredPermissions = remember {
        buildList {
            add(Manifest.permission.RECORD_AUDIO)
            add(Manifest.permission.CALL_PHONE)
            add(Manifest.permission.SEND_SMS)
            add(Manifest.permission.READ_CONTACTS)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        permCheckTick++
    }

    // Batch-prompt missing runtime permissions once on initial launch, warm up TTS & offline ASR, and start keep-alive FGS.
    LaunchedEffect(Unit) {
        ElderConfigStore.init(context)
        ElderTts.warmUp(context)
        SherpaOfflineAsr.preloadAsync(context)
        ElderKeepAliveService.ensureRunning(context)
        if (!batchPermAsked) {
            val missing = requiredPermissions.filter {
                context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
            batchPermAsked = true
            if (missing.isNotEmpty()) {
                permLauncher.launch(missing.toTypedArray())
            }
        }
    }

    val missingCorePerms = remember(resumeTick, permCheckTick) {
        listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ).any { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    val isListening = phase == ElderVoiceController.Phase.LISTENING_HOLD ||
        phase == ElderVoiceController.Phase.LISTENING_AUTO
    val isWorking = phase == ElderVoiceController.Phase.TRANSCRIBING ||
        phase == ElderVoiceController.Phase.EXECUTING

    val talkBgColor by animateColorAsState(
        targetValue = when {
            isListening -> TalkListeningGreen
            isWorking -> TalkWorkingAmber
            else -> TalkIdleBlue
        },
        label = "talkBg",
    )
    val talkBorderColor by animateColorAsState(
        targetValue = when {
            isListening -> TalkListeningBorder
            isWorking -> TalkWorkingBorder
            else -> TalkIdleBorder
        },
        label = "talkBorder",
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BgObsidian)
            .windowInsetsPadding(WindowInsets.systemBars),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Top ~10% Header: Status & subtle right-corner Gear settings button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.10f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val bannerText = when {
                    loadingModelMsg != null -> loadingModelMsg!!
                    missingCorePerms || !accessibilityOn || config.primaryContact == null ->
                        "家人請點右上角 ⚙️ 完成權限與聯絡人設定"
                    else -> "語音助手待命中（長按音量下鍵 3 秒也可說話）"
                }
                Text(
                    text = bannerText,
                    color = TextWarmYellow,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 8.dp),
                )
                IconButton(
                    onClick = { showSettings = true },
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1C2436))
                        .semantics { contentDescription = "開啟家人設定選單" },
                ) {
                    Text(
                        text = "⚙️",
                        fontSize = 26.sp,
                    )
                }
            }

            // Upper 70%: Giant "按住說話" Button (Hold-to-Talk + quick Tap-to-Talk + Barge-in)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.70f)
                    .clip(RoundedCornerShape(32.dp))
                    .background(talkBgColor)
                    .border(
                        width = if (isListening) (5 + (rmsLevel * 6)).dp else 4.dp,
                        color = talkBorderColor,
                        shape = RoundedCornerShape(32.dp),
                    )
                    .semantics {
                        role = Role.Button
                        contentDescription = "按住說話按鈕，按住或點一下即可開始說話"
                    }
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            ElderVoiceController.onBigButtonPressDown(context)
                            waitForUpOrCancellation()
                            ElderVoiceController.onBigButtonRelease(context)
                        }
                    }
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = when {
                            isListening -> "🎙️ 正在聽您說話…"
                            phase == ElderVoiceController.Phase.TRANSCRIBING -> "⏳ 正在辨識語音…"
                            phase == ElderVoiceController.Phase.EXECUTING -> "🤖 正在幫您操作"
                            else -> "🎤 按住說話"
                        },
                        color = TextPureWhite,
                        fontSize = 40.sp,
                        lineHeight = 48.sp,
                        fontWeight = FontWeight.ExtraBold,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = statusText,
                        color = TextWarmYellow,
                        fontSize = 26.sp,
                        lineHeight = 34.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (lastHeard.isNotBlank() && !isListening) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "剛才聽到：「$lastHeard」",
                            color = Color(0xFFE3F2FD),
                            fontSize = 22.sp,
                            lineHeight = 28.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Lower 20%: Compact Red "緊急求救" Button — requires 2-second hold to prevent accidental taps.
            var sosHoldProgress by remember { mutableStateOf(0f) }
            var sosHint by remember { mutableStateOf<String?>(null) }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.20f)
                    .clip(RoundedCornerShape(28.dp))
                    .background(SosCrimson)
                    .border(BorderStroke(4.dp, SosBorder), RoundedCornerShape(28.dp))
                    .semantics {
                        role = Role.Button
                        contentDescription = "緊急求救按鈕，長按 2 秒立即免持直撥緊急聯絡人並發送定位簡訊"
                    }
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            sosHint = null
                            val startMs = android.os.SystemClock.elapsedRealtime()
                            var fired = false
                            val progressJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                                while (true) {
                                    val elapsed = android.os.SystemClock.elapsedRealtime() - startMs
                                    val p = (elapsed / 2000f).coerceIn(0f, 1f)
                                    sosHoldProgress = p
                                    if (p >= 1f) {
                                        fired = true
                                        EmergencySosExecutor.trigger(context, "長按紅色緊急求救按鈕 2 秒")
                                        break
                                    }
                                    kotlinx.coroutines.delay(30L)
                                }
                            }
                            waitForUpOrCancellation()
                            progressJob.cancel()
                            sosHoldProgress = 0f
                            if (!fired) {
                                sosHint = "請長按 2 秒才會求救"
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (sosHoldProgress > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .align(Alignment.CenterStart),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(sosHoldProgress)
                                .fillMaxSize()
                                .background(Color(0x88FF1744)),
                        )
                    }
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier.padding(horizontal = 16.dp),
                ) {
                    Text(
                        text = if (sosHoldProgress > 0f) "🚨 繼續按住求救…" else "🚨 緊急求救（長按 2 秒）",
                        color = TextPureWhite,
                        fontSize = 30.sp,
                        lineHeight = 36.sp,
                        fontWeight = FontWeight.ExtraBold,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    val primaryName = config.primaryContact?.name ?: "緊急聯絡人"
                    Text(
                        text = sosHint ?: "按住 2 秒擴音直撥 $primaryName ＋ 發送定位",
                        color = TextWarmYellow,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Full-Screen Voice + Touch Confirmation Overlay for High-Risk Actions
        val confirm = pendingConfirm
        if (confirm != null) {
            Surface(
                color = Color(0xF2080B12),
                modifier = Modifier.fillMaxSize(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "⚠️ 請語音確認（說「好」或「不要」）",
                        color = TextWarmYellow,
                        fontSize = 28.sp,
                        lineHeight = 36.sp,
                        fontWeight = FontWeight.ExtraBold,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = confirm.summary,
                        color = TextPureWhite,
                        fontSize = 30.sp,
                        lineHeight = 38.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                    Button(
                        onClick = { confirm.onDecision(true) },
                        shape = RoundedCornerShape(28.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = TalkListeningGreen),
                        border = BorderStroke(4.dp, TalkListeningBorder),
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    ) {
                        Text(
                            text = "✅ 好，確定執行",
                            color = TextPureWhite,
                            fontSize = 36.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                    }
                    Button(
                        onClick = { confirm.onDecision(false) },
                        shape = RoundedCornerShape(28.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF37474F)),
                        border = BorderStroke(4.dp, Color(0xFFB0BEC5)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    ) {
                        Text(
                            text = "✖ 不要，取消",
                            color = TextPureWhite,
                            fontSize = 36.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                    }
                }
            }
        }

        // Full-Screen Voice + Giant Numeric Keypad Overlay for Multi-Option Questions
        val questionUi = pendingQuestion
        if (questionUi != null && questionUi.options.isNotEmpty()) {
            Surface(
                color = Color(0xF5080B12),
                modifier = Modifier.fillMaxSize(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "🔢 請說「一、二、三…」或直接點大數字",
                        color = TextWarmYellow,
                        fontSize = 22.sp,
                        lineHeight = 28.sp,
                        fontWeight = FontWeight.ExtraBold,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = questionUi.question,
                        color = TextPureWhite,
                        fontSize = 24.sp,
                        lineHeight = 30.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val shownOptions = questionUi.options.take(6)
                    if (shownOptions.size <= 4) {
                        shownOptions.forEachIndexed { idx, opt ->
                            Button(
                                onClick = { questionUi.onSelect(opt) },
                                shape = RoundedCornerShape(24.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = TalkIdleBlue),
                                border = BorderStroke(3.dp, TalkIdleBorder),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = "${idx + 1}",
                                        color = TextWarmYellow,
                                        fontSize = 44.sp,
                                        fontWeight = FontWeight.Black,
                                    )
                                    Text(
                                        text = opt,
                                        color = TextPureWhite,
                                        fontSize = 26.sp,
                                        lineHeight = 32.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    } else {
                        // 5..6 options: 2-column giant keypad grid
                        shownOptions.chunked(2).forEachIndexed { rowIdx, pair ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f),
                            ) {
                                pair.forEachIndexed { colIdx, opt ->
                                    val num = rowIdx * 2 + colIdx + 1
                                    Button(
                                        onClick = { questionUi.onSelect(opt) },
                                        shape = RoundedCornerShape(22.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = TalkIdleBlue),
                                        border = BorderStroke(3.dp, TalkIdleBorder),
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxSize(),
                                    ) {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center,
                                        ) {
                                            Text(
                                                text = "$num",
                                                color = TextWarmYellow,
                                                fontSize = 40.sp,
                                                fontWeight = FontWeight.Black,
                                            )
                                            Text(
                                                text = opt,
                                                color = TextPureWhite,
                                                fontSize = 18.sp,
                                                fontWeight = FontWeight.Bold,
                                                textAlign = TextAlign.Center,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Button(
                        onClick = { questionUi.onSelect("取消") },
                        shape = RoundedCornerShape(22.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF37474F)),
                        border = BorderStroke(3.dp, Color(0xFFB0BEC5)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(68.dp),
                    ) {
                        Text(
                            text = "✖ 取消",
                            color = TextPureWhite,
                            fontSize = 28.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                    }
                }
            }
        }

        if (showSettings) {
            ElderlySettingsDialog(
                onDismiss = {
                    showSettings = false
                    permCheckTick++
                },
                onRequestPermissions = {
                    permLauncher.launch(requiredPermissions.toTypedArray())
                },
                onSwitchToAdvancedChat = {
                    showSettings = false
                    onSwitchToAdvancedChat()
                },
            )
        }
    }
}
