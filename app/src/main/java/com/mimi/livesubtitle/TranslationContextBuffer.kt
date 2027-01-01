package com.mimi.livesubtitle

/** Retains only the latest three Thai utterances for dialogue continuity. */
internal class TranslationContextBuffer(private val capacity: Int = 3) {
    private val values = ArrayDeque<String>()
    @Synchronized fun add(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        values.addLast(clean.take(240))
        while (values.size > capacity) values.removeFirst()
    }
    @Synchronized fun snapshot(): List<String> = values.toList()
    @Synchronized fun clear() = values.clear()
}
