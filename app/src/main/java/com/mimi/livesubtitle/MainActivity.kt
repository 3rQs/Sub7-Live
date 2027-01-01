package com.mimi.livesubtitle

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.mimi.livesubtitle.data.GeminiKeyStore
import com.mimi.livesubtitle.data.SettingsStore
import com.mimi.livesubtitle.data.UserSettings

class MainActivity : AppCompatActivity() {
    private lateinit var projectionManager: MediaProjectionManager
    private val settingsStore by lazy { SettingsStore(this) }
    private val geminiKeyStore by lazy { GeminiKeyStore(this) }
    private val asrPrefs by lazy { getSharedPreferences("asr_config", MODE_PRIVATE) }
    private var isCapturing = false
    private var pendingStartAfterOverlayPermission = false

    private lateinit var startButton: Button
    private lateinit var statusBadge: TextView
    private lateinit var statusSubText: TextView
    private lateinit var metricStateValue: TextView
    private lateinit var metricLatencyValue: TextView
    private lateinit var metricKeyValue: TextView
    private lateinit var subtitleText: TextView
    private lateinit var overlayPreviewText: TextView
    private lateinit var overlayPreviewBox: LinearLayout

    private val subtitleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_NEW_SUBTITLE -> {
                    if (!isCapturing) return
                    val text = intent.getStringExtra("subtitle_text")?.trim().orEmpty()
                    if (text.isEmpty()) return
                    val existing = subtitleText.text?.toString().orEmpty()
                    val cleanExisting = if (existing == PLACEHOLDER_SUBTITLE) "" else existing.trim()
                    val combined = if (cleanExisting.isBlank()) text else "$cleanExisting $text"
                    subtitleText.text = combined.takeLast(600)
                }
                ACTION_RUNTIME_STATUS -> {
                    val state = intent.getStringExtra("status") ?: "UNKNOWN"
                    val detail = intent.getStringExtra("detail").orEmpty()
                    if (!isCapturing && state != "STOPPED" && state != "ERROR") return
                    updateTelemetry(state, detail)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()
        window.statusBarColor = COLOR_BG
        window.navigationBarColor = COLOR_BG
        projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        buildMainScreen()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO)
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this, subtitleReceiver, IntentFilter().apply {
                addAction(ACTION_NEW_SUBTITLE)
                addAction(ACTION_RUNTIME_STATUS)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStop() {
        runCatching { unregisterReceiver(subtitleReceiver) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshKeyIndicator()
        if (pendingStartAfterOverlayPermission && Settings.canDrawOverlays(this)) {
            pendingStartAfterOverlayPermission = false
            requestProjectionPermission()
        }
    }

    private fun buildMainScreen() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(COLOR_BG)
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(18), dp(16), dp(32))
        }
        scroll.addView(root)
        setContentView(scroll)

        // Header Bar
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(14))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleCol.addView(TextView(this).apply {
            text = "Sub7-Live"
            textSize = 26f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(null, Typeface.BOLD)
        })
        titleCol.addView(TextView(this).apply {
            text = "SenseVoice ASR • Gemini 3.5 Zero-Backlog"
            textSize = 12f
            setTextColor(COLOR_ACCENT_LIGHT)
        })
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        statusBadge = TextView(this).apply {
            text = "● พร้อมใช้งาน"
            textSize = 12f
            setTextColor(COLOR_GREEN)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = pillDrawable(Color.rgb(16, 42, 36), Color.rgb(22, 101, 74))
        }
        headerRow.addView(statusBadge)
        root.addView(headerRow, matchWidth())

        // Hero Control Card
        val heroCard = cardContainer()
        startButton = Button(this).apply {
            text = "▶  เริ่มแปลซับสด"
            textSize = 16f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            background = roundedDrawable(COLOR_ACCENT, dp(14), COLOR_ACCENT_LIGHT)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setOnClickListener {
                if (isCapturing) stopCapture() else requestPermissionsAndStart()
            }
        }
        heroCard.addView(startButton, matchWidth())

        statusSubText = TextView(this).apply {
            text = "ระบบรวบประโยคอัตโนมัติไม่สะสมคิว และหยุดทำงานทันทีเมื่อกดหยุด"
            textSize = 12f
            setTextColor(COLOR_TEXT_MUTED)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(12))
        }
        heroCard.addView(statusSubText, matchWidth())

        val metricsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val (stateChip, stateVal) = metricChip("สถานะ", "รอเริ่ม", COLOR_TEXT_PRIMARY)
        val (latChip, latVal) = metricChip("ความเร็วรวม", "-- ms", COLOR_ACCENT_LIGHT)
        val (keyChip, keyVal) = metricChip("Gemini Key", "กำลังตรวจ...", COLOR_AMBER)
        metricStateValue = stateVal
        metricLatencyValue = latVal
        metricKeyValue = keyVal

        metricsRow.addView(stateChip, weightedParam(marginEndDp = 6))
        metricsRow.addView(latChip, weightedParam(marginStartDp = 3, marginEndDp = 3))
        metricsRow.addView(keyChip, weightedParam(marginStartDp = 6))
        heroCard.addView(metricsRow, matchWidth())
        root.addView(heroCard, cardMargin())

        // Live Subtitle Feed Card
        val feedCard = cardContainer()
        val feedHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        feedHeader.addView(TextView(this).apply {
            text = "ซับสดล่าสุด"
            textSize = 15f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        feedHeader.addView(TextView(this).apply {
            text = "ล้างข้อความ"
            textSize = 12f
            setTextColor(COLOR_TEXT_MUTED)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = pillDrawable(COLOR_SURFACE_ALT, COLOR_BORDER)
            setOnClickListener { subtitleText.text = PLACEHOLDER_SUBTITLE }
        })
        feedCard.addView(feedHeader, matchWidth())

        subtitleText = TextView(this).apply {
            text = PLACEHOLDER_SUBTITLE
            textSize = 15f
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextColor(COLOR_TEXT_PRIMARY)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            minHeight = dp(88)
            background = roundedDrawable(COLOR_INPUT_BG, dp(12), COLOR_BORDER)
        }
        feedCard.addView(subtitleText, matchWidth())
        root.addView(feedCard, cardMargin())

        // Live VAD Speed Tuning Card (No rebuild needed!)
        val vadCard = cardContainer()
        vadCard.addView(cardTitle("จูนความไวตัดเสียงพูด (ปรับได้ทันที)"))
        vadCard.addView(TextView(this).apply {
            text = "ปรับได้สดๆ ขณะเปิดซับ ไม่ต้องแก้โค้ดหรือบิลด์แอปใหม่"
            textSize = 12f
            setTextColor(COLOR_TEXT_MUTED)
            setPadding(0, 0, 0, dp(10))
        })

        val vadPresetsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        vadPresetsRow.addView(presetChip("ไวมาก") {
            saveVadConfig(180, 1800)
            buildMainScreen()
        }, weightedParam(marginEndDp = 6))
        vadPresetsRow.addView(presetChip("สมดุล") {
            saveVadConfig(240, 2600)
            buildMainScreen()
        }, weightedParam(marginStartDp = 3, marginEndDp = 3))
        vadPresetsRow.addView(presetChip("เต็มประโยค") {
            saveVadConfig(360, 3500)
            buildMainScreen()
        }, weightedParam(marginStartDp = 6))
        vadCard.addView(vadPresetsRow, matchWidth())

        val currentVadSilence = asrPrefs.getInt("vad_silence_ms", AudioCaptureService.DEFAULT_VAD_SILENCE_MS.toInt())
        val currentVadMax = asrPrefs.getInt("vad_max_ms", AudioCaptureService.DEFAULT_VAD_MAX_MS.toInt())

        addSlider(vadCard, "ระยะเงียบก่อนตัดประโยค", 140, 500, currentVadSilence, { "$it ms" }) { value ->
            saveVadConfig(value, asrPrefs.getInt("vad_max_ms", AudioCaptureService.DEFAULT_VAD_MAX_MS.toInt()))
        }
        addSlider(vadCard, "ความยาวสูงสุดต่อท่อน", 1400, 4200, currentVadMax, { "${String.format("%.1f", it / 1000.0)} วิ" }) { value ->
            saveVadConfig(asrPrefs.getInt("vad_silence_ms", AudioCaptureService.DEFAULT_VAD_SILENCE_MS.toInt()), value)
        }
        root.addView(vadCard, cardMargin())

        // SenseVoice ASR Config Card
        val asrCard = cardContainer()
        asrCard.addView(cardTitle("ASR Endpoint (SenseVoice)"))
        val endpointInput = EditText(this).apply {
            hint = "Endpoint URL"
            setText(asrPrefs.getString("endpoint", SenseVoiceClient.DEFAULT_ENDPOINT))
            setSingleLine(true)
            textSize = 13f
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_TEXT_MUTED)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = roundedDrawable(COLOR_INPUT_BG, dp(12), COLOR_BORDER)
        }
        asrCard.addView(endpointInput, matchWidth(marginBottomDp = 8))

        val modelInput = EditText(this).apply {
            hint = "Model Name (เช่น Sensvoice)"
            setText(asrPrefs.getString("model", SenseVoiceClient.DEFAULT_MODEL))
            setSingleLine(true)
            textSize = 13f
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_TEXT_MUTED)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = roundedDrawable(COLOR_INPUT_BG, dp(12), COLOR_BORDER)
        }
        asrCard.addView(modelInput, matchWidth(marginBottomDp = 8))

        val asrKeyInput = EditText(this).apply {
            hint = "ASR API Key (เว้นว่างได้ถ้าไม่ใช้)"
            setText(asrPrefs.getString("api_key", ""))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            textSize = 13f
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_TEXT_MUTED)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = roundedDrawable(COLOR_INPUT_BG, dp(12), COLOR_BORDER)
        }
        asrCard.addView(asrKeyInput, matchWidth(marginBottomDp = 10))
        asrCard.addView(secondaryButton("บันทึกค่า ASR") {
            asrPrefs.edit()
                .putString("endpoint", endpointInput.text?.toString().orEmpty().trim().ifBlank { SenseVoiceClient.DEFAULT_ENDPOINT })
                .putString("model", modelInput.text?.toString().orEmpty().trim().ifBlank { SenseVoiceClient.DEFAULT_MODEL })
                .putString("api_key", asrKeyInput.text?.toString().orEmpty().trim())
                .apply()
            sendBroadcast(Intent(ACTION_SETTINGS_CHANGED).setPackage(packageName))
            Toast.makeText(this, "บันทึกค่า SenseVoice ASR แล้ว", Toast.LENGTH_SHORT).show()
        }, matchWidth())
        root.addView(asrCard, cardMargin())

        // Gemini API Key Card
        val keyCard = cardContainer()
        keyCard.addView(cardTitle("Google Gemini API Key"))
        val apiKeyInput = EditText(this).apply {
            hint = "วาง Gemini API Key (จัดเก็บแบบเข้ารหัส)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            textSize = 14f
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_TEXT_MUTED)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedDrawable(COLOR_INPUT_BG, dp(12), COLOR_BORDER)
        }
        keyCard.addView(apiKeyInput, matchWidth(marginBottomDp = 10))
        keyCard.addView(secondaryButton("บันทึก Gemini API Key") {
            val value = apiKeyInput.text?.toString().orEmpty().trim()
            if (value.isBlank()) {
                Toast.makeText(this, "กรุณาวาง API Key ก่อนบันทึก", Toast.LENGTH_SHORT).show()
            } else {
                geminiKeyStore.save(value)
                apiKeyInput.text?.clear()
                refreshKeyIndicator()
                Toast.makeText(this, "บันทึก API Key เรียบร้อย", Toast.LENGTH_SHORT).show()
            }
        }, matchWidth())
        root.addView(keyCard, cardMargin())

        // Translation Prompt Card
        val s = settingsStore.load()
        val promptCard = cardContainer()
        promptCard.addView(cardTitle("แนวทางการแปล (Prompt เพิ่มเติม)"))
        promptCard.addView(TextView(this).apply {
            text = "ส่งบริบทคู่ (ต้นฉบับญี่ปุ่น/จีน → ไทย) 6 ประโยคล่าสุด + สรุปฉากเบื้องหลังอัตโนมัติ"
            textSize = 12f
            setTextColor(COLOR_TEXT_MUTED)
            setPadding(0, 0, 0, dp(10))
        })
        val promptInput = EditText(this).apply {
            hint = "ใส่สไตล์เพิ่มเติมได้ เช่น ภาษาพูดเป็นกันเอง คงอารมณ์ตัวละคร"
            setText(s.translationPrompt)
            minLines = 3
            maxLines = 6
            textSize = 14f
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_TEXT_MUTED)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedDrawable(COLOR_INPUT_BG, dp(12), COLOR_BORDER)
        }
        promptCard.addView(promptInput, matchWidth(marginBottomDp = 10))
        promptCard.addView(secondaryButton("บันทึก Prompt") {
            val value = promptInput.text?.toString().orEmpty().trim().take(4000)
            saveSettings { it.copy(translationPrompt = value) }
            Toast.makeText(this, "บันทึกแนวทางการแปลแล้ว", Toast.LENGTH_SHORT).show()
        }, matchWidth())
        root.addView(promptCard, cardMargin())

        // Overlay Studio Card
        val overlayCard = cardContainer()
        overlayCard.addView(cardTitle("ตกแต่งหน้าต่างลอย"))

        overlayPreviewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        overlayPreviewText = TextView(this).apply {
            text = "ตัวอย่างซับไทยไหลต่อเนื่อง จบประโยคเว้นวรรค 1 ครั้ง"
            gravity = Gravity.CENTER
        }
        overlayPreviewBox.addView(overlayPreviewText, matchWidth())
        overlayCard.addView(overlayPreviewBox, matchWidth(marginBottomDp = 14))
        refreshOverlayPreview(s)

        val presetsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(12))
        }
        presetsRow.addView(presetChip("Compact") {
            saveSettings { it.copy(fontSizeSp = 15f, backgroundAlpha = 0.55f, bilingual = false) }
            buildMainScreen()
        }, weightedParam(marginEndDp = 6))
        presetsRow.addView(presetChip("Readable") {
            saveSettings { it.copy(fontSizeSp = 21f, backgroundAlpha = 0.78f, bilingual = false) }
            buildMainScreen()
        }, weightedParam(marginStartDp = 3, marginEndDp = 3))
        presetsRow.addView(presetChip("Cinema") {
            saveSettings { it.copy(fontSizeSp = 24f, backgroundAlpha = 0.88f, overlayTextColor = Color.rgb(255, 224, 130), bilingual = false) }
            buildMainScreen()
        }, weightedParam(marginStartDp = 6))
        overlayCard.addView(presetsRow, matchWidth())

        addSlider(overlayCard, "ขนาดตัวอักษร", 12, 32, s.fontSizeSp.toInt(), { "$it sp" }) { value ->
            saveSettings { it.copy(fontSizeSp = value.toFloat()) }
            refreshOverlayPreview(settingsStore.load())
        }
        addSlider(overlayCard, "ความทึบพื้นหลัง", 0, 95, (s.backgroundAlpha * 100).toInt(), { "$it%" }) { value ->
            saveSettings { it.copy(backgroundAlpha = value / 100f) }
            refreshOverlayPreview(settingsStore.load())
        }
        addSlider(overlayCard, "ซ่อนแถบควบคุมอัตโนมัติ", 0, 15000, s.overlayAutoHideMs.toInt(), {
            if (it == 0) "ไม่ซ่อน" else "${it / 1000.0} วิ"
        }) { value ->
            saveSettings { it.copy(overlayAutoHideMs = value.toLong()) }
        }

        addColorSwatches(
            overlayCard,
            "สีตัวอักษร",
            listOf(Color.WHITE, Color.rgb(255, 224, 130), Color.rgb(128, 216, 255), Color.rgb(167, 243, 208), Color.rgb(249, 168, 212)),
            isTextColor = true
        )
        addColorSwatches(
            overlayCard,
            "สีพื้นหลัง",
            listOf(Color.BLACK, Color.rgb(12, 16, 24), Color.rgb(30, 41, 59), Color.rgb(15, 23, 42), Color.rgb(30, 27, 75)),
            isTextColor = false
        )
        root.addView(overlayCard, cardMargin())

        refreshKeyIndicator()
        restoreLastTelemetry()
    }

    private fun saveVadConfig(silenceMs: Int, maxMs: Int) {
        asrPrefs.edit()
            .putInt("vad_silence_ms", silenceMs.coerceIn(140, 500))
            .putInt("vad_max_ms", maxMs.coerceIn(1400, 4200))
            .apply()
        sendBroadcast(Intent(ACTION_SETTINGS_CHANGED).setPackage(packageName))
    }

    private fun updateTelemetry(state: String, detail: String) {
        val latencyMatch = Regex("LIVE=(\\d+)ms").find(detail)?.groupValues?.get(1)
            ?: Regex("(\\d+)ms").find(detail)?.groupValues?.get(1)
        if (latencyMatch != null) {
            metricLatencyValue.text = "${latencyMatch} ms"
        }

        when {
            state == "STOPPED" -> {
                isCapturing = false
                setIdleButton()
                setStatusPill("● หยุดแล้ว", COLOR_TEXT_MUTED, COLOR_SURFACE_ALT, COLOR_BORDER)
                metricStateValue.text = "หยุดแล้ว"
                statusSubText.text = "หยุดการทำงานทันทีเรียบร้อย"
            }
            state == "ERROR" || state.endsWith("_ERROR") || state == "TRANSLATION_QUOTA_EXCEEDED" -> {
                if (state == "ERROR") {
                    isCapturing = false
                    setIdleButton()
                }
                setStatusPill("● แจ้งเตือน", COLOR_RED, Color.rgb(55, 20, 24), Color.rgb(127, 29, 29))
                metricStateValue.text = if (state.contains("QUOTA")) "พักโควต้า" else if (state.startsWith("ASR")) "ASR ผิดพลาด" else "ผิดพลาด"
                statusSubText.text = detail.take(110).ifBlank { state }
            }
            state == "PIPELINE_STREAMING" -> {
                setStatusPill("● กำลังแปลสด", COLOR_ACCENT_LIGHT, Color.rgb(18, 36, 66), COLOR_ACCENT)
                metricStateValue.text = "กำลังแปล"
                statusSubText.text = detail.take(80)
            }
            state == "PIPELINE_OVERLAY" || state == "AUDIO_RUNNING" || state == "VAD_SPEECH" -> {
                setStatusPill("● กำลังแปลสด", COLOR_GREEN, Color.rgb(16, 42, 36), Color.rgb(22, 101, 74))
                metricStateValue.text = if (state == "VAD_SPEECH") "ฟังเสียงพูด" else "ทำงานปกติ"
                statusSubText.text = detail.take(90)
            }
            state == "PIPELINE_SILENT" -> {
                metricStateValue.text = "ข้ามเสียงเงียบ"
            }
            else -> {
                statusSubText.text = detail.take(90).ifBlank { state }
            }
        }
    }

    private fun restoreLastTelemetry() {
        val prefs = getSharedPreferences("runtime_diagnostics", MODE_PRIVATE)
        val state = prefs.getString("last_status", null) ?: return
        val detail = prefs.getString("last_detail", "").orEmpty()
        updateTelemetry(state, detail)
    }

    private fun refreshKeyIndicator() {
        val hasKey = geminiKeyStore.read().isNotBlank()
        metricKeyValue.text = if (hasKey) "พร้อมใช้ ✓" else "ยังไม่ใส่"
        metricKeyValue.setTextColor(if (hasKey) COLOR_GREEN else COLOR_AMBER)
    }

    private fun refreshOverlayPreview(s: UserSettings) {
        val alphaInt = (s.backgroundAlpha.coerceIn(0f, 1f) * 255).toInt()
        val bgColor = Color.argb(
            alphaInt,
            Color.red(s.overlayBackgroundColor),
            Color.green(s.overlayBackgroundColor),
            Color.blue(s.overlayBackgroundColor)
        )
        overlayPreviewBox.background = roundedDrawable(bgColor, dp(12), COLOR_BORDER)
        overlayPreviewText.setTextColor(s.overlayTextColor)
        overlayPreviewText.textSize = s.fontSizeSp.coerceIn(12f, 26f)
    }

    private fun setIdleButton() {
        startButton.text = "▶  เริ่มแปลซับสด"
        startButton.background = roundedDrawable(COLOR_ACCENT, dp(14), COLOR_ACCENT_LIGHT)
    }

    private fun setActiveButton() {
        startButton.text = "■  หยุดแปลซับสด"
        startButton.background = roundedDrawable(COLOR_RED, dp(14), Color.rgb(248, 113, 113))
    }

    private fun setStatusPill(text: String, textColor: Int, bgColor: Int, borderColor: Int) {
        statusBadge.text = text
        statusBadge.setTextColor(textColor)
        statusBadge.background = pillDrawable(bgColor, borderColor)
    }

    private fun cardContainer() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = roundedDrawable(COLOR_CARD, dp(18), COLOR_BORDER)
    }

    private fun cardTitle(title: String) = TextView(this).apply {
        text = title
        textSize = 15f
        setTextColor(COLOR_TEXT_PRIMARY)
        setTypeface(null, Typeface.BOLD)
        setPadding(0, 0, 0, dp(10))
    }

    private fun metricChip(label: String, initialValue: String, valueColor: Int): Pair<LinearLayout, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = roundedDrawable(COLOR_INPUT_BG, dp(12), COLOR_BORDER)
        }
        box.addView(TextView(this).apply {
            text = label
            textSize = 11f
            setTextColor(COLOR_TEXT_MUTED)
            gravity = Gravity.CENTER
        })
        val valView = TextView(this).apply {
            text = initialValue
            textSize = 13f
            setTextColor(valueColor)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, 0)
        }
        box.addView(valView)
        return box to valView
    }

    private fun secondaryButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 14f
        isAllCaps = false
        setTextColor(COLOR_TEXT_PRIMARY)
        setTypeface(null, Typeface.BOLD)
        background = roundedDrawable(COLOR_SURFACE_ALT, dp(12), COLOR_BORDER)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { onClick() }
    }

    private fun presetChip(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(COLOR_TEXT_PRIMARY)
        setTypeface(null, Typeface.BOLD)
        setPadding(dp(10), dp(10), dp(10), dp(10))
        background = roundedDrawable(COLOR_SURFACE_ALT, dp(10), COLOR_BORDER)
        setOnClickListener {
            onClick()
            Toast.makeText(this@MainActivity, "ใช้ค่า $label แล้ว", Toast.LENGTH_SHORT).show()
        }
    }

    private fun addSlider(
        parent: LinearLayout,
        label: String,
        minValue: Int,
        maxValue: Int,
        initial: Int,
        format: (Int) -> String,
        onSave: (Int) -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(2))
        }
        val labelView = TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
        }
        val valueView = TextView(this).apply {
            text = format(initial.coerceIn(minValue, maxValue))
            textSize = 13f
            setTextColor(COLOR_ACCENT_LIGHT)
            setTypeface(null, Typeface.BOLD)
        }
        row.addView(labelView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(valueView)
        parent.addView(row, matchWidth())

        val bar = SeekBar(this).apply {
            max = maxValue - minValue
            progress = (initial - minValue).coerceIn(0, max)
            progressTintList = ColorStateList.valueOf(COLOR_ACCENT)
            thumbTintList = ColorStateList.valueOf(COLOR_ACCENT_LIGHT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    valueView.text = format(progress + minValue)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    onSave(seekBar?.progress?.plus(minValue) ?: initial)
                }
            })
        }
        parent.addView(bar, matchWidth(marginBottomDp = 6))
    }

    private fun addColorSwatches(parent: LinearLayout, label: String, colors: List<Int>, isTextColor: Boolean) {
        parent.addView(TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, dp(10), 0, dp(8))
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        colors.forEach { color ->
            val swatch = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    setStroke(dp(2), Color.rgb(148, 163, 184))
                }
                setOnClickListener {
                    saveSettings {
                        if (isTextColor) it.copy(overlayTextColor = color) else it.copy(overlayBackgroundColor = color)
                    }
                    refreshOverlayPreview(settingsStore.load())
                }
            }
            val params = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                marginEnd = dp(12)
            }
            row.addView(swatch, params)
        }
        parent.addView(row, matchWidth(marginBottomDp = 4))
    }

    private fun roundedDrawable(fillColor: Int, radiusPx: Int, strokeColor: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx.toFloat()
        setColor(fillColor)
        setStroke(dp(1), strokeColor)
    }

    private fun pillDrawable(fillColor: Int, strokeColor: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(999).toFloat()
        setColor(fillColor)
        setStroke(dp(1), strokeColor)
    }

    private fun saveSettings(transform: (UserSettings) -> UserSettings) {
        settingsStore.update(transform)
        sendBroadcast(Intent(ACTION_SETTINGS_CHANGED).setPackage(packageName))
    }

    private fun requestPermissionsAndStart() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_AUDIO)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            pendingStartAfterOverlayPermission = true
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            Toast.makeText(this, "อนุญาตให้แสดงหน้าต่างลอย แล้วกลับมาที่แอป", Toast.LENGTH_LONG).show()
            return
        }
        requestProjectionPermission()
    }

    private fun requestProjectionPermission() {
        startActivityForResult(projectionManager.createScreenCaptureIntent(), REQUEST_PROJECTION)
    }

    @Deprecated("Deprecated in Android API; kept for compatibility with the current project")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) startCapture(data)
            else Toast.makeText(this, "ไม่ได้รับสิทธิ์จับเสียงระบบ", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startCapture(data: Intent) {
        val apiKey = geminiKeyStore.read()
        if (apiKey.isBlank()) {
            Toast.makeText(this, "กรุณาบันทึก Gemini API Key ก่อนเริ่มแปล", Toast.LENGTH_LONG).show()
            return
        }
        val serviceIntent = Intent(this, AudioCaptureService::class.java).apply {
            putExtra("media_projection_data", data)
            putExtra("result_code", RESULT_OK)
            putExtra("log_file_path", getLogFilePath())
            putExtra("gemini_api_key", apiKey)
            putExtra("translation_prompt", settingsStore.load().translationPrompt)
        }
        try {
            ContextCompat.startForegroundService(this, serviceIntent)
            isCapturing = true
            setActiveButton()
            setStatusPill("● กำลังเริ่ม...", COLOR_ACCENT_LIGHT, Color.rgb(18, 36, 66), COLOR_ACCENT)
            metricStateValue.text = "กำลังเริ่ม"
            statusSubText.text = "เชื่อมต่อ SenseVoice ASR + Gemini 3.5..."
            subtitleText.text = PLACEHOLDER_SUBTITLE
        } catch (error: Exception) {
            isCapturing = false
            setIdleButton()
            setStatusPill("● ผิดพลาด", COLOR_RED, Color.rgb(55, 20, 24), Color.rgb(127, 29, 29))
            metricStateValue.text = "ผิดพลาด"
            statusSubText.text = error.message ?: "เริ่ม Service ไม่สำเร็จ"
        }
    }

    private fun stopCapture() {
        isCapturing = false
        stopService(Intent(this, AudioCaptureService::class.java))
        setIdleButton()
        setStatusPill("● หยุดแล้ว", COLOR_TEXT_MUTED, COLOR_SURFACE_ALT, COLOR_BORDER)
        metricStateValue.text = "หยุดแล้ว"
        statusSubText.text = "หยุดการทำงานทันทีเรียบร้อย"
    }

    private fun getLogFilePath(): String {
        val dir = java.io.File(getExternalFilesDir(null), "Mimi").apply { mkdirs() }
        return java.io.File(dir, "subtitle_${System.currentTimeMillis()}.txt").absolutePath
    }

    private fun matchWidth(marginBottomDp: Int = 0) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(marginBottomDp)
        }

    private fun cardMargin() =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        }

    private fun weightedParam(marginStartDp: Int = 0, marginEndDp: Int = 0) =
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(marginStartDp)
            marginEnd = dp(marginEndDp)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_AUDIO && grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "ต้องอนุญาตไมโครโฟนเพื่อเริ่มจับเสียง", Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val REQUEST_AUDIO = 1001
        private const val REQUEST_PROJECTION = 1002
        private const val PLACEHOLDER_SUBTITLE = "ซับไตเติลที่แปลสดจะไหลขึ้นที่นี่และบนหน้าต่างลอย..."

        private val COLOR_BG = Color.rgb(11, 15, 23)
        private val COLOR_CARD = Color.rgb(20, 27, 41)
        private val COLOR_SURFACE_ALT = Color.rgb(28, 37, 56)
        private val COLOR_INPUT_BG = Color.rgb(13, 18, 29)
        private val COLOR_BORDER = Color.rgb(38, 50, 74)
        private val COLOR_ACCENT = Color.rgb(59, 130, 246)
        private val COLOR_ACCENT_LIGHT = Color.rgb(147, 197, 253)
        private val COLOR_GREEN = Color.rgb(52, 211, 153)
        private val COLOR_AMBER = Color.rgb(251, 191, 36)
        private val COLOR_RED = Color.rgb(239, 68, 68)
        private val COLOR_TEXT_PRIMARY = Color.rgb(248, 250, 252)
        private val COLOR_TEXT_SECONDARY = Color.rgb(203, 213, 225)
        private val COLOR_TEXT_MUTED = Color.rgb(148, 163, 184)

        const val ACTION_NEW_SUBTITLE = "com.mimi.livesubtitle.NEW_SUBTITLE"
        const val ACTION_SETTINGS_CHANGED = "com.mimi.livesubtitle.SETTINGS_CHANGED"
        const val ACTION_RUNTIME_STATUS = "com.mimi.livesubtitle.RUNTIME_STATUS"
    }
}
