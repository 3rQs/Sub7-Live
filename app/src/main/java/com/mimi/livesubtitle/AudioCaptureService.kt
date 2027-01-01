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
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileWriter

class AudioCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null
    private var coroutineScope: CoroutineScope? = null
    private var isRunning = false
    private var logFilePath: String? = null

    // PHASE 2: VAD + RateLimiter + Segmentation
    private val vad = VoiceActivityDetector(
        sampleRate = 44100,
        energyThreshold = 300.0,
        silenceDurationMs = 800,
        maxSegmentDurationMs = 5000
    )
    private val rateLimiter = MutableRateLimiter(minIntervalMs = 1500)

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

        // PHASE 2: ใช้ Coroutines แทน kotlin.concurrent.thread
        coroutineScope = CoroutineScope(Dispatchers.Default)
        captureJob = coroutineScope!!.launch {
            val buffer = ByteArray(minBufferSize * 2)
            while (isRunning && audioRecord != null) {
                val read = audioRecord!!.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val pcmData = java.util.Arrays.copyOf(buffer, read)
                    processAudioChunk(pcmData, sampleRate)
                }
            }
            audioRecord!!.stop()
            audioRecord!!.release()
        }
    }

    /**
     * PHASE 2: ประมวลผลชุดเสียงด้วย VAD + RateLimiter + Segmentation
     * กรองเสียงที่ไม่ใช่พูด buffer เป็นเซกเมนต์แล้วค่อยส่งไป Gemini
     */
    private fun processAudioChunk(pcm: ByteArray, sampleRate: Int) {
        val result = vad.process(pcm)

        when (result) {
            VoiceActivityDetector.SegmentResult.READY,
            VoiceActivityDetector.SegmentResult.MAX_DURATION -> {
                val segment = vad.takeSegment()
                if (segment.size > 1024) {
                    // PHASE 2: Rate Limiting กันการส่งบ่อยเกินไป
                    if (rateLimiter.tryAcquire()) {
                        sendSegmentToGemini(segment, sampleRate)
                    } else {
                        Log.w("Sub7Live", "Rate limit active, skipping segment")
                    }
                }
            }
            VoiceActivityDetector.SegmentResult.NONE -> {
                // ยังสะสมเสียงต่อไป
            }
        }
    }

    private fun sendSegmentToGemini(segment: ByteArray, sampleRate: Int) {
        coroutineScope!!.launch {
            val text = GeminiClient.sendAudioSuspend(this@AudioCaptureService, segment, sampleRate)
            if (text != null && text.isNotEmpty()) {
                // กลับไป main thread สำหรับ broadcast
                withContext(Dispatchers.Main) {
                    broadcastSubtitle(text)
                    appendLog(text)
                }
            } else {
                Log.w("Sub7Live", "Gemini returned empty result")
            }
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
        captureJob?.cancel()
        coroutineScope = null
        audioRecord?.release()
        mediaProjection?.unregisterCallback(null)
        mediaProjection?.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? = null
}
