package com.mimi.livesubtitle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PipelineCoreTest {
    @Test
    fun translationContextRetainsOnlyThreeRecentTurns() {
        val context = TranslationContextBuffer()
        context.add("one")
        context.add("two")
        context.add("three")
        context.add("four")
        assertEquals(listOf("two", "three", "four"), context.snapshot())
    }

    @Test
    fun translationContextIgnoresBlankUtterances() {
        val context = TranslationContextBuffer()
        context.add(" ")
        assertEquals(emptyList<String>(), context.snapshot())
    }

    @Test
    fun vadDoesNotEmitSilentAudio() {
        val segmenter = VoiceActivitySegmenter(44100)
        assertEquals(emptyList<ByteArray>(), segmenter.push(ByteArray(8192), 8192))
        assertNull(segmenter.flush())
    }
}
