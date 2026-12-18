package com.phoneuse.elder

import com.phoneuse.risk.RiskCategory
import com.phoneuse.risk.RiskGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergencyDetectorTest {

    @Test
    fun detectsCoreMandarinEmergencyKeywords() {
        val phrases = listOf(
            "救命啊",
            "我覺得很不舒服",
            "阿公跌倒了",
            "現在頭暈站不穩",
            "快幫我叫救護車",
            "誰來幫幫我",
        )
        for (p in phrases) {
            val res = EmergencyDetector.detect(p)
            assertTrue("Expected emergency for '$p'", res.isEmergency)
        }
    }

    @Test
    fun detectsTaiwaneseHokkienAndHomophoneEmergencyPhrases() {
        val taigiPhrases = listOf(
            "救人喔緊來",
            "我跋倒爬不起來",
            "我人艱苦胸口痛",
            "頭殼暈暗眩",
            "救郎啊",
        )
        for (p in taigiPhrases) {
            val res = EmergencyDetector.detect(p)
            assertTrue("Expected Taiwanese emergency match for '$p'", res.isEmergency)
        }
    }

    @Test
    fun ignoresNegatedOrNormalDailyCommands() {
        val normalPhrases = listOf(
            "幫我打開LINE打給兒子",
            "今天台北天氣怎麼樣",
            "聲音調大聲一點",
            "我沒有跌倒不用擔心",
            "不用叫救護車",
        )
        for (p in normalPhrases) {
            val res = EmergencyDetector.detect(p)
            assertFalse("Expected non-emergency for '$p'", res.isEmergency)
        }
    }

    @Test
    fun parsesMandarinAndTaigiVoiceConfirmationsAccurately() {
        assertEquals(EmergencyDetector.ConfirmDecision.YES, EmergencyDetector.parseConfirmation("好"))
        assertEquals(EmergencyDetector.ConfirmDecision.YES, EmergencyDetector.parseConfirmation("好啦確定"))
        assertEquals(EmergencyDetector.ConfirmDecision.YES, EmergencyDetector.parseConfirmation("對啦"))
        assertEquals(EmergencyDetector.ConfirmDecision.YES, EmergencyDetector.parseConfirmation("賀"))
        assertEquals(EmergencyDetector.ConfirmDecision.YES, EmergencyDetector.parseConfirmation("著"))

        // Crucial safety invariant: "不要" / "不好" / "毋免" must NEVER match "要" or "好"!
        assertEquals(EmergencyDetector.ConfirmDecision.NO, EmergencyDetector.parseConfirmation("不要"))
        assertEquals(EmergencyDetector.ConfirmDecision.NO, EmergencyDetector.parseConfirmation("不好"))
        assertEquals(EmergencyDetector.ConfirmDecision.NO, EmergencyDetector.parseConfirmation("毋免啦"))
        assertEquals(EmergencyDetector.ConfirmDecision.NO, EmergencyDetector.parseConfirmation("免"))
        assertEquals(EmergencyDetector.ConfirmDecision.NO, EmergencyDetector.parseConfirmation("不用取消"))
        assertEquals(EmergencyDetector.ConfirmDecision.NO, EmergencyDetector.parseConfirmation("母湯"))

        // Emergency spoken mid-confirmation overrides confirmation immediately
        assertEquals(EmergencyDetector.ConfirmDecision.EMERGENCY, EmergencyDetector.parseConfirmation("救命我跌倒了"))
    }

    @Test
    fun riskGuardFlagsTraditionalChineseHighRiskButtons() {
        assertEquals(RiskCategory.SEND, RiskGuard.classify("撥出", "com.samsung.android.dialer"))
        assertEquals(RiskCategory.SEND, RiskGuard.classify("語音通話", "jp.naver.line.android"))
        assertEquals(RiskCategory.SEND, RiskGuard.classify("傳送", "jp.naver.line.android"))
        assertEquals(RiskCategory.SEND, RiskGuard.classify("發送", "com.google.android.apps.messaging"))
        assertEquals(RiskCategory.DELETE, RiskGuard.classify("刪除", "com.sec.android.gallery3d"))
        assertEquals(RiskCategory.MONEY, RiskGuard.classify("確認付款", "com.android.chrome"))
        assertEquals(RiskCategory.MONEY, RiskGuard.classify("立即轉帳", "com.chinatrust.mobilebank"))
    }

    @Test
    fun cleansSenseVoiceSpecialTokens() {
        val raw = "<|zh|><|NEUTRAL|><|Speech|><|withitn|>幫我開賴打給阿明"
        assertEquals("幫我開賴打給阿明", SherpaOfflineAsr.cleanTranscript(raw))
    }
}
