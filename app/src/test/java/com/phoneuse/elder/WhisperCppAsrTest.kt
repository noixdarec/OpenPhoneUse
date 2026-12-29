package com.phoneuse.elder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class WhisperCppAsrTest {
    @Test
    fun dynamicAudioCtxScalesForShortCommands() {
        // 2.0s @ 16 kHz -> 100 frames + 64 margin = 164 -> clamped to minimum 256 (5.12s vs 30s = ~5.86x reduction)
        assertEquals(256, WhisperCppAsr.computeDynamicAudioCtx(16_000 * 2))
        // 3.5s @ 16 kHz -> 175 frames + 64 = 239 -> 256
        assertEquals(256, WhisperCppAsr.computeDynamicAudioCtx((16_000 * 3.5).toInt()))
        // 5.0s @ 16 kHz -> 250 frames + 64 = 314 -> rounded to 320
        assertEquals(320, WhisperCppAsr.computeDynamicAudioCtx(16_000 * 5))
        // 10.0s @ 16 kHz -> 500 frames + 64 = 564 -> rounded to 576
        assertEquals(576, WhisperCppAsr.computeDynamicAudioCtx(16_000 * 10))
        // 28.5s @ 16 kHz -> clamped to 1500 max
        assertEquals(1500, WhisperCppAsr.computeDynamicAudioCtx((16_000 * 28.5).toInt()))
    }

    @Test
    fun purgeLegacyOnnxDeletesOnlyOldBreezeOnnxAndPreservesSenseVoiceAndGgml() {
        val root = Files.createTempDirectory("elder-models-test").toFile()
        try {
            val senseDir = root.resolve("sense-voice").apply { mkdirs() }
            val svModel = senseDir.resolve("model.int8.onnx").apply { writeBytes(ByteArray(1024)) }
            val svTokens = senseDir.resolve("tokens.txt").apply { writeBytes(ByteArray(256)) }

            val b26Dir = root.resolve("breeze-asr-26").apply { mkdirs() }
            val oldEnc = b26Dir.resolve("encoder.onnx").apply { writeBytes(ByteArray(2000)) }
            val oldDec = b26Dir.resolve("decoder.onnx").apply { writeBytes(ByteArray(3000)) }
            val oldTok = b26Dir.resolve("tokens.txt").apply { writeBytes(ByteArray(500)) }
            val oldPart = b26Dir.resolve("decoder.onnx.part").apply { writeBytes(ByteArray(700)) }
            val newGgml = b26Dir.resolve(SherpaOfflineAsr.GGML_FILENAME).apply { writeBytes(ByteArray(4096)) }

            val freed = SherpaOfflineAsr.purgeLegacyWhisperOnnxInRoot(root)
            assertEquals(2000L + 3000L + 500L + 700L, freed)

            assertFalse(oldEnc.exists())
            assertFalse(oldDec.exists())
            assertFalse(oldTok.exists())
            assertFalse(oldPart.exists())

            assertTrue(svModel.isFile)
            assertTrue(svTokens.isFile)
            assertTrue(newGgml.isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun asrEngineOrderRoundtripAndMigration() {
        val custom = listOf(
            AsrEngineEntry(AsrEngineId.BREEZE, enabled = true),
            AsrEngineEntry(AsrEngineId.YATING, enabled = false),
            AsrEngineEntry(AsrEngineId.SENSE_VOICE, enabled = true),
        )
        val encoded = ElderConfigStore.encodeAsrEngines(custom)
        assertEquals(custom, ElderConfigStore.decodeAsrEngines(encoded))

        // Normalization deduplicates and appends any missing engines.
        val partial = listOf(AsrEngineEntry(AsrEngineId.YATING, enabled = false))
        val normalized = ElderConfigStore.normalizeAsrEngines(partial)
        assertEquals(3, normalized.size)
        assertEquals(AsrEngineId.YATING, normalized[0].id)
        assertFalse(normalized[0].enabled)

        // Legacy migration: Breeze selected -> Breeze first, SenseVoice second, Yating follows hybrid flag.
        val migratedBreeze = ElderConfigStore.migrateLegacyAsrEngines(
            legacyChoice = OfflineAsrChoice.BREEZE_ASR_26_TAIGI,
            legacyHybrid = true,
            legacyYatingFirst = false,
        )
        assertEquals(AsrEngineId.BREEZE, migratedBreeze[0].id)
        assertEquals(AsrEngineId.SENSE_VOICE, migratedBreeze[1].id)
        assertEquals(AsrEngineId.YATING, migratedBreeze[2].id)

        // Legacy migration: Yating first -> Yating first.
        val migratedYating = ElderConfigStore.migrateLegacyAsrEngines(
            legacyChoice = OfflineAsrChoice.SENSE_VOICE_BUILTIN,
            legacyHybrid = false,
            legacyYatingFirst = true,
        )
        assertEquals(AsrEngineId.YATING, migratedYating[0].id)
        assertEquals(AsrEngineId.SENSE_VOICE, migratedYating[1].id)
        assertFalse(migratedYating[2].enabled)
    }

    @Test
    fun deduplicateRepeatedPhrasesAndTrimSilence() {
        assertEquals(
            "今天星期幾",
            WhisperCppAsr.deduplicateRepeatedPhrases("今天星期幾今天星期幾今天星期幾今天星期幾今天星期幾今天星期幾"),
        )
        assertEquals(
            "打給大明",
            WhisperCppAsr.deduplicateRepeatedPhrases("打給大明，打給大明，打給大明"),
        )
        // Normal single-char reduplications must remain intact.
        assertEquals("打給媽媽謝謝", WhisperCppAsr.deduplicateRepeatedPhrases("打給媽媽謝謝"))

        // Leading + trailing silence (1s + 1s voice + 2s silence) gets trimmed down cleanly.
        val sr = 16_000
        val audio = FloatArray(sr * 4) { idx ->
            if (idx in sr until sr * 2) 0.2f else 0.0f
        }
        val trimmed = WhisperCppAsr.trimSilence(audio)
        assertTrue("Expected trimmed length < 2.0s, got ${trimmed.size}", trimmed.size < sr * 2)
        assertTrue("Expected trimmed length >= 1.0s, got ${trimmed.size}", trimmed.size >= sr)
    }

    @Test
    fun taiwanPhonePriorityPrefersMobileThenLandlineThenConfirmForeign() {
        val mixed = ElderContactMatcher.selectPreferredPhone(
            listOf("+1-415-555-1234", "02-2345-6789", "+886 912-345-678", "0987-654-321"),
        )
        assertEquals("+886 912-345-678", mixed.recommendedPhone)
        assertEquals("auto_tw_mobile", mixed.policy)

        val landlineOnly = ElderContactMatcher.selectPreferredPhone(
            listOf("+81-3-1234-5678", "(02) 2700-1234", "04-2222-3333"),
        )
        assertEquals("(02) 2700-1234", landlineOnly.recommendedPhone)
        assertEquals("auto_tw_landline", landlineOnly.policy)

        val foreignOnly = ElderContactMatcher.selectPreferredPhone(
            listOf("+1-415-555-1234", "+81-90-1234-5678"),
        )
        assertEquals(null, foreignOnly.recommendedPhone)
        assertEquals("confirm_foreign_only", foreignOnly.policy)
    }

    @Test
    fun taiwanPhoneticFuzzyContactMatch() {
        // Test transliterator mapping simulates ICU Han-Latin output on JVM unit tests.
        val pinyinMap = mapOf(
            "陳志明" to "chen zhi ming",
            "成自民" to "cheng zi min",
            "林淑芬" to "lin shu fen",
            "寧蘇昏" to "ning su hun",
            "王大華" to "wang da hua",
        )
        val contacts = listOf("陳志明", "林淑芬", "王大華")
        val hit1 = ElderContactMatcher.rankFuzzyMatches(
            query = "成自民",
            candidates = contacts,
            nameOf = { it },
            customTransliterator = { pinyinMap[it] ?: it },
        )
        assertEquals("陳志明", hit1.firstOrNull()?.item)

        val hit2 = ElderContactMatcher.rankFuzzyMatches(
            query = "寧蘇昏",
            candidates = contacts,
            nameOf = { it },
            customTransliterator = { pinyinMap[it] ?: it },
        )
        assertEquals("林淑芬", hit2.firstOrNull()?.item)
    }

    @Test
    fun spokenOptionIndexParsing() {
        assertEquals(0, ElderVoiceController.parseSpokenOptionIndex("一", 3))
        assertEquals(0, ElderVoiceController.parseSpokenOptionIndex("第一個", 3))
        assertEquals(1, ElderVoiceController.parseSpokenOptionIndex("二", 3))
        assertEquals(1, ElderVoiceController.parseSpokenOptionIndex("兩個", 3))
        assertEquals(2, ElderVoiceController.parseSpokenOptionIndex("選3號", 3))
        assertEquals(-1, ElderVoiceController.parseSpokenOptionIndex("不要算了", 3))
        assertEquals(null, ElderVoiceController.parseSpokenOptionIndex("5", 3))
    }
}
