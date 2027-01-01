package com.mimi.livesubtitle

import android.app.Service
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaProjection
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioAttributes
import android.media.MediaRecorder
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.File
import java.io.FileWriter

class AudioCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: kotlin.concurrent.Thread? = null
    private var isRunning = false
    private var logFilePath: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra("result_code", android.app.Activity.RESULT_CANCELED) ?: android.app.Activity.RESULT_CANCELED
        val data = intent?.getParcelableExtra<Intent>("media_projection_data")
        logFilePath = intent?.getStringExtra("log_file_path")

        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = manager.getMediaProjection(resultCode, data)

        // ฟังกรณีระบบหยุดการแชร์สื่อ (เช่น ผู้ใช้กดหยุดจากแถบสถานะ หรือมีสายเรียกเข้า)
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i("Sub7Live", "MediaProjection stopped by system")
                stopSelf()
            }
        }, null)

        startForeground(1, buildNotification("Sub7-Live Subtitle", "กำลังจับเสียงระบบ..."))

        if (mediaProjection != null) {
            startAudioCapture()
        }
        return android.app.Service.START_STICKY
    }

    private fun startAudioCapture() {
        isRunning = true
        val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val sampleRate = 44100
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)

        audioRecord = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
            .setAudioFormat(sampleRate, channelConfig, audioFormat)
            .setBufferSizeInBytes(minBufferSize * 2)
            .setPlaybackCaptureConfig(config)
            .build()

        audioRecord!!.startRecording()

        captureThread = kotlin.concurrent.thread(name = "AudioCaptureThread", isDaemon = true) {
            val buffer = ByteArray(minBufferSize * 2)
            while (isRunning && audioRecord != null) {
                val read = audioRecord!!.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val pcmData = java.util.Arrays.copyOf(buffer, read)
                    GeminiClient.sendAudio(this@AudioCaptureService, pcmData, sampleRate) ?: run {
                        Log.w("Sub7Live", "Gemini returned empty result")
                    }
                }
            }
            audioRecord!!.stop()
            audioRecord!!.release()
        }
    }

    private fun broadcastSubtitle(text: String) {
        val intent = android.content.Intent("com.mimi.livesubtitle.NEW_SUBTITLE")
        intent.putExtra("subtitle_text", text)
        sendBroadcast(intent, "จ.mimi.livesubtitle.permission.RECEIVE_SUBTITLE")
    }

    private fun appendLog(text: String) {
        logFilePath?.let { path ->
            try {
                FileWriter(File(path), true).use { it.append(text + "\n") }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun buildNotification(title: String, content: String): android.app.Notification {
        val channelId = "sub7live_capture_channel"
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(channelId, "Sub7-Live Capture", android.app.NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager).createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
    }

    override fun onDestroy() {
        isRunning = false
        captureThread?.interrupt()
        audioRecord?.release()
        mediaProjection?.unregisterCallback(null)
        mediaProjection?.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = null
}
