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
}
