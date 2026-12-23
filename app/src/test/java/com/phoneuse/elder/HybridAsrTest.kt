package com.phoneuse.elder

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HybridAsrTest {
    @Test fun emptyIsUnreliable() = assertTrue(SherpaOfflineAsr.isUnreliable("", "zh", 3f))
    @Test fun normalMandarinOk() = assertFalse(SherpaOfflineAsr.isUnreliable("幫我打電話給女兒", "zh", 3f))
    @Test fun otherLangUnreliable() = assertTrue(SherpaOfflineAsr.isUnreliable("幫我打電話", "ko", 3f))
    @Test fun kanaUnreliable() = assertTrue(SherpaOfflineAsr.isUnreliable("あいう", "zh", 2f))
    @Test fun tooSparseUnreliable() = assertTrue(SherpaOfflineAsr.isUnreliable("好", "zh", 5f))
    @Test fun repeatedUnreliable() = assertTrue(SherpaOfflineAsr.isUnreliable("啊啊啊啊啊", "zh", 3f))
    @Test fun veryShortAudioIgnored() = assertFalse(SherpaOfflineAsr.isUnreliable("", "zh", 0.5f))
    @Test fun japaneseKanaOkInJapaneseMode() = assertFalse(SherpaOfflineAsr.isUnreliable("カメラを開いて", "ja", 3f, isJapanese = true))
    @Test fun chineseTagUnreliableInJapaneseMode() = assertTrue(SherpaOfflineAsr.isUnreliable("相機", "zh", 3f, isJapanese = true))
}
