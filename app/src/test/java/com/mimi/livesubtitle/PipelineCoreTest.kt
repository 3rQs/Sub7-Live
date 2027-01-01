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
        assertEquals("again", TranscriptDeduplicator.deduplicate("Hello world", "world again"))
    }

    @Test
    fun transcriptDeduplicatorHandlesWordBoundaryOverlap() {
        assertEquals("go", TranscriptDeduplicator.deduplicate("I think we should", "we should go"))
    }

    @Test
    fun transcriptDeduplicatorDoesNotPrependPreviousSegment() {
        assertEquals("A completely new sentence.", TranscriptDeduplicator.deduplicate("Previous sentence.", "A completely new sentence."))
    }

    @Test
    fun translationQuotaDelayParsesHoursMinutesAndSeconds() {
        assertEquals(3_042_000L, GeminiClient.parseRetryDelayMs("retry in 50m42s"))
        assertEquals(3_723_000L, GeminiClient.parseRetryDelayMs("retry in 1h2m3s"))
    }

    @Test
    fun translationQuotaDelayUsesSafeDefaultWhenMissing() {
        assertEquals(3_600_000L, GeminiClient.parseRetryDelayMs("quota exceeded"))
    }

    @Test
    fun vadDoesNotEmitSilentAudio() {
        val segmenter = VoiceActivitySegmenter(44100)
        assertEquals(emptyList<ByteArray>(), segmenter.push(ByteArray(8192), 8192))
        assertNull(segmenter.flush())
    }
}
