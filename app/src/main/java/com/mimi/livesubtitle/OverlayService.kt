package com.mimi.livesubtitle

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.content.ContextCompat

class OverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var subtitleTextView: TextView? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val subtitleReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val text = intent.getStringExtra("subtitle_text") ?: return
            mainHandler.post {
                subtitleTextView?.text = text
            }
        }
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        showOverlay()
        val filter = IntentFilter("com.mimi.livesubtitle.NEW_SUBTITLE")
        val permission = if (ContextCompat.checkSelfPermission(this, "จ.mimi.livesubtitle.permission.RECEIVE_SUBTITLE") == PackageManager.PERMISSION_GRANTED) null else "จ.mimi.livesubtitle.permission.RECEIVE_SUBTITLE"
        registerReceiver(subtitleReceiver, filter, permission, null)
        return android.app.Service.START_STICKY
    }

    override fun onDestroy() {
        hideOverlay()
        try {
            unregisterReceiver(subtitleReceiver)
        } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun showOverlay() {
        if (overlayView != null) return

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        params.y = 100

        overlayView = LayoutInflater.from(this).inflate(R.layout.overlay_subtitle, null)
        subtitleTextView = overlayView?.findViewById(R.id.tv_overlay_subtitle)

        windowManager?.addView(overlayView, params)
    }

    private fun hideOverlay() {
        overlayView?.let {
            windowManager?.removeView(it)
        }
        overlayView = null
        subtitleTextView = null
    }
}
