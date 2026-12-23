package com.phoneuse.elder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.phoneuse.app.AppGraph
import com.phoneuse.app.AuthMode
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Full-screen family setup dialog opened via the subtle top-right ⚙️ gear icon on [ElderlyHomeScreen].
 * Houses:
 * - One-tap permission checks (Mic/Call/SMS/Location, Accessibility Service, Battery Unrestricted, Digital Assistant)
 * - Emergency Contact 1 & 2 (Phone + Label)
 * - Galaxy Z Flip 5G unfold auto-launch & zero-touch auto-listen switches
 * - OpenRouter API Key + Custom Model Name (default `openai/gpt-6-luna`)
 * - Offline ASR Model selector + One-Tap Resumable Downloader for MediaTek `Breeze-ASR-26` (Taigi+Mandarin) & `Breeze-ASR-25`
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

    var apiKey by remember { mutableStateOf("") }
    var apiKeyLoaded by remember { mutableStateOf(false) }
    var showApiKey by remember { mutableStateOf(false) }
    var modelName by remember { mutableStateOf(config.openRouterModel) }
    var contact1Name by remember { mutableStateOf(config.contact1Name) }
    var contact1Phone by remember { mutableStateOf(config.contact1Phone) }
    var contact2Name by remember { mutableStateOf(config.contact2Name) }
    var contact2Phone by remember { mutableStateOf(config.contact2Phone) }
    var speechRate by remember { mutableFloatStateOf(config.ttsSpeechRate) }
    var elderLanguage by remember { mutableStateOf(config.language) }
    var ttsFollowsLanguage by remember { mutableStateOf(config.ttsFollowsLanguage) }
    var yatingKey by remember { mutableStateOf(config.yatingApiKey) }
    var yatingFirst by remember { mutableStateOf(config.yatingFirst) }
    var hybridAsr by remember { mutableStateOf(config.hybridAsr) }
    var launchOnUnfold by remember { mutableStateOf(config.launchOnUnfold) }
    var autoListenOnUnfold by remember { mutableStateOf(config.autoListenOnUnfold) }
    var protectSettings by remember { mutableStateOf(config.protectSystemSettings) }
    var refreshTick by remember { mutableStateOf(0) }

    fun persistLocalConfig() {
        ElderConfigStore.update(context) {
            it.copy(
                openRouterModel = modelName.trim().ifEmpty { ElderConfigStore.DEFAULT_OPENROUTER_MODEL },
                contact1Name = contact1Name.trim().ifEmpty { "主要緊急聯絡人" },
                contact1Phone = contact1Phone.trim(),
                contact2Name = contact2Name.trim().ifEmpty { "第二緊急聯絡人" },
                contact2Phone = contact2Phone.trim(),
                language = elderLanguage,
                ttsFollowsLanguage = ttsFollowsLanguage,
                ttsSpeechRate = speechRate,
                launchOnUnfold = launchOnUnfold,
                hybridAsr = hybridAsr,
                yatingApiKey = yatingKey.trim(),
                yatingFirst = yatingFirst,
                autoListenOnUnfold = autoListenOnUnfold,
                protectSystemSettings = protectSettings,
            )
        }
    }

    LaunchedEffect(Unit) {
        val savedKey = runCatching { AppGraph.settings.providerKey(AuthMode.COMPATIBLE).first() }.getOrDefault("")
        apiKey = savedKey
        apiKeyLoaded = true
    }

    // Auto-save local preferences whenever any toggle or text field changes (short debounce for typing).
    LaunchedEffect(
        modelName, contact1Name, contact1Phone, contact2Name, contact2Phone,
        elderLanguage, ttsFollowsLanguage, speechRate, yatingKey, yatingFirst,
        hybridAsr, launchOnUnfold, autoListenOnUnfold, protectSettings,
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
            Manifest.permission.ACCESS_FINE_LOCATION,
        ).all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    fun closeWithFlush() {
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
                        label = "麥克風／電話／簡訊／定位權限",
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

                SectionCard(title = "混合辨識（台語補強）") {
                    SwitchRow(
                        title = "SenseVoice 聽不準時，自動用 Breeze 再聽一次",
                        subtitle = "需先下載 Breeze 模型並選為備援；平常維持快速辨識，只有結果可疑（空白、過短、非中英文、重複字）才多等數秒重跑",
                        checked = hybridAsr,
                        onCheckedChange = { hybridAsr = it },
                    )
                    OutlinedTextField(
                        value = yatingKey,
                        onValueChange = { yatingKey = it },
                        label = { Text("雅婷 ASR API 金鑰（選填，語音會上傳雅婷雲端）") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SwitchRow(
                        title = "主引擎：雅婷優先（關閉＝手機 SenseVoice 優先）",
                        subtitle = "開啟時每句話先送雅婷雲端辨識，沒網路或失敗自動改用手機內建；關閉時先用 SenseVoice，結果可疑才補送雅婷。需先填金鑰才有效，可兩種都試試看比較準確度與速度",
                        checked = yatingFirst && yatingKey.isNotBlank(),
                        onCheckedChange = { yatingFirst = it },
                    )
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
                        subtitle = "爸爸誤入「無障礙設定」或「應用程式資訊」時自動返回並語音提醒（從本選單點入設定時會自動暫停保護 3 分鐘）",
                        checked = protectSettings,
                        onCheckedChange = { protectSettings = it },
                    )
                }

                // Section 4: OpenRouter API Key & Model + TTS Speed
                SectionCard(title = "四、 OpenRouter 雲端大腦與語音播報設定") {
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
                    Text("台灣繁體中文語音播報語速（目前：${String.format("%.2f", speechRate)}x）", fontWeight = FontWeight.SemiBold)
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
                                    ElderTts.speak(context, "爸爸您好，現在是測試語音播報的速度。")
                                },
                                colors = if (selected) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(label, fontSize = 13.sp)
                            }
                        }
                    }
                }

                // Section 5: Offline ASR Model Management (Built-in SenseVoice + One-Tap Breeze-ASR-26 / 25 Download)
                SectionCard(title = "五、 離線語音辨識模型（全程本機辨識，音訊不上雲）") {
                    for (choice in OfflineAsrChoice.entries) {
                        val downloaded = remember(choice, downloadStatus, refreshTick) {
                            SherpaOfflineAsr.isModelDownloaded(context, choice)
                        }
                        val selected = config.asrChoice == choice
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .border(
                                    width = if (selected) 2.dp else 1.dp,
                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                    shape = RoundedCornerShape(12.dp),
                                )
                                .clickable(enabled = downloaded) {
                                    ElderConfigStore.update(context) { it.copy(asrChoice = choice) }
                                    scope.launch { SherpaOfflineAsr.reload(context) }
                                }
                                .padding(12.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(
                                    selected = selected,
                                    enabled = downloaded,
                                    onClick = {
                                        if (downloaded) {
                                            ElderConfigStore.update(context) { it.copy(asrChoice = choice) }
                                            scope.launch { SherpaOfflineAsr.reload(context) }
                                        }
                                    },
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(choice.title, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                    Text(choice.subtitle, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            if (choice.isWhisper) {
                                val dl = downloadStatus
                                when {
                                    dl is ElderModelDownloader.Status.Downloading && dl.choice == choice -> {
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Text(
                                            text = "下載中：${dl.fileLabel} — ${dl.downloadedMb} / ${dl.totalMb} MB (${dl.percent}%)",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        LinearProgressIndicator(
                                            progress = { dl.percent / 100f },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 6.dp),
                                        )
                                        OutlinedButton(onClick = { ElderModelDownloader.cancel() }) {
                                            Text("暫停／取消下載（支援斷點續傳）")
                                        }
                                    }
                                    downloaded -> {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            modifier = Modifier.padding(top = 6.dp),
                                        ) {
                                            Text(
                                                text = "✅ 已下載至手機內部空間",
                                                color = Color(0xFF2E7D32),
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.align(Alignment.CenterVertically),
                                            )
                                            Spacer(modifier = Modifier.weight(1f))
                                            OutlinedButton(onClick = {
                                                ElderModelDownloader.deleteModel(context, choice)
                                                refreshTick++
                                            }) {
                                                Text("刪除模型釋放空間", fontSize = 12.sp)
                                            }
                                        }
                                    }
                                    else -> {
                                        if (dl is ElderModelDownloader.Status.Error && dl.choice == choice) {
                                            Text(
                                                text = "下載失敗：${dl.message}",
                                                color = MaterialTheme.colorScheme.error,
                                                fontSize = 13.sp,
                                                modifier = Modifier.padding(vertical = 4.dp),
                                            )
                                        }
                                        Button(
                                            onClick = {
                                                ElderModelDownloader.startDownload(context, AppGraph.http, choice)
                                            },
                                            enabled = dl !is ElderModelDownloader.Status.Downloading,
                                            modifier = Modifier.padding(top = 6.dp),
                                        ) {
                                            Text("一鍵下載並啟用（約 ${choice.approxSizeMb} MB，建議連 Wi-Fi）")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Section 6: Family Debug / Full Chat History Switch
                SectionCard(title = "六、 家人進階除錯") {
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
