package com.mimi.livesubtitle

/**
 * Retains recent Thai subtitle turns for dialogue continuity plus an optional
 * background scene summary (characters, pronouns, ongoing situation).
 * Default capacity remains 3 for unit test compatibility; AudioCaptureService uses 6.
 */
internal class TranslationContextBuffer(private val capacity: Int = 3) {
    private val values = ArrayDeque<String>()
    private var sceneNote: String = ""
    private var addedCount: Int = 0

    @Synchronized
    fun add(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        values.addLast(clean.take(240))
        addedCount++
        while (values.size > capacity) values.removeFirst()
    }

    @Synchronized
    fun snapshot(): List<String> = values.toList()

    @Synchronized
    fun sceneSummary(): String = sceneNote

    @Synchronized
    fun updateSceneSummary(summary: String) {
        val clean = summary.trim()
        if (clean.isNotBlank()) {
            sceneNote = clean.take(400)
        }
    }

    @Synchronized
    fun totalAdded(): Int = addedCount

    @Synchronized
    fun clear() {
        values.clear()
        sceneNote = ""
        addedCount = 0
    }
}
