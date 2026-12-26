package com.phoneuse.elder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PronunciationRulesTest {
    @Test
    fun replacesLongestPhraseFirst() {
        val rules = listOf(
            PronunciationRule(heard = "阿明", meaning = "陳小明"),
            PronunciationRule(heard = "阿明哥", meaning = "王大明"),
        )
        assertEquals(
            "打電話給王大明跟陳小明",
            ElderConfigStore.applyPronunciationRules("打電話給阿明哥跟阿明", rules),
        )
    }

    @Test
    fun jsonRoundTripPreservesValidRules() {
        val rules = listOf(
            PronunciationRule(heard = " 賴阿罵 ", meaning = " 林美玉 "),
            PronunciationRule(heard = "", meaning = "無效"),
        )
        val encoded = ElderConfigStore.encodePronunciationRules(rules)
        val decoded = ElderConfigStore.decodePronunciationRules(encoded)
        assertEquals(listOf(PronunciationRule("賴阿罵", "林美玉")), decoded)
    }

    @Test
    fun glossaryFormatsForSystemPrompt() {
        val glossary = ElderConfigStore.formatPronunciationGlossary(
            listOf(PronunciationRule("歐巴桑", "媽媽陳淑芬")),
        )
        assertTrue(glossary.contains("\"歐巴桑\" -> \"媽媽陳淑芬\""))
    }
}
