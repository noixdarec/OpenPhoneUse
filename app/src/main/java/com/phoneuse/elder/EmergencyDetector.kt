package com.phoneuse.elder

/**
 * Pure offline keyword & Taiwanese-Hokkien / Mandarin phonetic matcher for:
 * 1. Immediate life-safety Emergency SOS interception (bypasses LLM and works with 0% internet).
 * 2. Secondary voice confirmation ("好" / "不要" + Taiwanese Hokkien equivalents like "好啦 / 對 / 著 / 免 / 毋免").
 */
object EmergencyDetector {

    /** Core keywords required by the specification + Taiwanese Hokkien (台語) & offline ASR homophones. */
    val EMERGENCY_KEYWORDS: List<String> = listOf(
        // Required core phrases from guide (Traditional & Simplified variants in case SenseVoice outputs Simplified)
        "救命",
        "不舒服",
        "跌倒",
        "頭暈", "头晕",
        "叫救護車", "叫救护车", "救護車", "救护车",
        "幫幫我", "帮帮我",
        // Taiwanese Hokkien (台語) & common ASR homophone transcriptions for 50/50 Taigi-Mandarin elders
        "救人", "救郎", "救我", "快救我",
        "跋倒", "拔倒", "摔倒", "滑倒", "爬不起來", "爬不起来", "站不起來", "站不起来",
        "人艱苦", "人艰苦", "身體艱苦", "身体艰苦", "好艱苦", "好艰苦", "足艱苦", "很艱苦",
        "頭殼暈", "头壳晕", "暗眩", "頭很暈", "头很晕", "暈倒", "晕倒", "快暈了",
        "胸口痛", "心臟痛", "心脏痛", "喘不過氣", "喘不过气", "呼吸困難", "呼吸困难",
        "流血", "受傷", "受伤",
        "打119", "打一一九", "叫119", "叫一一九", "緊急求救", "紧急求救", "緊急求助", "紧急求助",
    )

    /** Clear negation prefixes so sentences like "我沒有跌倒" or "不用叫救護車" do not accidentally dial SOS. */
    private val NEGATION_PATTERNS = listOf(
        "不用", "不要", "不需要", "毋免", "免叫", "沒有", "没有", "不是", "別叫", "别叫", "取消",
    )

    data class MatchResult(
        val isEmergency: Boolean,
        val matchedKeyword: String? = null,
    )

    /**
     * Checks whether [transcript] contains any emergency SOS phrase without an explicit negation prefix
     * right before it (unless "救命" / "快救我" is present, which always triggers SOS unconditionally).
     */
    fun detect(transcript: String?): MatchResult {
        if (transcript.isNullOrBlank()) return MatchResult(false)
        val normalized = transcript.trim().lowercase()
            .replace(Regex("""[\s,，。！!？?、；;：:"'「」『』（）()]"""), "")
        if (normalized.isEmpty()) return MatchResult(false)

        // Unconditional high-urgency cries for help
        val unconditional = listOf("救命", "救人", "救郎", "快救我", "緊急求救", "紧急求救")
        for (kw in unconditional) {
            if (normalized.contains(kw)) {
                return MatchResult(isEmergency = true, matchedKeyword = kw)
            }
        }

        for (kw in EMERGENCY_KEYWORDS) {
            val idx = normalized.indexOf(kw)
            if (idx >= 0) {
                val prefixWindow = normalized.substring((idx - 4).coerceAtLeast(0), idx)
                val negated = NEGATION_PATTERNS.any { neg -> prefixWindow.contains(neg) }
                if (!negated) {
                    return MatchResult(isEmergency = true, matchedKeyword = kw)
                }
            }
        }
        return MatchResult(false)
    }

    enum class ConfirmDecision { YES, NO, EMERGENCY, UNCLEAR }

    private val NEGATIVE_WORDS = listOf(
        "不要", "不用", "不對", "不对", "取消", "算了", "不行", "不可", "毋免", "免啦", "母湯", "母汤",
        "毋好", "不好", "先不要", "停止", "不確定", "不确定", "不是", "錯了", "错了", "no",
    )

    private val AFFIRMATIVE_WORDS = listOf(
        "好", "好啦", "好啊", "好喔", "好的", "賀", "贺",
        "對", "对", "對啦", "著", "着",
        "確定", "确定", "可以", "沒問題", "没问题", "要", "是", "嗯", "行", "ok", "yes",
        "撥出", "播出", "傳送", "传送", "發送", "发送", "執行", "执行",
    )

    /**
     * Parses the elder's spoken answer to "請問確定要執行〇〇嗎？請說『好』或『不要』".
     * Negative words are checked before affirmative ones so "不好" / "不要" never matches "好" / "要"!
     */
    fun parseConfirmation(transcript: String?): ConfirmDecision {
        if (transcript.isNullOrBlank()) return ConfirmDecision.UNCLEAR
        if (detect(transcript).isEmergency) return ConfirmDecision.EMERGENCY

        val cleaned = transcript.trim().lowercase()
            .replace(Regex("""[\s,，。！!？?、；;：:"'「」『』（）()]"""), "")
        if (cleaned.isEmpty()) return ConfirmDecision.UNCLEAR

        if (NEGATIVE_WORDS.any { cleaned.contains(it) } || cleaned == "不" || cleaned == "免" || cleaned == "莫") {
            return ConfirmDecision.NO
        }
        if (AFFIRMATIVE_WORDS.any { cleaned.contains(it) }) {
            return ConfirmDecision.YES
        }
        return ConfirmDecision.UNCLEAR
    }
}
