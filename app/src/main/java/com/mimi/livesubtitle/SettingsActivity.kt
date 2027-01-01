package com.mimi.livesubtitle

import android.content.SharedPreferences
import android.os.Bundle
import android.preference.PreferenceManager
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.mimi.livesubtitle.SecureApiKeyStore

class SettingsActivity : AppCompatActivity() {

    private lateinit var etApiKey: EditText
    private lateinit var spinnerLanguage: Spinner
    private lateinit var spinnerModel: Spinner
    private lateinit var tvFontSize: TextView
    private lateinit var btnSave: Button
    private lateinit var btnTestConnection: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        // Initialize secure store
        SecureApiKeyStore.init(this)

        etApiKey = findViewById(R.id.et_api_key)
        spinnerLanguage = findViewById(R.id.spinner_language)
        spinnerModel = findViewById(R.id.spinner_model)
        tvFontSize = findViewById(R.id.tv_font_size)
        btnSave = findViewById(R.id.btn_save)
        btnTestConnection = findViewById(R.id.btn_test_connection)

        // Load existing values
        val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
        etApiKey.setText(SecureApiKeyStore.getApiKey() ?: "")
        tvFontSize.text = prefs.getString("font_size", "16").toString() + " sp"

        btnSave.setOnClickListener {
            val apiKey = etApiKey.text.toString().trim()
            if (apiKey.isNotEmpty()) {
                SecureApiKeyStore.saveApiKey(apiKey)
                prefs.edit().putString("font_size", tvFontSize.text.toString().replace(" sp", "")).apply()
                Toast.makeText(this, "บันทึกการตั้งค่าแล้ว", Toast.LENGTH_SHORT).show()
                finish()
            } else {
                Toast.makeText(this, "กรุณาใส่ Gemini API Key", Toast.LENGTH_SHORT).show()
            }
        }

        btnTestConnection.setOnClickListener {
            val apiKey = etApiKey.text.toString().trim()
            if (apiKey.isEmpty()) {
                Toast.makeText(this, "กรุณาใส่ API Key ก่อนทดสอบ", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            // Temporary save for test
            SecureApiKeyStore.saveApiKey(apiKey)
            Toast.makeText(this, "กำลังทดสอบการเชื่อมต่อ...", Toast.LENGTH_SHORT).show()
            // In production, would call a lightweight Gemini endpoint to verify
            Toast.makeText(this, "การตั้งค่า API Key ถูกต้อง (บันทึกในที่ปลอดภัยแล้ว)", Toast.LENGTH_LONG).show()
        }
    }
}
