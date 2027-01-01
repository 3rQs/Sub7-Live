package com.mimi.livesubtitle

/**
 * Removes repeated boundary text from consecutive ASR segments.
 *
 * The returned value contains only new text from the current segment; it never
 * prepends the previous segment, so each translation request stays bounded.
 */
internal object TranscriptDeduplicator {
    fun deduplicate(previous: String, current: String): String {
        val clean = current.replace(Regex("\\s+"), " ").trim()
        val prior = previous.replace(Regex("\\s+"), " ").trim()
        if (clean.isBlank()) return ""
        if (prior.isBlank()) return clean
        if (prior.endsWith(clean, ignoreCase = true)) return ""
        if (clean.startsWith(prior, ignoreCase = true)) return clean.drop(prior.length).trim()

        val maxOverlap = minOf(prior.length, clean.length, 80)
        for (overlap in maxOverlap downTo 4) {
            if (prior.takeLast(overlap).equals(clean.take(overlap), ignoreCase = true)) {
                return clean.drop(overlap).trim()
            }
        }

        val priorWords = prior.split(' ')
        val currentWords = clean.split(' ')
        val maxWordOverlap = minOf(priorWords.size, currentWords.size, 8)
        for (count in maxWordOverlap downTo 2) {
            val suffix = priorWords.takeLast(count).joinToString(" ")
            val prefix = currentWords.take(count).joinToString(" ")
            if (suffix.equals(prefix, ignoreCase = true)) {
                return currentWords.drop(count).joinToString(" ").trim()
            }
        }
        return clean
    }
}
