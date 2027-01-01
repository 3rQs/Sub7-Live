package com.mimi.livesubtitle.data

import android.graphics.Color

enum class TranslationProvider { GEMINI }

enum class PipelineMode { FAST, BALANCED, ACCURATE, STREAMING }

data class UserSettings(
    val fontSizeSp: Float = 20f,
    val backgroundAlpha: Float = 0.82f,
    val bilingual: Boolean = false,
    val playTranslatedAudio: Boolean = false,
    val translatedVolume: Float = 1.0f,
    val overlayWidthDp: Int = 320,
    val overlayHeightDp: Int = 140,
    val overlayX: Int = -1,
    val overlayY: Int = -1,
    val overlayAutoHideMs: Long = 5_000L,
    val overlayTextColor: Int = Color.WHITE,
    val overlayBackgroundColor: Int = Color.rgb(12, 16, 24),
    val translationProvider: TranslationProvider = TranslationProvider.GEMINI,
    val geminiFlashTestMode: Boolean = true,
    val translationPrompt: String = "",
    val pipelineMode: PipelineMode = PipelineMode.BALANCED,
)
