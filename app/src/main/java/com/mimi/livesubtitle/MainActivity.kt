package com.mimi.livesubtitle

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var mediaProjectionManager: MediaProjectionManager
    private var isCapturing = false
    private val logFile: File by lazy {
        val dir = getExternalFilesDir(null) ?: File(cacheDir, "subtitles")
        dir.mkdirs()
        val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
        File(dir, "subtitle_${sdf.format(Date())}.txt")
    }

    private lateinit var btnStart: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvSubtitle: TextView

    private val subtitleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val text = intent.getStringExtra("subtitle_text") ?: return
            tvSubtitle.append(text + "\n")
            appendToLogFile(text)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        mediaProjectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        btnStart = findViewById(R.id.btn_start)
        tvStatus = findViewById(R.id.tv_status)
        tvSubtitle = findViewById(R.id.tv_subtitle)

        btnStart.setOnClickListener {
            if (isCapturing) {
                stopCapture()
            } else {
                requestPermissionsAndStart()
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1001)
        }
    }

    override fun onStart() {
        super.onStart()
        registerReceiver(
            subtitleReceiver,
            IntentFilter("com.mimi.livesubtitle.NEW_SUBTITLE"),
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SUBTITLE) == PackageManager.PERMISSION_GRANTED ? null : "จ.mimi.livesubtitle.permission.RECEIVE_SUBTITLE"
        )
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(subtitleReceiver)
        } catch (_: Exception) {}
    }

    private fun requestPermissionsAndStart() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 1001)
            return
        }
        val intent = mediaProjectionManager.createScreenCaptureIntent()
        startActivityForResult(intent, 1002)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1002 && resultCode == RESULT_OK && data != null) {
            startCapture(data)
        } else {
            Toast.makeText(this, getString(R.string.perm_projection_denied), Toast.LENGTH_SHORT).show()
        }
    }

    private fun startCapture(data: android.content.Intent) {
        val serviceIntent = android.content.Intent(this, AudioCaptureService::class.java).apply {
            putExtra("media_projection_data", data)
            putExtra("result_code", RESULT_OK)
            putExtra("log_file_path", logFile.absolutePath)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
        isCapturing = true
        btnStart.text = getString(R.string.btn_stop)
        tvStatus.text = getString(R.string.status_capturing)
        tvStatus.setTextColor(ContextCompat.getColor(this, R.color.colorAccent))
        tvSubtitle.text = ""
    }

    private fun stopCapture() {
        val intent = android.content.Intent(this, AudioCaptureService::class.java)
        stopService(intent)
        isCapturing = false
        btnStart.text = getString(R.string.btn_start)
        tvStatus.text = getString(R.string.status_stopped)
        tvStatus.setTextColor(ContextCompat.getColor(this, R.color.colorPrimary))
    }

    private fun appendToLogFile(text: String) {
        try {
            java.io.FileWriter(logFile, true).use { it.append(text + "\n") }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "อนุญาตการเข้าถึงเสียงแล้ว", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, getString(R.string.perm_audio_denied), Toast.LENGTH_LONG).show()
        }
    }
}
