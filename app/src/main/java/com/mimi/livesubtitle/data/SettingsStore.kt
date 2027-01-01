package com.mimi.livesubtitle.data

import android.content.Context

class SettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("sub7_settings", Context.MODE_PRIVATE)

    fun load(): UserSettings = UserSettings(
        fontSizeSp = prefs.getFloat("fontSizeSp", 20f),
        backgroundAlpha = prefs.getFloat("backgroundAlpha", 0.82f),
        bilingual = false,
        playTranslatedAudio = prefs.getBoolean("playTranslatedAudio", false),
        translatedVolume = prefs.getFloat("translatedVolume", 1f),
        overlayWidthDp = prefs.getInt("overlayWidthDp", 320),
        overlayHeightDp = prefs.getInt("overlayHeightDp", 140),
        overlayX = prefs.getInt("overlayX", -1),
        overlayY = prefs.getInt("overlayY", -1),
        overlayAutoHideMs = prefs.getLong("overlayAutoHideMs", 5_000L),
        overlayTextColor = prefs.getInt("overlayTextColor", android.graphics.Color.WHITE),
        overlayBackgroundColor = prefs.getInt("overlayBackgroundColor", android.graphics.Color.rgb(12, 16, 24)),
        translationPrompt = prefs.getString("translationPrompt", "").orEmpty(),
        pipelineMode = runCatching { PipelineMode.valueOf(prefs.getString("pipelineMode", "BALANCED") ?: "BALANCED") }.getOrDefault(PipelineMode.BALANCED),
    )

    @Synchronized
    fun update(transform: (UserSettings) -> UserSettings): UserSettings {
        val value = transform(load()).copy(bilingual = false, playTranslatedAudio = false)
        prefs.edit()
            .putFloat("fontSizeSp", value.fontSizeSp)
            .putFloat("backgroundAlpha", value.backgroundAlpha)
            .putBoolean("bilingual", false)
            .putBoolean("playTranslatedAudio", value.playTranslatedAudio)
            .putFloat("translatedVolume", value.translatedVolume)
            .putInt("overlayWidthDp", value.overlayWidthDp)
            .putInt("overlayHeightDp", value.overlayHeightDp)
            .putInt("overlayX", value.overlayX)
            .putInt("overlayY", value.overlayY)
            .putLong("overlayAutoHideMs", value.overlayAutoHideMs)
            .putInt("overlayTextColor", value.overlayTextColor)
            .putInt("overlayBackgroundColor", value.overlayBackgroundColor)
            .putString("translationPrompt", value.translationPrompt.take(4000))
            .putString("pipelineMode", value.pipelineMode.name)
            .apply()
        return value
    }
}
