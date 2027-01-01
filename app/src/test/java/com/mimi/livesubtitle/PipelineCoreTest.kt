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
    fun transcriptDeduplicatorRemovesExactRepeatedSegment() {
        assertEquals("", TranscriptDeduplicator.deduplicate("Hello there", "hello there"))
    }

    @Test
    fun transcriptDeduplicatorReturnsOnlyNewTextAfterCharacterOverlap() {
        assertEquals("world again", TranscriptDeduplicator.deduplicate("Hello world", "world again"))
    }

    @Test
    fun transcriptDeduplicatorHandlesWordBoundaryOverlap() {
        assertEquals("we should go", TranscriptDeduplicator.deduplicate("I think we should", "we should go"))
    }

    @Test
    fun transcriptDeduplicatorDoesNotPrependPreviousSegment() {
        assertEquals("A completely new sentence.", TranscriptDeduplicator.deduplicate("Previous sentence.", "A completely new sentence."))
    }

    @Test
    fun vadDoesNotEmitSilentAudio() {
        val segmenter = VoiceActivitySegmenter(44100)
        assertEquals(emptyList<ByteArray>(), segmenter.push(ByteArray(8192), 8192))
        assertNull(segmenter.flush())
    }
}
