package com.mimi.livesubtitle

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
    fun addPair(source: String, translated: String) {
        val s = source.trim().take(120)
        val t = translated.trim().take(160)
        if (t.isBlank()) return
        val entry = if (s.isNotBlank()) "$s => $t" else t
        values.addLast(entry)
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
