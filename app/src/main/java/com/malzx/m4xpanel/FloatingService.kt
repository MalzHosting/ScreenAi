package com.malzx.m4xpanel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.app.NotificationCompat
import kotlin.math.abs

class FloatingService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var floatingRoot: FrameLayout
    private lateinit var iconView: ImageView
    private lateinit var menuWebView: WebView
    private lateinit var params: WindowManager.LayoutParams
    private var isMenuOpen = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 36
            y = 240
        }

        floatingRoot = FrameLayout(this)

        val sizePx = (62 * resources.displayMetrics.density).toInt()
        iconView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(sizePx, sizePx)
            setImageResource(R.drawable.ic_anime_float)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#0A0A0A"))
                setStroke(4, Color.WHITE)
            }
            clipToOutline = true
        }

        menuWebView = WebView(this).apply {
            visibility = View.GONE
            val w = (260 * resources.displayMetrics.density).toInt()
            val h = (260 * resources.displayMetrics.density).toInt()
            layoutParams = FrameLayout.LayoutParams(w, h)
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            addJavascriptInterface(MenuBridge(), "MenuBridge")
            loadUrl("file:///android_asset/floating_menu.html")
        }

        floatingRoot.addView(iconView)
        floatingRoot.addView(menuWebView)

        setupDragAndClick()
        windowManager.addView(floatingRoot, params)
    }

    private fun setupDragAndClick() {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isClick = false

        iconView.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isClick = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) isClick = false
                    params.x = initialX + dx
                    params.y = initialY + dy
                    windowManager.updateViewLayout(floatingRoot, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (isClick) {
                        v.performClick()
                        toggleMenu()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun toggleMenu() {
        isMenuOpen = !isMenuOpen
        iconView.visibility = if (isMenuOpen) View.GONE else View.VISIBLE
        menuWebView.visibility = if (isMenuOpen) View.VISIBLE else View.GONE
        windowManager.updateViewLayout(floatingRoot, params)
    }

    private fun startForegroundNotification() {
        val channelId = "m4x_overlay_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "M4-X Panel Service", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("M4-X PANEL")
            .setContentText("Floating overlay aktif")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .build()
        startForeground(101, notification)
    }

    inner class MenuBridge {
        @JavascriptInterface
        fun minimize() {
            menuWebView.post { if (isMenuOpen) toggleMenu() }
        }

        @JavascriptInterface
        fun rejectAll() {
            stopSelf()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::floatingRoot.isInitialized) {
            runCatching { windowManager.removeView(floatingRoot) }
        }
    }
}
