package com.mimi.livesubtitle

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.text.InputType
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.mimi.livesubtitle.data.SettingsStore
import com.mimi.livesubtitle.data.GeminiKeyStore
import com.mimi.livesubtitle.data.UserSettings
import com.mimi.livesubtitle.data.PipelineMode

class MainActivity : AppCompatActivity() {
    private lateinit var projectionManager: MediaProjectionManager
    private val settingsStore by lazy { SettingsStore(this) }
    private val geminiKeyStore by lazy { GeminiKeyStore(this) }
    private var isCapturing = false
    private var pendingStartAfterOverlayPermission = false
    private lateinit var startButton: Button
    private lateinit var statusText: TextView
    private lateinit var subtitleText: TextView
    private lateinit var runtimeLog: TextView

    private val subtitleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_NEW_SUBTITLE -> {
                    val text = intent.getStringExtra("subtitle_text") ?: return
                    subtitleText.append(if (subtitleText.text.isNullOrBlank()) text else " $text")
                }
                ACTION_RUNTIME_STATUS -> {
                    val state = intent.getStringExtra("status") ?: "UNKNOWN"
                    val detail = intent.getStringExtra("detail").orEmpty()
                    statusText.text = "สถานะ: $state" + if (detail.isBlank()) "" else "\n$detail"
                    if (state == "STOPPED" || state == "ERROR") {
                        isCapturing = false
                        startButton.text = "เริ่มจับเสียงและแสดงหน้าต่างลอย"
                    }
                    runtimeLog.append(state + "  " + detail + "\n")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        if (pendingStartAfterOverlayPermission && Settings.canDrawOverlays(this)) {
            pendingStartAfterOverlayPermission = false
            requestProjectionPermission()
        }
    }

    private fun buildMainScreen() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(24))
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(TextView(this).apply {
            text = "Sub7-Live"
            textSize = 25f
            setTextColor(Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "หน้าต่างลอยเป็นพื้นที่แสดงคำบรรยายหลัก ปรับค่าจากหน้านี้หรือจากหน้าต่างลอยได้"
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(6), 0, dp(14))
        })

        startButton = Button(this).apply {
            text = "เริ่มจับเสียงและแสดงหน้าต่างลอย"
            setOnClickListener {
                if (isCapturing) stopCapture() else requestPermissionsAndStart()
            }
        }
        root.addView(startButton, matchWidth())

        statusText = TextView(this).apply {
            text = "สถานะ: ยังไม่เริ่ม"
            textSize = 13f
            setPadding(0, dp(10), 0, dp(10))
        }
        root.addView(statusText)

        root.addView(sectionTitle("สถานะระบบ / Runtime Diagnostics"))
        runtimeLog = TextView(this).apply {
            text = "ยังไม่มี Event จาก Service"
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(Color.rgb(24, 27, 34))
            setTextIsSelectable(true)
        }
        root.addView(runtimeLog, matchWidth())
        root.addView(Button(this).apply {
            text = "Export Runtime Log"
            setOnClickListener { exportRuntimeLog() }
        }, matchWidth())
        restoreRuntimeDiagnostics()

        root.addView(sectionTitle("Google Gemini API Key"))
        val apiKeyInput = EditText(this).apply {
            hint = "วาง Gemini API Key (จัดเก็บแบบเข้ารหัส)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
        }
        root.addView(apiKeyInput, matchWidth())
        root.addView(Button(this).apply {
            text = "บันทึก API Key แบบเข้ารหัส"
            setOnClickListener {
                val value = apiKeyInput.text?.toString().orEmpty().trim()
                if (value.isBlank()) Toast.makeText(this@MainActivity, "กรุณาวาง API Key ก่อนบันทึก", Toast.LENGTH_SHORT).show()
                else {
                    geminiKeyStore.save(value)
                    apiKeyInput.text?.clear()
                    Toast.makeText(this@MainActivity, "บันทึก API Key แล้ว", Toast.LENGTH_SHORT).show()
                }
            }
        }, matchWidth())

        val heading = sectionTitle("การตั้งค่าหน้าต่างลอย")
        root.addView(heading)
        val s = settingsStore.load()

        addSlider(root, "ขนาดตัวอักษร", 12, 32, s.fontSizeSp.toInt(), { "$it sp" }) { value ->
            saveSettings { current -> current.copy(fontSizeSp = value.toFloat()) }
        }
        addSlider(root, "ความทึบพื้นหลัง", 0, 95, (s.backgroundAlpha * 100).toInt(), { "$it%" }) { value ->
            saveSettings { current -> current.copy(backgroundAlpha = value / 100f) }
        }
        addSlider(root, "ซ่อนแถบควบคุมอัตโนมัติ", 0, 15000, s.overlayAutoHideMs.toInt(), {
            if (it == 0) "ไม่ซ่อน" else "${it / 1000.0} วินาที"
        }) { value ->
            saveSettings { current -> current.copy(overlayAutoHideMs = value.toLong()) }
        }
        root.addView(TextView(this).apply {
            text = "Prompt สำหรับกำหนดแนวทางการแปล (ไม่บังคับ)"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, dp(12), 0, dp(4))
        })
        val promptInput = EditText(this).apply {
            hint = "เช่น แปลไทยให้เป็นธรรมชาติ ใช้ภาษาพูด คงชื่อเฉพาะ และรักษาอารมณ์ของผู้พูด"
            setText(s.translationPrompt)
            minLines = 3
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.rgb(24, 27, 34))
        }
        root.addView(promptInput, matchWidth())
        root.addView(Button(this).apply {
            text = "บันทึก Prompt"
            setOnClickListener {
                val value = promptInput.text?.toString().orEmpty().trim().take(4000)
                saveSettings { it.copy(translationPrompt = value) }
                Toast.makeText(this@MainActivity, "บันทึก Prompt แล้ว", Toast.LENGTH_SHORT).show()
            }
        }, matchWidth())
        root.addView(TextView(this).apply {
            text = "ตรวจจับภาษาต้นทางอัตโนมัติ และแสดงคำแปลภาษาไทยเท่านั้น"
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(4), 0, dp(8))
        })

        root.addView(sectionTitle("โหมดประมวลผลเสียง (Cloud เท่านั้น)"))
        val selectedMode = s.pipelineMode
        val modeGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        val modeOptions = listOf(
            PipelineMode.FAST to "Fast — ส่งเสียงให้ Gemini แปลไทยในคำขอเดียว (ทดลอง)",
            PipelineMode.STREAMING to "Streaming — ASR ก่อน แล้วรับคำแปลทีละส่วนผ่าน SSE",
            PipelineMode.BALANCED to "Balanced — ASR แล้วแปลไทยแบบคำขอปกติ",
            PipelineMode.ACCURATE to "Accurate — แบ่งเสียงยาวขึ้น แล้ว ASR + แปลแยกขั้น"
        )
        val modeIds = mutableMapOf<Int, PipelineMode>()
        modeOptions.forEach { (mode, label) ->
            val option = RadioButton(this).apply {
                id = View.generateViewId()
                text = label
                setTextColor(Color.WHITE)
                textSize = 13f
                isChecked = mode == selectedMode
            }
            modeIds[option.id] = mode
            modeGroup.addView(option)
        }
        modeGroup.setOnCheckedChangeListener { group, checkedId ->
            modeIds[checkedId]?.let { mode ->
                saveSettings { it.copy(pipelineMode = mode) }
                Toast.makeText(this, "บันทึกโหมดแล้ว — มีผลเมื่อเริ่มจับเสียงครั้งถัดไป", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(modeGroup, matchWidth())
        root.addView(TextView(this).apply {
            text = "Streaming เป็นการสตรีมเฉพาะผลแปลข้อความหลัง ASR ไม่ใช่การสตรีมเสียงสด และยังต้องทดสอบกับ API Key บนอุปกรณ์จริง"
            textSize = 11f
            setTextColor(Color.LTGRAY)
            setPadding(0, dp(4), 0, dp(8))
        })

        root.addView(sectionTitle("สีคำบรรยาย"))
        addColorChoices(root, "สีตัวอักษร", listOf(Color.WHITE, Color.rgb(255,224,130), Color.rgb(128,216,255), Color.rgb(167,243,208), Color.rgb(249,168,212)), true)
        addColorChoices(root, "สีพื้นหลัง", listOf(Color.BLACK, Color.rgb(12,16,24), Color.rgb(30,41,59), Color.rgb(15,23,42), Color.rgb(30,27,75)), false)

        root.addView(sectionTitle("รูปแบบสำเร็จรูป"))
        val presets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        presets.addView(Button(this).apply {
            text = "Compact"
            setOnClickListener {
                saveSettings { it.copy(fontSizeSp = 15f, backgroundAlpha = 0.52f, bilingual = false) }
                Toast.makeText(this@MainActivity, "ใช้ Compact แล้ว", Toast.LENGTH_SHORT).show()
                rebuildSettingsScreen()
            }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        presets.addView(Button(this).apply {
            text = "Readable"
            setOnClickListener {
                saveSettings { it.copy(fontSizeSp = 22f, backgroundAlpha = 0.78f, bilingual = false) }
                Toast.makeText(this@MainActivity, "ใช้ Readable แล้ว", Toast.LENGTH_SHORT).show()
                rebuildSettingsScreen()
            }
        }, LinearLayout.LayoutParams(0, dp(48), 1f))
        root.addView(presets)

        root.addView(sectionTitle("ข้อความล่าสุด"))
        subtitleText = TextView(this).apply {
            text = "คำบรรยายจะแสดงในหน้าต่างลอยระหว่างจับเสียง"
            textSize = 16f
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(Color.rgb(24, 27, 34))
        }
        root.addView(subtitleText, matchWidth())
    }

    private var pendingExportText: String = ""

    private fun exportRuntimeLog() {
        val prefs = getSharedPreferences("runtime_diagnostics", MODE_PRIVATE)
        pendingExportText = buildString {
            appendLine("Sub7-Live Runtime Diagnostics")
            appendLine("Last status: " + prefs.getString("last_status", "UNKNOWN"))
            appendLine("Last detail: " + prefs.getString("last_detail", ""))
            appendLine()
            append(prefs.getString("history", "").orEmpty())
        }
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, "sub7-live-runtime-log.txt")
        }
        startActivityForResult(intent, REQUEST_EXPORT_LOG)
    }

    private fun restoreRuntimeDiagnostics() {
        val prefs = getSharedPreferences("runtime_diagnostics", MODE_PRIVATE)
        val state = prefs.getString("last_status", null)
        val detail = prefs.getString("last_detail", "").orEmpty()
        val history = prefs.getString("history", "").orEmpty()
        if (!state.isNullOrBlank()) {
            statusText.text = "สถานะ: $state" + if (detail.isBlank()) "" else "\n$detail"
        }
        runtimeLog.text = history.ifBlank { "ยังไม่มี Event จาก Service" }
    }

    private fun rebuildSettingsScreen() {
        buildMainScreen()
    }

    private fun sectionTitle(value: String) = TextView(this).apply {
        text = value
        textSize = 17f
        setTextColor(Color.rgb(125, 177, 255))
        setPadding(0, dp(18), 0, dp(8))
        setTypeface(null, android.graphics.Typeface.BOLD)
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
        val title = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f }
        fun show(v: Int) { title.text = "$label: ${format(v)}" }
        val bar = SeekBar(this).apply {
            max = maxValue - minValue
            progress = (initial - minValue).coerceIn(0, max)
        }
        show(initial.coerceIn(minValue, maxValue))
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = show(progress + minValue)
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) { onSave(seekBar?.progress?.plus(minValue) ?: initial) }
        })
        parent.addView(title)
        parent.addView(bar, matchWidth())
    }

    private fun addSwitch(parent: LinearLayout, label: String, initial: Boolean, onSave: (Boolean) -> Unit) {
        parent.addView(Switch(this).apply {
            text = label
            setTextColor(Color.WHITE)
            isChecked = initial
            setOnCheckedChangeListener { _, checked -> onSave(checked) }
        }, matchWidth())
    }

    private fun addColorChoices(parent: LinearLayout, label: String, colors: List<Int>, textColor: Boolean) {
        parent.addView(TextView(this).apply { text = label; setTextColor(Color.LTGRAY); textSize = 12f })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        colors.forEach { color ->
            row.addView(Button(this).apply {
                text = "●"
                setTextColor(color)
                textSize = 20f
                setOnClickListener {
                    saveSettings {
                        if (textColor) it.copy(overlayTextColor = color) else it.copy(overlayBackgroundColor = color)
                    }
                }
            }, LinearLayout.LayoutParams(0, dp(44), 1f))
        }
        parent.addView(row, matchWidth())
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
        if (requestCode == REQUEST_EXPORT_LOG && resultCode == RESULT_OK && data?.data != null) {
            runCatching {
                contentResolver.openOutputStream(data.data!!)?.bufferedWriter()?.use { it.write(pendingExportText) }
                    ?: error("Cannot open destination for log export")
                Toast.makeText(this, "Export Log สำเร็จ", Toast.LENGTH_LONG).show()
            }.onFailure { error ->
                Toast.makeText(this, "EXPORT_WRITE_FAILED: " + error.message, Toast.LENGTH_LONG).show()
            }
            pendingExportText = ""
        }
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
            putExtra("pipeline_mode", settingsStore.load().pipelineMode.name)
        }
        try {
            ContextCompat.startForegroundService(this, serviceIntent)
            isCapturing = true
            startButton.text = "หยุดจับเสียง"
            statusText.text = "สถานะ: ส่งคำสั่งเริ่ม Service แล้ว — รอผล..."
            runtimeLog.text = "ส่งคำสั่งเริ่ม Service\nรอ Runtime Event..."
            subtitleText.text = ""
        } catch (error: Exception) {
            isCapturing = false
            startButton.text = "เริ่มจับเสียงและแสดงหน้าต่างลอย"
            statusText.text = "สถานะ: ERROR — เริ่ม Service ไม่สำเร็จ"
            runtimeLog.text = error.stackTraceToString()
        }
    }

    private fun stopCapture() {
        stopService(Intent(this, AudioCaptureService::class.java))
        isCapturing = false
        startButton.text = "เริ่มจับเสียงและแสดงหน้าต่างลอย"
        statusText.text = "สถานะ: หยุดแล้ว"
    }

    private fun getLogFilePath(): String {
        val dir = java.io.File(getExternalFilesDir(null), "Mimi").apply { mkdirs() }
        return java.io.File(dir, "subtitle_${System.currentTimeMillis()}.txt").absolutePath
    }

    private fun matchWidth() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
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
        private const val REQUEST_EXPORT_LOG = 1003
        const val ACTION_NEW_SUBTITLE = "com.mimi.livesubtitle.NEW_SUBTITLE"
        const val ACTION_SETTINGS_CHANGED = "com.mimi.livesubtitle.SETTINGS_CHANGED"
        const val ACTION_RUNTIME_STATUS = "com.mimi.livesubtitle.RUNTIME_STATUS"
    }
}
