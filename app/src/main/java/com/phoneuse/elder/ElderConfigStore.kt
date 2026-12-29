package com.phoneuse.elder

import android.content.Context
import android.os.SystemClock
import com.phoneuse.app.AppGraph
import com.phoneuse.app.AuthMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Offline ASR model choices.
 * - [SENSE_VOICE_BUILTIN]: Bundled in APK (~229 MB INT8), ~0.25s ultra-low latency on mobile ARM CPU.
 * - [BREEZE_ASR_26_TAIGI]: MediaTek Breeze-ASR-26 (Taiwanese Hokkien + Mandarin bilingual Whisper-large-v2 INT8),
 *   downloaded on-demand to filesDir so it never hits Android AssetManager's 1 GB buffer limit.
 * - [BREEZE_ASR_25_TW]: MediaTek Breeze-ASR-25 (Taiwanese Mandarin + code-switching Whisper-large-v2 INT8),
 *   downloaded on-demand to filesDir.
 */
enum class OfflineAsrChoice(
    val title: String,
    val subtitle: String,
    val dirName: String,
    val isWhisper: Boolean,
    val ggmlUrl: String? = null,
    val approxSizeMb: Int = 0,
) {
    SENSE_VOICE_BUILTIN(
        title = "極速離線模型 SenseVoice（內建預設）",
        subtitle = "已內建於 App，免下載、約 0.3 秒極速辨識（支援國語／日語／中英粵）",
        dirName = "sense-voice",
        isWhisper = false,
        approxSizeMb = 230,
    ),
    BREEZE_ASR_26_TAIGI(
        title = "聯發科 Breeze-ASR-26（台語＋國語 whisper.cpp 極速量化版）",
        subtitle = "GGML Q5_0 量化＋短指令動態視窗加速（約 1.03 GB，短句約 2.5～4 秒，自動將台語轉寫為中文語意）",
        dirName = "breeze-asr-26",
        isWhisper = true,
        ggmlUrl = "https://huggingface.co/phate334/Breeze-ASR-26-GGML/resolve/main/ggml-model-q5_0.bin",
        approxSizeMb = 1031,
    ),
    BREEZE_ASR_25_TW(
        title = "聯發科 Breeze-ASR-25（台灣國語＋中英 whisper.cpp 極速量化版）",
        subtitle = "聯發科台灣口音與中英夾雜模型 GGML Q5_0 版（約 1.03 GB，短句約 2.5～4 秒）",
        dirName = "breeze-asr-25",
        isWhisper = true,
        ggmlUrl = "https://huggingface.co/shdennlin/breeze-asr-25-ggml/resolve/main/ggml-breeze-asr-25-q5_0.bin",
        approxSizeMb = 1031,
    ),
}

enum class ElderLanguage(
    val title: String,
    val senseVoiceCode: String,
    val yatingPipeline: String,
) {
    ZH_TW(
        title = "中文／台語（預設）",
        senseVoiceCode = "",
        yatingPipeline = "asr-zh-tw-std",
    ),
    JA(
        title = "日本語（日語）",
        senseVoiceCode = "ja",
        yatingPipeline = "asr-jp-std",
    ),
}

enum class AsrEngineId(
    val title: String,
    val shortTitle: String,
    val subtitle: String,
) {
    SENSE_VOICE(
        title = "SenseVoice（本機極速・內建）",
        shortTitle = "SenseVoice",
        subtitle = "免下載、約 0.3 秒極速辨識（國語／日語／中英粵）；結果可疑時自動交給下一順位補強",
    ),
    BREEZE(
        title = "聯發科 Breeze（本機台語 Q5_0）",
        shortTitle = "Breeze",
        subtitle = "whisper.cpp 動態視窗加速（約 1.03 GB，短句約 2.5～4 秒，台語轉寫為中文語意）",
    ),
    YATING(
        title = "雅婷 ASR（雲端台語／日語）",
        shortTitle = "雅婷",
        subtitle = "需網路與 API 金鑰（語音會上傳雅婷雲端），無網路或失敗自動交給下一順位",
    ),
}

data class AsrEngineEntry(
    val id: AsrEngineId,
    val enabled: Boolean,
)

data class PronunciationRule(
    val heard: String,
    val meaning: String,
) {
    val isValid: Boolean get() = heard.isNotBlank() && meaning.isNotBlank()
}

data class EmergencyContact(
    val name: String,
    val phone: String,
) {
    val isConfigured: Boolean get() = phone.any { it.isDigit() }
    val normalizedPhone: String get() = phone.filter { it.isDigit() || it == '+' }
}

data class ElderConfig(
    val elderlyModeEnabled: Boolean = true,
    val openRouterModel: String = ElderConfigStore.DEFAULT_OPENROUTER_MODEL,
    val contact1Name: String = "主要緊急聯絡人",
    val contact1Phone: String = "",
    val contact2Name: String = "第二緊急聯絡人",
    val contact2Phone: String = "",
    /** Ordered ASR engines tried from top to bottom with individual enable/disable toggles. */
    val asrEngines: List<AsrEngineEntry> = ElderConfigStore.DEFAULT_ASR_ENGINES,
    /** Which downloaded Breeze GGML model to use when [AsrEngineId.BREEZE] is active (26 or 25). */
    val breezeModel: OfflineAsrChoice = OfflineAsrChoice.BREEZE_ASR_26_TAIGI,
    val language: ElderLanguage = ElderLanguage.ZH_TW,
    /** When true (default), TTS and AI replies switch together with [language]; when false, TTS stays Traditional Chinese. */
    val ttsFollowsLanguage: Boolean = true,
    val ttsSpeechRate: Float = 0.85f,
    /** Android TTS Voice.name override; blank = system default voice for the active language. */
    val ttsVoiceName: String = "",
    /** Android TTS pitch (1.0f = normal, <1.0 deeper, >1.0 brighter). */
    val ttsPitch: Float = 1.0f,
    /** Custom accent / contact pronunciation aliases (heard phrase -> actual contact or Chinese meaning). */
    val pronunciationRules: List<PronunciationRule> = emptyList(),
    /** Yating cloud ASR API key (optional). Blank = Yating unavailable. */
    val yatingApiKey: String = "",
    /** Galaxy Z Flip 5G support: bring the app forward automatically when the phone is flipped open / unlocked. */
    val launchOnUnfold: Boolean = true,
    /** Zero-touch option: automatically start listening with a voice cue right after flipping open. */
    val autoListenOnUnfold: Boolean = false,
    /** Accessibility guard against accidentally changing system settings. */
    val protectSystemSettings: Boolean = true,
) {
    val effectiveTtsJapanese: Boolean
        get() = language == ElderLanguage.JA && ttsFollowsLanguage

    val primaryContact: EmergencyContact?
        get() = EmergencyContact(contact1Name.ifBlank { "家人" }, contact1Phone).takeIf { it.isConfigured }

    val allContacts: List<EmergencyContact>
        get() = listOf(
            EmergencyContact(contact1Name.ifBlank { "緊急聯絡人1" }, contact1Phone),
            EmergencyContact(contact2Name.ifBlank { "緊急聯絡人2" }, contact2Phone),
        ).filter { it.isConfigured }
}

/**
 * Persistent configuration store for Elderly Voice Mode, plus synchronization with OpenPhoneUse's
 * core [com.phoneuse.app.SettingsStore] for OpenRouter (`https://openrouter.ai/api/v1/`).
 */
object ElderConfigStore {
    const val OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1/"
    const val DEFAULT_OPENROUTER_MODEL = "openai/gpt-6-luna"
    val OPENROUTER_MODEL_PRESETS = listOf(
        "openai/gpt-6-luna",
        "anthropic/claude-haiku-5.5",
        "google/gemini-3.5-flash-lite",
    )
    val DEFAULT_ASR_ENGINES = listOf(
        AsrEngineEntry(AsrEngineId.SENSE_VOICE, enabled = true),
        AsrEngineEntry(AsrEngineId.BREEZE, enabled = true),
        AsrEngineEntry(AsrEngineId.YATING, enabled = true),
    )
    private const val PREFS_NAME = "elder_voice_config"
    private const val BYPASS_DURATION_MS = 3 * 60 * 1000L

    private val _state = MutableStateFlow(ElderConfig())
    val state: StateFlow<ElderConfig> = _state.asStateFlow()

    @Volatile
    private var initialized = false

    /** Timestamp (elapsedRealtime) until which family setup may open Android System Settings without auto-back. */
    @Volatile
    private var allowSystemSettingsUntilElapsed: Long = 0L

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _state.value = readFromPrefs(prefs)
        initialized = true
    }

    fun current(context: Context): ElderConfig {
        if (!initialized) init(context)
        return _state.value
    }

    fun update(context: Context, transform: (ElderConfig) -> ElderConfig) {
        if (!initialized) init(context)
        val updated = transform(_state.value)
        val normalizedEngines = normalizeAsrEngines(updated.asrEngines)
        val cleanBreeze = if (updated.breezeModel.isWhisper) updated.breezeModel else OfflineAsrChoice.BREEZE_ASR_26_TAIGI
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("elderly_mode_enabled", updated.elderlyModeEnabled)
            .putString("openrouter_model", updated.openRouterModel.trim().ifEmpty { DEFAULT_OPENROUTER_MODEL })
            .putString("contact1_name", updated.contact1Name.trim())
            .putString("contact1_phone", updated.contact1Phone.trim())
            .putString("contact2_name", updated.contact2Name.trim())
            .putString("contact2_phone", updated.contact2Phone.trim())
            .putString("asr_engines_json", encodeAsrEngines(normalizedEngines))
            .putString("breeze_model", cleanBreeze.name)
            .putString("elder_language", updated.language.name)
            .putBoolean("tts_follows_language", updated.ttsFollowsLanguage)
            .putFloat("tts_speech_rate", updated.ttsSpeechRate.coerceIn(0.6f, 1.2f))
            .putString("tts_voice_name", updated.ttsVoiceName.trim())
            .putFloat("tts_pitch", updated.ttsPitch.coerceIn(0.70f, 1.35f))
            .putString("pronunciation_rules_json", encodePronunciationRules(updated.pronunciationRules))
            .putBoolean("launch_on_unfold", updated.launchOnUnfold)
            .putString("yating_api_key", updated.yatingApiKey.trim())
            .putBoolean("auto_listen_on_unfold", updated.autoListenOnUnfold)
            .putBoolean("protect_system_settings", updated.protectSystemSettings)
            .apply()
        _state.value = readFromPrefs(prefs)
    }

    /**
     * Deterministically replaces known misheard Taiwanese/accented phrases with their configured meanings.
     * Longer phrases are applied first so specific full names win over substrings.
     */
    fun applyPronunciationRules(raw: String, rules: List<PronunciationRule>): String {
        if (raw.isBlank() || rules.isEmpty()) return raw
        var out = raw
        val sorted = rules
            .map { PronunciationRule(it.heard.trim(), it.meaning.trim()) }
            .filter { it.isValid && !it.heard.equals(it.meaning, ignoreCase = true) }
            .sortedByDescending { it.heard.length }
        for (rule in sorted) {
            out = out.replace(rule.heard, rule.meaning, ignoreCase = true)
        }
        return out
    }

    /** Formats custom pronunciation mappings for the LLM system prompt so near-homophones also resolve reliably. */
    fun formatPronunciationGlossary(rules: List<PronunciationRule>): String {
        val valid = rules
            .map { PronunciationRule(it.heard.trim(), it.meaning.trim()) }
            .filter { it.isValid }
        if (valid.isEmpty()) return ""
        return buildString {
            append("Custom pronunciation & contact alias glossary (configured by the user; also match close homophones):")
            for (r in valid) {
                append("\n- \"").append(r.heard).append("\" -> \"").append(r.meaning).append("\"")
            }
        }
    }

    internal fun encodePronunciationRules(rules: List<PronunciationRule>): String {
        val arr = org.json.JSONArray()
        for (r in rules) {
            val h = r.heard.trim()
            val m = r.meaning.trim()
            if (h.isNotEmpty() && m.isNotEmpty()) {
                arr.put(org.json.JSONObject().put("heard", h).put("meaning", m))
            }
        }
        return arr.toString()
    }

    internal fun decodePronunciationRules(json: String?): List<PronunciationRule> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(json)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val h = o.optString("heard").trim()
                    val m = o.optString("meaning").trim()
                    if (h.isNotEmpty() && m.isNotEmpty()) {
                        add(PronunciationRule(h, m))
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * Saves OpenRouter API key and model into OpenPhoneUse's encrypted [com.phoneuse.app.SettingsStore]
     * and activates TTS read-aloud + Traditional Chinese elderly personalization.
     */
    suspend fun syncOpenRouterSettings(context: Context, apiKey: String, modelName: String) {
        val cleanModel = modelName.trim().ifEmpty { DEFAULT_OPENROUTER_MODEL }
        update(context) { it.copy(openRouterModel = cleanModel) }
        val settings = AppGraph.settings
        settings.saveCompatibleServer(OPENROUTER_BASE_URL, apiKey.trim())
        settings.setAuthMode(AuthMode.COMPATIBLE)
        settings.setModel(cleanModel)
        // Elderly mode speaks replies via ElderTts with slow Taiwan Mandarin rate, so avoid double TTS from ReadAloud.
        settings.setReadAloud(false)
    }

    /** Grants a 3-minute window for a family member to configure permissions/accessibility in Android Settings. */
    fun grantTemporarySystemSettingsBypass() {
        allowSystemSettingsUntilElapsed = SystemClock.elapsedRealtime() + BYPASS_DURATION_MS
    }

    fun isSystemSettingsBypassed(): Boolean =
        SystemClock.elapsedRealtime() < allowSystemSettingsUntilElapsed

    internal fun normalizeAsrEngines(entries: List<AsrEngineEntry>): List<AsrEngineEntry> {
        val seen = mutableSetOf<AsrEngineId>()
        val out = mutableListOf<AsrEngineEntry>()
        for (e in entries) {
            if (seen.add(e.id)) out.add(e)
        }
        for (def in DEFAULT_ASR_ENGINES) {
            if (seen.add(def.id)) out.add(def)
        }
        return out
    }

    internal fun encodeAsrEngines(entries: List<AsrEngineEntry>): String {
        val arr = org.json.JSONArray()
        for (e in normalizeAsrEngines(entries)) {
            arr.put(org.json.JSONObject().put("id", e.id.name).put("enabled", e.enabled))
        }
        return arr.toString()
    }

    internal fun decodeAsrEngines(json: String?): List<AsrEngineEntry>? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val arr = org.json.JSONArray(json)
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = AsrEngineId.entries.firstOrNull { it.name == o.optString("id") } ?: continue
                    val enabled = o.optBoolean("enabled", true)
                    add(AsrEngineEntry(id, enabled))
                }
            }
            if (list.isEmpty()) null else normalizeAsrEngines(list)
        }.getOrNull()
    }

    internal fun migrateLegacyAsrEngines(
        legacyChoice: OfflineAsrChoice,
        legacyHybrid: Boolean,
        legacyYatingFirst: Boolean,
    ): List<AsrEngineEntry> {
        return when {
            legacyYatingFirst -> listOf(
                AsrEngineEntry(AsrEngineId.YATING, enabled = true),
                AsrEngineEntry(if (legacyChoice.isWhisper) AsrEngineId.BREEZE else AsrEngineId.SENSE_VOICE, enabled = true),
                AsrEngineEntry(if (legacyChoice.isWhisper) AsrEngineId.SENSE_VOICE else AsrEngineId.BREEZE, enabled = legacyHybrid),
            )
            legacyChoice.isWhisper -> listOf(
                AsrEngineEntry(AsrEngineId.BREEZE, enabled = true),
                AsrEngineEntry(AsrEngineId.SENSE_VOICE, enabled = true),
                AsrEngineEntry(AsrEngineId.YATING, enabled = legacyHybrid),
            )
            else -> listOf(
                AsrEngineEntry(AsrEngineId.SENSE_VOICE, enabled = true),
                AsrEngineEntry(AsrEngineId.BREEZE, enabled = legacyHybrid),
                AsrEngineEntry(AsrEngineId.YATING, enabled = legacyHybrid),
            )
        }
    }

    private fun readFromPrefs(prefs: android.content.SharedPreferences): ElderConfig {
        val legacyChoiceName = prefs.getString("asr_choice", OfflineAsrChoice.SENSE_VOICE_BUILTIN.name)
        val legacyChoice = OfflineAsrChoice.entries.firstOrNull { it.name == legacyChoiceName }
            ?: OfflineAsrChoice.SENSE_VOICE_BUILTIN
        val engines = decodeAsrEngines(prefs.getString("asr_engines_json", null))
            ?: migrateLegacyAsrEngines(
                legacyChoice = legacyChoice,
                legacyHybrid = prefs.getBoolean("hybrid_asr", true),
                legacyYatingFirst = prefs.getBoolean("yating_first", false),
            )
        val breezeModelName = prefs.getString("breeze_model", null)
        val breezeModel = OfflineAsrChoice.entries.firstOrNull { it.name == breezeModelName && it.isWhisper }
            ?: if (legacyChoice.isWhisper) legacyChoice else OfflineAsrChoice.BREEZE_ASR_26_TAIGI
        val langName = prefs.getString("elder_language", ElderLanguage.ZH_TW.name)
        val language = ElderLanguage.entries.firstOrNull { it.name == langName }
            ?: ElderLanguage.ZH_TW
        return ElderConfig(
            elderlyModeEnabled = prefs.getBoolean("elderly_mode_enabled", true),
            openRouterModel = prefs.getString("openrouter_model", DEFAULT_OPENROUTER_MODEL)
                ?.takeIf { it.isNotBlank() } ?: DEFAULT_OPENROUTER_MODEL,
            contact1Name = prefs.getString("contact1_name", "主要緊急聯絡人").orEmpty(),
            contact1Phone = prefs.getString("contact1_phone", "").orEmpty(),
            contact2Name = prefs.getString("contact2_name", "第二緊急聯絡人").orEmpty(),
            contact2Phone = prefs.getString("contact2_phone", "").orEmpty(),
            asrEngines = engines,
            breezeModel = breezeModel,
            language = language,
            ttsFollowsLanguage = prefs.getBoolean("tts_follows_language", true),
            ttsSpeechRate = prefs.getFloat("tts_speech_rate", 0.85f).coerceIn(0.6f, 1.2f),
            ttsVoiceName = prefs.getString("tts_voice_name", "").orEmpty(),
            ttsPitch = prefs.getFloat("tts_pitch", 1.0f).coerceIn(0.70f, 1.35f),
            pronunciationRules = decodePronunciationRules(prefs.getString("pronunciation_rules_json", null)),
            launchOnUnfold = prefs.getBoolean("launch_on_unfold", true),
            yatingApiKey = prefs.getString("yating_api_key", "").orEmpty(),
            autoListenOnUnfold = prefs.getBoolean("auto_listen_on_unfold", false),
            protectSystemSettings = prefs.getBoolean("protect_system_settings", true),
        )
    }
}
