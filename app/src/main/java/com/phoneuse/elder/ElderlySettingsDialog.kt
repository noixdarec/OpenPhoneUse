package com.phoneuse.elder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.ContactsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.phoneuse.app.AppGraph
import com.phoneuse.app.AuthMode
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-screen family setup dialog opened via the subtle top-right ⚙️ gear icon on [ElderlyHomeScreen].
 * Houses:
 * - One-tap permission checks (Mic/Call/SMS/Contacts/Location, Accessibility Service, Battery Unrestricted, Digital Assistant)
 * - Emergency Contact 1 & 2 (Phone + Label)
 * - Ordered & individually toggleable ASR engines (SenseVoice, MediaTek Breeze Q5_0, Yating Cloud)
 * - Custom pronunciation & contact alias table (voice test -> print heard phrase -> map to real contact/meaning)
 * - Galaxy Z Flip 5G unfold auto-launch & zero-touch auto-listen switches
 * - OpenRouter API Key + Custom Model Name (default `openai/gpt-6-luna`) + TTS Voice dropdown & Pitch selector
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ElderlySettingsDialog(
    onDismiss: () -> Unit,
    onRequestPermissions: () -> Unit,
    onSwitchToAdvancedChat: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config by ElderConfigStore.state.collectAsState()
    val accessibilityOn by PhoneUseAccessibilityService.connected.collectAsState()
    val downloadStatus by ElderModelDownloader.status.collectAsState()
    val availableVoices by ElderTts.availableVoices.collectAsState()
    val activeTtsEngine by ElderTts.activeEnginePackage.collectAsState()

    var apiKey by remember { mutableStateOf("") }
    var apiKeyLoaded by remember { mutableStateOf(false) }
    var showApiKey by remember { mutableStateOf(false) }
    var modelName by remember { mutableStateOf(config.openRouterModel) }
    var contact1Name by remember { mutableStateOf(config.contact1Name) }
    var contact1Phone by remember { mutableStateOf(config.contact1Phone) }
    var contact2Name by remember { mutableStateOf(config.contact2Name) }
    var contact2Phone by remember { mutableStateOf(config.contact2Phone) }
    var speechRate by remember { mutableFloatStateOf(config.ttsSpeechRate) }
    var ttsVoiceName by remember { mutableStateOf(config.ttsVoiceName) }
    var voiceMenuExpanded by remember { mutableStateOf(false) }
    var ttsPitch by remember { mutableFloatStateOf(config.ttsPitch) }
    var pronunciationRules by remember { mutableStateOf(config.pronunciationRules) }
    var draftHeard by remember { mutableStateOf("") }
    var draftMeaning by remember { mutableStateOf("") }
    var sampleRecording by remember { mutableStateOf(false) }
    var sampleTranscribing by remember { mutableStateOf(false) }
    val sampleKeepRecording = remember { AtomicBoolean(false) }

    var elderLanguage by remember { mutableStateOf(config.language) }
    var ttsFollowsLanguage by remember { mutableStateOf(config.ttsFollowsLanguage) }
    var asrEngines by remember { mutableStateOf(config.asrEngines) }
    var breezeModel by remember { mutableStateOf(config.breezeModel) }
    var yatingKey by remember { mutableStateOf(config.yatingApiKey) }
    var launchOnUnfold by remember { mutableStateOf(config.launchOnUnfold) }
    var autoListenOnUnfold by remember { mutableStateOf(config.autoListenOnUnfold) }
    var protectSettings by remember { mutableStateOf(config.protectSystemSettings) }
    var refreshTick by remember { mutableStateOf(0) }

    // Keep local engine list in sync when background downloader activates a freshly downloaded Breeze model.
    LaunchedEffect(config.asrEngines, config.breezeModel) {
        asrEngines = config.asrEngines
        breezeModel = config.breezeModel
    }

    val contactPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickContact(),
    ) { uri: Uri? ->
        if (uri != null) {
            val pickedName = runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(ContactsContract.Contacts.DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0)?.trim() else null
                }
            }.getOrNull()
            if (!pickedName.isNullOrBlank()) {
                draftMeaning = pickedName
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { sampleKeepRecording.set(false) }
    }

    fun persistLocalConfig() {
        ElderConfigStore.update(context) {
            it.copy(
                openRouterModel = modelName.trim().ifEmpty { ElderConfigStore.DEFAULT_OPENROUTER_MODEL },
                contact1Name = contact1Name.trim().ifEmpty { "主要緊急聯絡人" },
                contact1Phone = contact1Phone.trim(),
                contact2Name = contact2Name.trim().ifEmpty { "第二緊急聯絡人" },
                contact2Phone = contact2Phone.trim(),
                asrEngines = asrEngines,
                breezeModel = breezeModel,
                language = elderLanguage,
                ttsFollowsLanguage = ttsFollowsLanguage,
                ttsSpeechRate = speechRate,
                ttsVoiceName = ttsVoiceName.trim(),
                ttsPitch = ttsPitch,
                pronunciationRules = pronunciationRules,
                launchOnUnfold = launchOnUnfold,
                yatingApiKey = yatingKey.trim(),
                autoListenOnUnfold = autoListenOnUnfold,
                protectSystemSettings = protectSettings,
            )
        }
    }

    LaunchedEffect(Unit) {
        ElderTts.warmUp(context)
        val savedKey = runCatching { AppGraph.settings.providerKey(AuthMode.COMPATIBLE).first() }.getOrDefault("")
        apiKey = savedKey
        apiKeyLoaded = true
    }

    // Auto-save local preferences whenever any toggle or text field changes (short debounce for typing).
    LaunchedEffect(
        modelName, contact1Name, contact1Phone, contact2Name, contact2Phone,
        asrEngines, breezeModel, elderLanguage, ttsFollowsLanguage, speechRate, ttsVoiceName, ttsPitch,
        pronunciationRules, yatingKey,
        launchOnUnfold, autoListenOnUnfold, protectSettings,
    ) {
        kotlinx.coroutines.delay(250)
        persistLocalConfig()
    }

    // Auto-sync OpenRouter key + model after the saved key has been loaded.
    LaunchedEffect(apiKeyLoaded, apiKey, modelName) {
        if (!apiKeyLoaded) return@LaunchedEffect
        kotlinx.coroutines.delay(350)
        ElderConfigStore.syncOpenRouterSettings(context, apiKey, modelName)
    }

    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    val batteryUnrestricted = remember(refreshTick) {
        pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    }
    val corePermsGranted = remember(refreshTick) {
        listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ).all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    fun closeWithFlush() {
        sampleKeepRecording.set(false)
        persistLocalConfig()
        if (apiKeyLoaded) {
            scope.launch {
                runCatching { ElderConfigStore.syncOpenRouterSettings(context, apiKey, modelName) }
                onDismiss()
            }
        } else {
            onDismiss()
        }
    }

    Dialog(
        onDismissRequest = { closeWithFlush() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "⚙️ 家人設定選單",
                            fontSize = 24.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                        Text(
                            text = "所有變更皆會自動儲存",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Button(onClick = { closeWithFlush() }) {
                        Text("完成", fontWeight = FontWeight.Bold)
                    }
                }

                // Section 1: One-tap System Permissions & Keep-Alive Setup
                SectionCard(title = "一、 關鍵系統權限（首次安裝請依序開啟）") {
                    StatusActionRow(
                        label = "麥克風／電話／簡訊／聯絡人／定位權限",
                        ok = corePermsGranted,
                        buttonText = if (corePermsGranted) "已全部授權" else "一鍵授權",
                        onClick = {
                            ElderConfigStore.grantTemporarySystemSettingsBypass()
                            onRequestPermissions()
                            refreshTick++
                        },
                    )
                    StatusActionRow(
                        label = "無障礙服務（代點螢幕＋音量鍵盲按必開）",
                        ok = accessibilityOn,
                        buttonText = if (accessibilityOn) "已開啟" else "前往開啟",
                        onClick = {
                            ElderConfigStore.grantTemporarySystemSettingsBypass()
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                    )
                    StatusActionRow(
                        label = "電池不受限制（防止 Galaxy Z Flip 休眠斷線）",
                        ok = batteryUnrestricted,
                        buttonText = if (batteryUnrestricted) "已設為不受限制" else "一鍵允許",
                        onClick = {
                            requestIgnoreBatteryOptimizations(context)
                            refreshTick++
                        },
                    )
                    OutlinedButton(
                        onClick = {
                            ElderConfigStore.grantTemporarySystemSettingsBypass()
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("選填：設為預設數位助理（支援長按電源側鍵喚醒）")
                    }
                }

                // Section 2: Emergency Contacts (1~2 numbers)
                SectionCard(title = "二、 全離線緊急聯絡人（求救直撥＋GPS 定位簡訊）") {
                    Text(
                        text = "觸發緊急求救時，免網路直接擴音撥打「聯絡人 1」，並同步發送 Google Maps 定位簡訊給所有聯絡人。",
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = contact1Name,
                            onValueChange = { contact1Name = it },
                            label = { Text("聯絡人 1 稱呼") },
                            singleLine = true,
                            modifier = Modifier.weight(0.4f),
                        )
                        OutlinedTextField(
                            value = contact1Phone,
                            onValueChange = { contact1Phone = it },
                            label = { Text("聯絡人 1 手機號碼（直撥）") },
                            placeholder = { Text("0912345678") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                            singleLine = true,
                            modifier = Modifier.weight(0.6f),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = contact2Name,
                            onValueChange = { contact2Name = it },
                            label = { Text("聯絡人 2 稱呼（選填）") },
                            singleLine = true,
                            modifier = Modifier.weight(0.4f),
                        )
                        OutlinedTextField(
                            value = contact2Phone,
                            onValueChange = { contact2Phone = it },
                            label = { Text("聯絡人 2 手機號碼（簡訊）") },
                            placeholder = { Text("0987654321") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                            singleLine = true,
                            modifier = Modifier.weight(0.6f),
                        )
                    }
                }

                SectionCard(title = "語言模式（中文／台語 vs 日本語）") {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        ElderLanguage.entries.forEach { lang ->
                            val selected = elderLanguage == lang
                            if (selected) {
                                Button(
                                    onClick = { elderLanguage = lang },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(lang.title, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = {
                                        elderLanguage = lang
                                        ElderConfigStore.update(context) { it.copy(language = lang) }
                                        scope.launch { runCatching { SherpaOfflineAsr.reload(context) } }
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(lang.title, fontSize = 14.sp)
                                }
                            }
                        }
                    }
                    SwitchRow(
                        title = "語音播報與 AI 回覆跟著語言切換（預設開啟）",
                        subtitle = "開啟時選日語就整套日語辨識＋日語播報；關閉時只切換語音辨識為日語，播報維持繁體中文",
                        checked = ttsFollowsLanguage,
                        onCheckedChange = { ttsFollowsLanguage = it },
                    )
                }

                SectionCard(title = "語音辨識引擎（依序嘗試・可排序與個別啟停）") {
                    Text(
                        text = "由上往下依序辨識：排第 1 的當主引擎；失敗、沒網路、或 SenseVoice 聽不準時，自動交給下一順位已開啟的引擎補跑。",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val selectedBreeze = breezeModel.takeIf { it.isWhisper } ?: OfflineAsrChoice.BREEZE_ASR_26_TAIGI
                    val breezeDownloaded = remember(selectedBreeze, downloadStatus, refreshTick) {
                        SherpaOfflineAsr.isModelDownloaded(context, selectedBreeze)
                    }
                    val anyBreezeDownloaded = remember(downloadStatus, refreshTick) {
                        SherpaOfflineAsr.isModelDownloaded(context, OfflineAsrChoice.BREEZE_ASR_26_TAIGI) ||
                            SherpaOfflineAsr.isModelDownloaded(context, OfflineAsrChoice.BREEZE_ASR_25_TW)
                    }
                    val isJapaneseMode = elderLanguage == ElderLanguage.JA

                    val effectiveOrderLabels = asrEngines.mapNotNull { entry ->
                        if (!entry.enabled) return@mapNotNull null
                        when (entry.id) {
                            AsrEngineId.SENSE_VOICE -> "SenseVoice"
                            AsrEngineId.BREEZE -> when {
                                isJapaneseMode -> null
                                anyBreezeDownloaded -> if (selectedBreeze == OfflineAsrChoice.BREEZE_ASR_25_TW) "Breeze-25" else "Breeze-26"
                                else -> null
                            }
                            AsrEngineId.YATING -> if (yatingKey.isNotBlank()) "雅婷" else null
                        }
                    }.ifEmpty { listOf("SenseVoice（自動保底）") }

                    Text(
                        text = "目前生效順序：${effectiveOrderLabels.joinToString(" ➜ ")}",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )

                    asrEngines.forEachIndexed { index, entry ->
                        val canEnable = when (entry.id) {
                            AsrEngineId.SENSE_VOICE -> true
                            AsrEngineId.BREEZE -> anyBreezeDownloaded && !isJapaneseMode
                            AsrEngineId.YATING -> yatingKey.isNotBlank()
                        }
                        val effectivelyOn = entry.enabled && canEnable
                        val statusHint = when (entry.id) {
                            AsrEngineId.SENSE_VOICE -> "內建免下載"
                            AsrEngineId.BREEZE -> when {
                                isJapaneseMode -> "日語模式自動略過"
                                anyBreezeDownloaded -> "✅ 已下載 Q5_0"
                                else -> "尚未下載（請點下方下載）"
                            }
                            AsrEngineId.YATING -> if (yatingKey.isNotBlank()) "✅ 已填金鑰" else "請先填入 API 金鑰"
                        }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .border(
                                    width = if (effectivelyOn) 1.5.dp else 1.dp,
                                    color = if (effectivelyOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                    shape = RoundedCornerShape(12.dp),
                                )
                                .background(MaterialTheme.colorScheme.surface)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            if (index > 0) {
                                                val mutable = asrEngines.toMutableList()
                                                val item = mutable.removeAt(index)
                                                mutable.add(index - 1, item)
                                                asrEngines = mutable
                                                ElderConfigStore.update(context) { it.copy(asrEngines = mutable) }
                                                scope.launch { runCatching { SherpaOfflineAsr.reload(context) } }
                                            }
                                        },
                                        enabled = index > 0,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier
                                            .width(34.dp)
                                            .height(26.dp),
                                    ) {
                                        Text("▲", fontSize = 11.sp)
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            if (index < asrEngines.lastIndex) {
                                                val mutable = asrEngines.toMutableList()
                                                val item = mutable.removeAt(index)
                                                mutable.add(index + 1, item)
                                                asrEngines = mutable
                                                ElderConfigStore.update(context) { it.copy(asrEngines = mutable) }
                                                scope.launch { runCatching { SherpaOfflineAsr.reload(context) } }
                                            }
                                        },
                                        enabled = index < asrEngines.lastIndex,
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier
                                            .width(34.dp)
                                            .height(26.dp),
                                    ) {
                                        Text("▼", fontSize = 11.sp)
                                    }
                                }

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${index + 1}. ${entry.id.title}",
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp,
                                    )
                                    Text(
                                        text = "$statusHint・${entry.id.subtitle}",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }

                                Switch(
                                    checked = effectivelyOn,
                                    enabled = canEnable,
                                    onCheckedChange = { checked ->
                                        val updated = asrEngines.map {
                                            if (it.id == entry.id) it.copy(enabled = checked) else it
                                        }
                                        asrEngines = updated
                                        ElderConfigStore.update(context) { it.copy(asrEngines = updated) }
                                        scope.launch { runCatching { SherpaOfflineAsr.reload(context) } }
                                    },
                                )
                            }

                            if (entry.id == AsrEngineId.BREEZE) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    listOf(
                                        OfflineAsrChoice.BREEZE_ASR_26_TAIGI to "Breeze-26（台語＋國語）",
                                        OfflineAsrChoice.BREEZE_ASR_25_TW to "Breeze-25（台灣國語）",
                                    ).forEach { (variant, label) ->
                                        val isSelectedVariant = selectedBreeze == variant
                                        if (isSelectedVariant) {
                                            Button(
                                                onClick = { breezeModel = variant },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        } else {
                                            OutlinedButton(
                                                onClick = {
                                                    breezeModel = variant
                                                    ElderConfigStore.update(context) { it.copy(breezeModel = variant) }
                                                    scope.launch { runCatching { SherpaOfflineAsr.reload(context) } }
                                                },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                                modifier = Modifier.weight(1f),
                                            ) {
                                                Text(label, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                    }
                                }

                                val dl = downloadStatus
                                when {
                                    dl is ElderModelDownloader.Status.Downloading && dl.choice == selectedBreeze -> {
                                        Text(
                                            text = "下載中：${dl.fileLabel} — ${dl.downloadedMb} / ${dl.totalMb} MB (${dl.percent}%)",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        LinearProgressIndicator(
                                            progress = { dl.percent / 100f },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 2.dp),
                                        )
                                        OutlinedButton(onClick = { ElderModelDownloader.cancel() }) {
                                            Text("暫停／取消下載（支援斷點續傳）", fontSize = 12.sp)
                                        }
                                    }
                                    breezeDownloaded -> {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text(
                                                text = "✅ Q5_0 極速版已就緒（約 ${selectedBreeze.approxSizeMb} MB）",
                                                color = Color(0xFF2E7D32),
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 12.sp,
                                                modifier = Modifier.weight(1f),
                                            )
                                            OutlinedButton(
                                                onClick = {
                                                    ElderModelDownloader.deleteModel(context, selectedBreeze)
                                                    refreshTick++
                                                },
                                            ) {
                                                Text("刪除釋放空間", fontSize = 12.sp)
                                            }
                                        }
                                    }
                                    else -> {
                                        if (dl is ElderModelDownloader.Status.Error && dl.choice == selectedBreeze) {
                                            Text(
                                                text = "下載失敗：${dl.message}",
                                                color = MaterialTheme.colorScheme.error,
                                                fontSize = 12.sp,
                                            )
                                        }
                                        Button(
                                            onClick = {
                                                ElderModelDownloader.startDownload(context, AppGraph.http, selectedBreeze)
                                            },
                                            enabled = dl !is ElderModelDownloader.Status.Downloading,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Text(
                                                "一鍵下載 Q5_0 極速版（約 ${selectedBreeze.approxSizeMb} MB，建議連 Wi-Fi）",
                                                fontSize = 12.sp,
                                            )
                                        }
                                    }
                                }
                            }

                            if (entry.id == AsrEngineId.YATING) {
                                OutlinedTextField(
                                    value = yatingKey,
                                    onValueChange = { yatingKey = it },
                                    label = { Text("雅婷 ASR API 金鑰（選填）") },
                                    singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            val freed = SherpaOfflineAsr.purgeLegacyWhisperOnnx(context)
                            val msg = if (freed > 0L) {
                                "已清理舊版 ONNX 檔案，釋放 ${(freed / (1024L * 1024L)).coerceAtLeast(1)} MB"
                            } else {
                                "手機內已無殘留舊版 ONNX 模型檔案"
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            refreshTick++
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("🧹 檢查並清理舊版 1.77 GB ONNX 殘留檔", fontSize = 12.sp)
                    }
                }

                // Custom Pronunciation & Contact Alias Table
                SectionCard(title = "特殊發音／聯絡人對照表（台灣國語・台語口音校正）") {
                    Text(
                        text = "步驟：① 點「🎤 按一下說出詞彙」唸一遍名字或口音詞 → ② 助理聽到的字會自動印在上方欄位 → ③ 在下方填入正確意思或點「📒 挑聯絡人」→ 點「＋ 加入對照表」即自動儲存。",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = {
                            if (sampleRecording) {
                                sampleKeepRecording.set(false)
                                return@Button
                            }
                            if (sampleTranscribing) return@Button
                            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                Toast.makeText(context, "請先在上方開啟麥克風權限", Toast.LENGTH_SHORT).show()
                                return@Button
                            }
                            ElderVoiceController.stopEverythingSilently(context)
                            sampleRecording = true
                            sampleKeepRecording.set(true)
                            scope.launch {
                                try {
                                    ElderTts.playStartListeningCue(context)
                                    val samples = SherpaOfflineAsr.recordUtterance(
                                        context = context,
                                        autoStopOnSilence = true,
                                        noSpeechTimeoutMs = 6_500L,
                                        postSpeechSilenceMs = 1_400L,
                                        onRmsLevel = {},
                                        shouldContinue = { sampleKeepRecording.get() },
                                    )
                                    sampleRecording = false
                                    if (samples.size < SherpaOfflineAsr.SAMPLE_RATE / 5) return@launch
                                    ElderTts.playStopListeningCue(context)
                                    sampleTranscribing = true
                                    val heard = SherpaOfflineAsr.transcribe(context, samples)
                                    if (heard.isNotBlank()) {
                                        draftHeard = heard
                                    } else {
                                        Toast.makeText(context, "沒有辨識出文字，請再試一次", Toast.LENGTH_SHORT).show()
                                    }
                                } finally {
                                    sampleRecording = false
                                    sampleTranscribing = false
                                }
                            }
                        },
                        colors = if (sampleRecording) {
                            ButtonDefaults.buttonColors(containerColor = Color(0xFF00893E))
                        } else {
                            ButtonDefaults.buttonColors()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = when {
                                sampleRecording -> "🎙️ 正在聽…（講完自動停，或再點一下結束）"
                                sampleTranscribing -> "⏳ 正在辨識剛才的發音…"
                                else -> "🎤 按一下說出詞彙（聽完自動印出）"
                            },
                            fontWeight = FontWeight.Bold,
                        )
                    }

                    OutlinedTextField(
                        value = draftHeard,
                        onValueChange = { draftHeard = it },
                        label = { Text("① 助理聽到的字（可試唸自動帶入或手填）") },
                        placeholder = { Text("例如：阿明哥、賴阿罵") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        OutlinedTextField(
                            value = draftMeaning,
                            onValueChange = { draftMeaning = it },
                            label = { Text("② 實際正確中文／聯絡人全名") },
                            placeholder = { Text("例如：王大明") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = {
                                runCatching { contactPicker.launch(null) }.onFailure {
                                    Toast.makeText(context, "無法開啟通訊錄挑選器", Toast.LENGTH_SHORT).show()
                                }
                            },
                        ) {
                            Text("📒 挑聯絡人", fontSize = 13.sp)
                        }
                    }

                    Button(
                        onClick = {
                            val h = draftHeard.trim()
                            val m = draftMeaning.trim()
                            if (h.isNotEmpty() && m.isNotEmpty()) {
                                val filtered = pronunciationRules.filterNot { it.heard.equals(h, ignoreCase = true) }
                                pronunciationRules = filtered + PronunciationRule(heard = h, meaning = m)
                                draftHeard = ""
                                draftMeaning = ""
                                persistLocalConfig()
                            }
                        },
                        enabled = draftHeard.isNotBlank() && draftMeaning.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("＋ 加入／更新對照表", fontWeight = FontWeight.Bold)
                    }

                    if (pronunciationRules.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        Text("已設定的發音對照（點選可帶回編輯，共 ${pronunciationRules.size} 筆）：", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        pronunciationRules.forEach { rule ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.surface)
                                    .clickable {
                                        draftHeard = rule.heard
                                        draftMeaning = rule.meaning
                                    }
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "「${rule.heard}」 ➜ 「${rule.meaning}」",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                OutlinedButton(
                                    onClick = {
                                        pronunciationRules = pronunciationRules.filterNot {
                                            it.heard == rule.heard && it.meaning == rule.meaning
                                        }
                                        persistLocalConfig()
                                    },
                                ) {
                                    Text("刪除", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }

                // Section 3: Galaxy Z Flip 5G Unfold Launch & Anti-Misclick Guard
                SectionCard(title = "三、 Galaxy Z Flip 5G 摺疊機免動手啟動與防護") {
                    SwitchRow(
                        title = "展開手機（掀蓋解鎖）時自動彈出長輩主畫面",
                        subtitle = "爸爸把 Z Flip 掀開時自動顯示大按鈕（若有來電響鈴或通話中會自動避開不干擾接聽）",
                        checked = launchOnUnfold,
                        onCheckedChange = { launchOnUnfold = it },
                    )
                    SwitchRow(
                        title = "展開手機後自動開始聽說話（真正零觸控）",
                        subtitle = "掀開手機後自動發出提示音並開始錄音，爸爸掀蓋直接講話即可操作",
                        checked = autoListenOnUnfold,
                        onCheckedChange = {
                            autoListenOnUnfold = it
                            if (it) launchOnUnfold = true
                        },
                    )
                    SwitchRow(
                        title = "系統設定防誤觸保護",
                        subtitle = "爸爸誤入「無障礙設定」或「應用程式資訊」時自動返回（從本選單點入設定時會自動暫停保護 3 分鐘）",
                        checked = protectSettings,
                        onCheckedChange = { protectSettings = it },
                    )
                }

                // Section 4: OpenRouter API Key & Model + TTS Voice, Pitch & Speed
                SectionCard(title = "四、 OpenRouter 雲端大腦與助理聲線設定") {
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text("OpenRouter API Key（加密儲存）") },
                        placeholder = { Text("sk-or-v1-...") },
                        visualTransformation = if (showApiKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            Text(
                                text = if (showApiKey) "隱藏" else "顯示",
                                modifier = Modifier
                                    .clickable { showApiKey = !showApiKey }
                                    .padding(horizontal = 8.dp),
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold,
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = modelName,
                        onValueChange = { modelName = it },
                        label = { Text("模型名稱（可點選下方預設或自行手填）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ElderConfigStore.OPENROUTER_MODEL_PRESETS.forEachIndexed { idx, preset ->
                            val selected = modelName.trim() == preset
                            val label = if (idx == 0) "$preset（預設）" else preset
                            if (selected) {
                                Button(onClick = { modelName = preset }) {
                                    Text(label, fontSize = 12.sp)
                                }
                            } else {
                                OutlinedButton(onClick = { modelName = preset }) {
                                    Text(label, fontSize = 12.sp)
                                }
                            }
                        }
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    val isJaPreview = elderLanguage == ElderLanguage.JA && ttsFollowsLanguage
                    val previewPhrase = if (isJaPreview) {
                        "こんにちは。現在の声と読み上げ速度のテストです。"
                    } else {
                        "您好，現在是測試語音助理的聲線、音調與速度。"
                    }
                    val engineLabel = when {
                        activeTtsEngine.contains("google", ignoreCase = true) -> "Google 語音服務"
                        activeTtsEngine.contains("samsung", ignoreCase = true) || activeTtsEngine.contains("SMT", ignoreCase = true) -> "Samsung 文字轉語音"
                        activeTtsEngine.isNotBlank() -> activeTtsEngine
                        else -> "系統預設引擎"
                    }
                    Text("助理聲線選擇（目前引擎：$engineLabel，選擇即試聽）", fontWeight = FontWeight.SemiBold)
                    val matchingVoices = availableVoices.filter { it.isJapanese == isJaPreview }
                    val selectedVoiceOption = matchingVoices.firstOrNull { it.name == ttsVoiceName }
                    val defaultSelected = ttsVoiceName.isBlank() || selectedVoiceOption == null
                    val selectedVoiceLabel = selectedVoiceOption?.label ?: "系統預設聲線"
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            OutlinedButton(
                                onClick = { voiceMenuExpanded = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "$selectedVoiceLabel  ▾",
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            DropdownMenu(
                                expanded = voiceMenuExpanded,
                                onDismissRequest = { voiceMenuExpanded = false },
                            ) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = if (defaultSelected) "✓ 系統預設聲線" else "系統預設聲線",
                                            fontWeight = if (defaultSelected) FontWeight.Bold else FontWeight.Normal,
                                        )
                                    },
                                    onClick = {
                                        voiceMenuExpanded = false
                                        ttsVoiceName = ""
                                        ElderConfigStore.update(context) { it.copy(ttsVoiceName = "") }
                                        ElderTts.speak(context, previewPhrase)
                                    },
                                )
                                matchingVoices.forEach { voice ->
                                    val selected = ttsVoiceName == voice.name
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = if (selected) "✓ ${voice.label}" else voice.label,
                                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                            )
                                        },
                                        onClick = {
                                            voiceMenuExpanded = false
                                            ttsVoiceName = voice.name
                                            ElderConfigStore.update(context) { it.copy(ttsVoiceName = voice.name) }
                                            ElderTts.speak(context, previewPhrase)
                                        },
                                    )
                                }
                            }
                        }
                        OutlinedButton(
                            onClick = { ElderTts.speak(context, previewPhrase) },
                        ) {
                            Text("▶ 試聽", fontSize = 13.sp)
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        OutlinedButton(
                            onClick = {
                                ElderConfigStore.grantTemporarySystemSettingsBypass()
                                runCatching {
                                    context.startActivity(
                                        Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }.onFailure {
                                    Toast.makeText(context, "無法直接開啟系統語音設定", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("系統 TTS 引擎／下載更多語音包", fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = { ElderTts.reloadEngine(context) },
                        ) {
                            Text("🔄 重新載入", fontSize = 12.sp)
                        }
                    }

                    Text("音調高低（目前：${String.format("%.2f", ttsPitch)}x）", fontWeight = FontWeight.SemiBold)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            0.85f to "沉穩 0.85x",
                            0.95f to "溫和 0.95x",
                            1.00f to "標準 1.0x",
                            1.10f to "清亮 1.10x",
                            1.20f to "高音 1.20x",
                        ).forEach { (pitchVal, label) ->
                            val selected = kotlin.math.abs(ttsPitch - pitchVal) < 0.03f
                            Button(
                                onClick = {
                                    ttsPitch = pitchVal
                                    ElderConfigStore.update(context) { it.copy(ttsPitch = pitchVal) }
                                    ElderTts.speak(context, previewPhrase)
                                },
                                colors = if (selected) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                            ) {
                                Text(label, fontSize = 12.sp)
                            }
                        }
                    }

                    Text("語音播報語速（目前：${String.format("%.2f", speechRate)}x）", fontWeight = FontWeight.SemiBold)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        listOf(0.75f to "更慢 0.75x", 0.85f to "長輩推薦 0.85x", 1.0f to "標準 1.0x").forEach { (rate, label) ->
                            val selected = kotlin.math.abs(speechRate - rate) < 0.03f
                            Button(
                                onClick = {
                                    speechRate = rate
                                    ElderConfigStore.update(context) { it.copy(ttsSpeechRate = rate) }
                                    ElderTts.speak(context, previewPhrase)
                                },
                                colors = if (selected) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(label, fontSize = 13.sp)
                            }
                        }
                    }
                }

                // Section 5: Family Debug / Full Chat History Switch
                SectionCard(title = "五、 家人進階除錯") {
                    OutlinedButton(
                        onClick = onSwitchToAdvancedChat,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("暫時檢視完整 AI 執行紀錄與進階對話畫面")
                    }
                }

                Button(
                    onClick = { closeWithFlush() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                ) {
                    Text("返回長輩極簡大按鈕主畫面（設定已自動儲存）", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(title, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        content()
    }
}

@Composable
private fun StatusActionRow(
    label: String,
    ok: Boolean,
    buttonText: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = (if (ok) "✅ " else "⚠️ ") + label,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        if (ok) {
            OutlinedButton(onClick = onClick) { Text(buttonText, fontSize = 13.sp) }
        } else {
            Button(onClick = onClick) { Text(buttonText, fontSize = 13.sp) }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            Text(subtitle, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(modifier = Modifier.width(10.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@SuppressLint("BatteryLife")
private fun requestIgnoreBatteryOptimizations(context: Context) {
    ElderConfigStore.grantTemporarySystemSettingsBypass()
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    if (pm?.isIgnoringBatteryOptimizations(context.packageName) == true) {
        Toast.makeText(context, "目前已是電池不受限制狀態", Toast.LENGTH_SHORT).show()
        return
    }
    val direct = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}"),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(direct) }.onFailure {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}
