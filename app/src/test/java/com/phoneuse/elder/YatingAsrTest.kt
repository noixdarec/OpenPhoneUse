package com.phoneuse.elder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YatingAsrTest {
    @Test fun finalSentenceParsed() {
        val (s, done) = YatingAsr.parseMessage("""{"pipe":{"asr_sentence":"今天天氣很好","asr_final":true}}""")
        assertEquals("今天天氣很好", s); assertTrue(!done)
    }
    @Test fun partialIgnored() {
        val (s, _) = YatingAsr.parseMessage("""{"pipe":{"asr_sentence":"今天","asr_final":false}}""")
        assertNull(s)
    }
    @Test fun eofFinishes() = assertTrue(YatingAsr.parseMessage("""{"pipe":{"asr_eof":true}}""").second)
    @Test fun errorFinishes() = assertTrue(YatingAsr.parseMessage("""{"status":"error","detail":"x"}""").second)
    @Test fun pcmLittleEndian() {
        val b = YatingAsr.toPcm16(floatArrayOf(1f, -1f))
        assertEquals(4, b.size); assertEquals(0xFF.toByte(), b[0]); assertEquals(0x7F.toByte(), b[1])
    }
}
