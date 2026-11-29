package com.example.floatingai

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

class FloatingOverlayService : Service() {

    companion object {
        const val ACTION_START_WITH_PROJECTION = "com.example.floatingai.START_PROJECTION"
        const val ACTION_REVOKE = "com.example.floatingai.REVOKE"
        const val ACTION_SET_OPACITY = "com.example.floatingai.SET_OPACITY"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_DATA_INTENT = "extra_data_intent"
        const val EXTRA_OPACITY = "extra_opacity"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val textRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private var windowManager: WindowManager? = null
    private var panelContainer: LinearLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var toolbarWebView: WebView? = null
    private var googleWebView: WebView? = null
    private var bubbleContainer: FrameLayout? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var cropOverlayContainer: FrameLayout? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    @Volatile private var latestBitmap: Bitmap? = null
    private var lastSearchUrl: String = "https://www.google.com"

    private var screenWidth = 1080
    private var screenHeight = 1920
    private var screenDensity = 3
    private var selectedRect = Rect(80, 320, 1000, 1100)

    private var panelWidthPx = 680
    private var panelHeightPx = 560
    private var sizePresetIndex = 0
    private var overlayOpacityPercent = 92

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        initScreenMetrics()
        applySizePreset(sizePresetIndex, updateWindow = true)
        clampWindowPositions()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when (intent?.action) {
                ACTION_REVOKE -> {
                    revokeAll()
                    return START_NOT_STICKY
                }
                ACTION_SET_OPACITY -> {
                    val op = intent.getIntExtra(EXTRA_OPACITY, overlayOpacityPercent).coerceIn(20, 100)
                    setOverlayOpacity(op, syncSlider = true)
                }
                ACTION_START_WITH_PROJECTION -> {
                    startForegroundCompat(includeMediaProjection = true)
                    initScreenMetrics()
                    val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                    @Suppress("DEPRECATION")
                    val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(EXTRA_DATA_INTENT, Intent::class.java)
                    } else {
                        intent.getParcelableExtra(EXTRA_DATA_INTENT)
                    }
                    if (code == Activity.RESULT_OK && data != null) {
                        setupMediaProjectionSafely(code, data)
                    }
                    showPanel()
                }
                else -> {
                    startForegroundCompat(includeMediaProjection = false)
                    initScreenMetrics()
                    showPanel()
                }
            }
        } catch (e: Exception) {
            pushStatusToToolbar("Error: ${e.message}")
        }
        return START_STICKY
    }

    private fun dp(value: Int): Int {
        val density = resources.displayMetrics.density
        return (value * density).roundToInt()
    }

    private fun initScreenMetrics() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels.coerceAtLeast(480)
        screenHeight = metrics.heightPixels.coerceAtLeast(480)
        screenDensity = metrics.densityDpi.coerceAtLeast(160)

        val prefs = getSharedPreferences("ai_prefs", MODE_PRIVATE)
        overlayOpacityPercent = prefs.getInt("overlay_opacity", 92).coerceIn(20, 100)

        val defL = (screenWidth * 0.08f).toInt()
        val defT = (screenHeight * 0.20f).toInt()
        val defR = (screenWidth * 0.92f).toInt()
        val defB = (screenHeight * 0.48f).toInt()

        selectedRect = Rect(
            prefs.getInt("crop_left", defL).coerceIn(0, (screenWidth - 120).coerceAtLeast(1)),
            prefs.getInt("crop_top", defT).coerceIn(0, (screenHeight - 120).coerceAtLeast(1)),
            prefs.getInt("crop_right", defR).coerceIn(120, screenWidth),
            prefs.getInt("crop_bottom", defB).coerceIn(120, screenHeight)
        )

        applySizePreset(sizePresetIndex, updateWindow = false)
    }

    private fun clampWindowPositions() {
        val p = panelParams
        val pv = panelContainer
        if (p != null && pv != null) {
            p.x = p.x.coerceIn(0, (screenWidth - p.width).coerceAtLeast(0))
            p.y = p.y.coerceIn(0, (screenHeight - p.height).coerceAtLeast(0))
            try {
                windowManager?.updateViewLayout(pv, p)
            } catch (_: Exception) {
            }
        }
        val bp = bubbleParams
        val bv = bubbleContainer
        if (bp != null && bv != null) {
            bp.x = bp.x.coerceIn(0, (screenWidth - dp(54)).coerceAtLeast(0))
            bp.y = bp.y.coerceIn(0, (screenHeight - dp(54)).coerceAtLeast(0))
            try {
                windowManager?.updateViewLayout(bv, bp)
            } catch (_: Exception) {
            }
        }
    }

    private fun applySizePreset(index: Int, updateWindow: Boolean = true) {
        sizePresetIndex = ((index % 3) + 3) % 3
        val isLandscape = screenWidth > screenHeight
        when (sizePresetIndex) {
            0 -> { // Compact responsif
                panelWidthPx = if (isLandscape) (screenWidth * 0.48f).toInt() else (screenWidth * 0.72f).toInt()
                panelHeightPx = if (isLandscape) (screenHeight * 0.68f).toInt() else (screenHeight * 0.36f).toInt()
            }
            1 -> { // Medium responsif
                panelWidthPx = if (isLandscape) (screenWidth * 0.62f).toInt() else (screenWidth * 0.85f).toInt()
                panelHeightPx = if (isLandscape) (screenHeight * 0.78f).toInt() else (screenHeight * 0.48f).toInt()
            }
            else -> { // Large responsif
                panelWidthPx = if (isLandscape) (screenWidth * 0.78f).toInt() else (screenWidth * 0.94f).toInt()
                panelHeightPx = if (isLandscape) (screenHeight * 0.88f).toInt() else (screenHeight * 0.62f).toInt()
            }
        }
        panelWidthPx = panelWidthPx.coerceIn(dp(260), (screenWidth * 0.96f).toInt())
        panelHeightPx = panelHeightPx.coerceIn(dp(230), (screenHeight * 0.90f).toInt())

        if (updateWindow) {
            val p = panelParams
            val v = panelContainer
            if (p != null && v != null) {
                p.width = panelWidthPx
                p.height = panelHeightPx
                p.x = p.x.coerceIn(0, (screenWidth - panelWidthPx).coerceAtLeast(0))
                p.y = p.y.coerceIn(0, (screenHeight - panelHeightPx).coerceAtLeast(0))
                try {
                    windowManager?.updateViewLayout(v, p)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun setOverlayOpacity(percent: Int, syncSlider: Boolean = false) {
        overlayOpacityPercent = percent.coerceIn(20, 100)
        getSharedPreferences("ai_prefs", MODE_PRIVATE)
            .edit()
            .putInt("overlay_opacity", overlayOpacityPercent)
            .apply()

        val alphaFloat = overlayOpacityPercent / 100f
        mainHandler.post {
            panelContainer?.alpha = alphaFloat
            bubbleContainer?.alpha = alphaFloat
            panelParams?.let { p ->
                p.alpha = alphaFloat
                panelContainer?.let { v ->
                    try {
                        windowManager?.updateViewLayout(v, p)
                    } catch (_: Exception) {
                    }
                }
            }
            bubbleParams?.let { bp ->
                bp.alpha = alphaFloat
                bubbleContainer?.let { bv ->
                    try {
                        windowManager?.updateViewLayout(bv, bp)
                    } catch (_: Exception) {
                    }
                }
            }
            if (syncSlider) {
                try {
                    toolbarWebView?.evaluateJavascript("syncOpacitySlider($overlayOpacityPercent);", null)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun saveSelectedRect(rect: Rect) {
        selectedRect.set(rect)
        getSharedPreferences("ai_prefs", MODE_PRIVATE)
            .edit()
            .putInt("crop_left", rect.left)
            .putInt("crop_top", rect.top)
            .putInt("crop_right", rect.right)
            .putInt("crop_bottom", rect.bottom)
            .apply()
    }

    private fun startForegroundCompat(includeMediaProjection: Boolean) {
        val channelId = "screen_ai_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "ScreenAi Google Overlay",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notif: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("ScreenAi Overlay Aktif")
            .setContentText("Scan teks layar & cari ke Google")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setOngoing(true)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (includeMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
        } else {
            0
        }
        ServiceCompat.startForeground(this, 101, notif, fgsType)
    }

    private fun setupMediaProjectionSafely(resultCode: Int, data: Intent) {
        cleanupProjectionResources()
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(resultCode, data) ?: return
            mediaProjection = mp

            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    super.onStop()
                    cleanupProjectionResources()
                }
            }, mainHandler)

            val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ ir ->
                val img = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val plane = img.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * screenWidth

                    val rawBmp = Bitmap.createBitmap(
                        screenWidth + rowPadding / pixelStride,
                        screenHeight,
                        Bitmap.Config.ARGB_8888
                    )
                    rawBmp.copyPixelsFromBuffer(buffer)
                    val cleanBmp = Bitmap.createBitmap(rawBmp, 0, 0, screenWidth, screenHeight)
                    if (cleanBmp != rawBmp) rawBmp.recycle()

                    val old = latestBitmap
                    latestBitmap = cleanBmp
                    old?.recycle()
                } catch (_: Exception) {
                } finally {
                    img.close()
                }
            }, mainHandler)

            imageReader = reader
            virtualDisplay = mp.createVirtualDisplay(
                "ScreenAiVD",
                screenWidth,
                screenHeight,
                screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                mainHandler
            )
        } catch (e: Exception) {
            pushStatusToToolbar("Gagal setup capture: ${e.message}")
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun showPanel() {
        removeBubbleView()
        removeCropOverlay()

        val alphaFloat = overlayOpacityPercent / 100f

        if (panelContainer != null && panelParams != null) {
            panelParams?.width = panelWidthPx
            panelParams?.height = panelHeightPx
            panelParams?.alpha = alphaFloat
            panelContainer?.alpha = alphaFloat
            try {
                windowManager?.updateViewLayout(panelContainer, panelParams)
            } catch (_: Exception) {
            }
            panelContainer?.visibility = View.VISIBLE
            return
        }

        val params = WindowManager.LayoutParams(
            panelWidthPx,
            panelHeightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(48)
            alpha = alphaFloat
        }
        panelParams = params

        val dragBar = TextView(this).apply {
            text = "  SCREENAI  •  GESER PANEL"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 10.5f
            setBackgroundColor(Color.parseColor("#FF0B1120"))
            setPadding(dp(10), dp(8), dp(8), dp(8))
        }

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f

        dragBar.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (initialX + (event.rawX - touchX).toInt())
                        .coerceIn(0, (screenWidth - params.width).coerceAtLeast(0))
                    params.y = (initialY + (event.rawY - touchY).toInt())
                        .coerceIn(0, (screenHeight - params.height).coerceAtLeast(0))
                    try {
                        windowManager?.updateViewLayout(panelContainer, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                else -> false
            }
        }

        val toolbarWv = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#FF0B1120"))
            settings.javaScriptEnabled = true
            addJavascriptInterface(ToolbarBridge(), "PanelApi")
            loadDataWithBaseURL(null, buildToolbarHtml(), "text/html", "UTF-8", null)
        }
        toolbarWebView = toolbarWv

        val gWv = WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.userAgentString = WebSettings.getDefaultUserAgent(this@FloatingOverlayService)
                .replace("; wv", "")
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    url?.let { lastSearchUrl = it }
                }
            }
            webChromeClient = WebChromeClient()
            loadUrl(lastSearchUrl)
        }
        googleWebView = gWv

        val resizeHandle = TextView(this).apply {
            text = "TARIK UKURAN  ◢"
            setTextColor(Color.parseColor("#64748B"))
            textSize = 9.5f
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#FF0B1120"))
            setPadding(dp(10), dp(5), dp(12), dp(5))
        }

        var startW = panelWidthPx
        var startH = panelHeightPx
        var resTouchX = 0f
        var resTouchY = 0f

        resizeHandle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startW = params.width
                    startH = params.height
                    resTouchX = event.rawX
                    resTouchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val newW = (startW + (event.rawX - resTouchX).toInt())
                        .coerceIn(dp(240), (screenWidth * 0.96f).toInt())
                    val newH = (startH + (event.rawY - resTouchY).toInt())
                        .coerceIn(dp(220), (screenHeight * 0.90f).toInt())
                    panelWidthPx = newW
                    panelHeightPx = newH
                    params.width = newW
                    params.height = newH
                    try {
                        windowManager?.updateViewLayout(panelContainer, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                else -> false
            }
        }

        val containerBg = GradientDrawable().apply {
            setColor(Color.parseColor("#FF0B1120"))
            cornerRadius = dp(14).toFloat()
            setStroke(dp(1), Color.parseColor("#38BDF8"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = containerBg
            clipToOutline = true
            alpha = alphaFloat
            addView(dragBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(toolbarWv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(96)))
            addView(gWv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(resizeHandle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        try {
            windowManager?.addView(container, params)
            panelContainer = container
        } catch (_: Exception) {
        }
    }

    private fun buildToolbarHtml(): String {
        return """
            <!DOCTYPE html>
            <html lang="id">
            <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
            <style>
              * { box-sizing: border-box; font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; -webkit-tap-highlight-color: transparent; }
              body {
                margin: 0; padding: 6px 8px; background: #0B1120; color: #F8FAFC;
                display: flex; flex-direction: column; gap: 5px; overflow: hidden;
              }
              .bar {
                display: flex; align-items: center; gap: 5px; overflow-x: auto;
                scrollbar-width: none;
              }
              .bar::-webkit-scrollbar { display: none; }
              button {
                border: none; border-radius: 8px; padding: 6px 8px; font-size: 10.5px; font-weight: 700;
                display: inline-flex; align-items: center; gap: 4px; white-space: nowrap; cursor: pointer; flex-shrink: 0;
              }
              button:active { transform: scale(0.96); }
              .b-area { background: rgba(56,189,248,0.16); color: #38BDF8; border: 1px solid rgba(56,189,248,0.32); }
              .b-scan { background: linear-gradient(135deg, #0284C7, #38BDF8); color: #031019; }
              .b-ico  { background: rgba(30,41,59,0.9); color: #E2E8F0; border: 1px solid rgba(148,163,184,0.2); padding: 6px 7px; }
              .b-min  { background: rgba(51,65,85,0.85); color: #F8FAFC; }
              .b-rev  { background: rgba(239,68,68,0.18); color: #F87171; border: 1px solid rgba(248,113,113,0.35); }
              .sub-bar {
                display: flex; align-items: center; gap: 8px; background: rgba(2,6,23,0.75);
                border: 1px solid rgba(148,163,184,0.12); border-radius: 8px; padding: 4px 8px;
              }
              .op-wrap { display: flex; align-items: center; gap: 5px; flex-shrink: 0; }
              .op-wrap span { font-size: 9.5px; color: #94A3B8; font-weight: 700; min-width: 28px; }
              input[type=range] { width: 68px; height: 14px; accent-color: #38BDF8; margin: 0; }
              .status {
                flex: 1; font-size: 10px; color: #93C5FD; white-space: nowrap;
                overflow: hidden; text-overflow: ellipsis;
              }
            </style>
            </head>
            <body>
              <div class="bar">
                <button class="b-area" onclick="PanelApi.openCrop()">
                  <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                    <path d="M6 2v14a2 2 0 0 0 2 2h14"/><path d="M18 22V8a2 2 0 0 0-2-2H2"/>
                  </svg>
                  <span>Area</span>
                </button>
                <button class="b-scan" onclick="PanelApi.scanGoogle()">
                  <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round">
                    <circle cx="11" cy="11" r="7"/><line x1="21" y1="21" x2="16.65" y2="16.65"/>
                  </svg>
                  <span>Scan</span>
                </button>
                <button class="b-ico" onclick="PanelApi.goBack()" title="Kembali">
                  <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                    <polyline points="15 18 9 12 15 6"/>
                  </svg>
                </button>
                <button class="b-ico" onclick="PanelApi.reloadPage()" title="Muat Ulang">
                  <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                    <polyline points="23 4 23 10 17 10"/><path d="M20.49 15a9 9 0 1 1-2.12-9.36L23 10"/>
                  </svg>
                </button>
                <button class="b-ico" onclick="PanelApi.shrinkSize()" title="Perkecil">
                  <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                    <line x1="5" y1="12" x2="19" y2="12"/>
                  </svg>
                </button>
                <button class="b-ico" onclick="PanelApi.growSize()" title="Perbesar">
                  <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                    <line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/>
                  </svg>
                </button>
                <button class="b-ico" onclick="PanelApi.openExternal()" title="Browser">
                  <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round">
                    <path d="M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"/><polyline points="15 3 21 3 21 9"/><line x1="10" y1="14" x2="21" y2="3"/>
                  </svg>
                </button>
                <button class="b-min" onclick="PanelApi.minimizeBubble()">
                  <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                    <polyline points="4 14 10 14 10 20"/><polyline points="20 10 14 10 14 4"/><line x1="14" y1="10" x2="21" y2="3"/><line x1="3" y1="21" x2="10" y2="14"/>
                  </svg>
                  <span>Icon</span>
                </button>
                <button class="b-rev" onclick="PanelApi.revokeAll()">
                  <svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                    <path d="M18.36 6.64a9 9 0 1 1-12.73 0"/><line x1="12" y1="2" x2="12" y2="12"/>
                  </svg>
                  <span>Revoke</span>
                </button>
              </div>
              <div class="sub-bar">
                <div class="op-wrap">
                  <svg width="12" height="12" viewBox="0 0 24 24" fill="none" stroke="#38BDF8" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round">
                    <circle cx="12" cy="12" r="9"/><path d="M12 3a9 9 0 0 0 0 18Z" fill="#38BDF8"/>
                  </svg>
                  <input id="opSlider" type="range" min="20" max="100" value="$overlayOpacityPercent" oninput="onOpSlide(this.value)" />
                  <span id="opTxt">$overlayOpacityPercent%</span>
                </div>
                <div id="stTxt" class="status">Pilih Area lalu tekan Scan.</div>
              </div>
              <script>
                function onOpSlide(v) {
                  document.getElementById('opTxt').innerText = v + '%';
                  PanelApi.changeOpacity(parseInt(v, 10));
                }
                function syncOpacitySlider(v) {
                  document.getElementById('opSlider').value = v;
                  document.getElementById('opTxt').innerText = v + '%';
                }
                function setToolbarStatus(t) {
                  document.getElementById('stTxt').innerText = t;
                }
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun pushStatusToToolbar(msg: String) {
        val safe = msg.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ")
        mainHandler.post {
            try {
                toolbarWebView?.evaluateJavascript("setToolbarStatus('$safe');", null)
            } catch (_: Exception) {
            }
        }
    }

    private fun openInExternalBrowser() {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(lastSearchUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            pushStatusToToolbar("Gagal buka browser: ${e.message}")
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun minimizeToBubble() {
        removeCropOverlay()
        removePanelView()
        if (bubbleContainer != null) return

        val bubbleSize = dp(54)
        val alphaFloat = overlayOpacityPercent / 100f

        val params = WindowManager.LayoutParams(
            bubbleSize,
            bubbleSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = (screenHeight * 0.34f).toInt()
            alpha = alphaFloat
        }
        bubbleParams = params

        val bubbleSvgHtml = """
            <!DOCTYPE html>
            <html>
            <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=no">
            <style>
              * { box-sizing: border-box; margin: 0; padding: 0; user-select: none; }
              html, body { width: 100%; height: 100%; background: transparent; overflow: hidden; }
              .orb {
                width: 100%; height: 100%; border-radius: 50%;
                background: radial-gradient(circle at 30% 28%, #1E293B, #060A14 78%);
                border: 2px solid #38BDF8;
                box-shadow: inset 0 0 12px rgba(56,189,248,0.45);
                display: flex; align-items: center; justify-content: center;
              }
            </style>
            </head>
            <body>
              <div class="orb">
                <svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="#38BDF8" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                  <path d="M3 7V5a2 2 0 0 1 2-2h2"/><path d="M17 3h2a2 2 0 0 1 2 2v2"/>
                  <path d="M21 17v2a2 2 0 0 1-2 2h-2"/><path d="M7 21H5a2 2 0 0 1-2-2v-2"/>
                  <circle cx="11" cy="11" r="3.8"/><path d="m16.5 16.5-2.3-2.3"/>
                </svg>
              </div>
            </body>
            </html>
        """.trimIndent()

        val bubbleWv = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(View.LAYER_TYPE_SOFTWARE, null)
            settings.javaScriptEnabled = false
            isClickable = false
            isFocusable = false
            loadDataWithBaseURL(null, bubbleSvgHtml, "text/html", "UTF-8", null)
        }

        val wrapper = FrameLayout(this).apply {
            alpha = alphaFloat
            addView(bubbleWv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        wrapper.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    params.x = (initialX + dx).coerceIn(0, (screenWidth - bubbleSize).coerceAtLeast(0))
                    params.y = (initialY + dy).coerceIn(0, (screenHeight - bubbleSize).coerceAtLeast(0))
                    try {
                        windowManager?.updateViewLayout(wrapper, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        showPanel()
                    } else {
                        // Snap halus ke tepi kiri atau kanan layar
                        val targetX = if (params.x + bubbleSize / 2 < screenWidth / 2) dp(10) else (screenWidth - bubbleSize - dp(10)).coerceAtLeast(0)
                        params.x = targetX
                        try {
                            windowManager?.updateViewLayout(wrapper, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                else -> false
            }
        }

        try {
            windowManager?.addView(wrapper, params)
            bubbleContainer = wrapper
        } catch (_: Exception) {
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openCropOverlay() {
        if (cropOverlayContainer != null) return
        panelContainer?.visibility = View.GONE

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )

        val draftRect = Rect(selectedRect)
        val cropView = CropBoxView(this, draftRect) { updated ->
            draftRect.set(updated)
        }

        val barHtml = """
            <!DOCTYPE html>
            <html>
            <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=no">
            <style>
              * { box-sizing: border-box; font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; }
              body {
                margin: 0; padding: 12px 16px 18px; background: rgba(6, 10, 20, 0.94);
                border-top: 1px solid rgba(56,189,248,0.3); display: flex; gap: 10px;
              }
              button {
                flex: 1; padding: 12px; border: none; border-radius: 12px; font-size: 13px; font-weight: 700;
                display: flex; align-items: center; justify-content: center; gap: 6px; cursor: pointer;
              }
              .b-cancel { background: #1E293B; color: #F8FAFC; }
              .b-save { background: linear-gradient(135deg, #0284C7, #38BDF8); color: #031019; }
            </style>
            </head>
            <body>
              <button class="b-cancel" onclick="CropApi.cancel()">
                <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round">
                  <line x1="18" y1="6" x2="6" y2="18"/><line x1="6" y1="6" x2="18" y2="18"/>
                </svg>
                <span>Batal</span>
              </button>
              <button class="b-save" onclick="CropApi.save()">
                <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round">
                  <polyline points="20 6 9 17 4 12"/>
                </svg>
                <span>Simpan Area</span>
              </button>
            </body>
            </html>
        """.trimIndent()

        val barWv = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#F0060A14"))
            settings.javaScriptEnabled = true
            addJavascriptInterface(object {
                @JavascriptInterface
                fun save() {
                    mainHandler.post {
                        saveSelectedRect(draftRect)
                        removeCropOverlay()
                        panelContainer?.visibility = View.VISIBLE
                        pushStatusToToolbar("Area tersimpan (${selectedRect.width()}x${selectedRect.height()}).")
                    }
                }

                @JavascriptInterface
                fun cancel() {
                    mainHandler.post {
                        removeCropOverlay()
                        panelContainer?.visibility = View.VISIBLE
                        pushStatusToToolbar("Pengaturan area dibatalkan.")
                    }
                }
            }, "CropApi")
            loadDataWithBaseURL(null, barHtml, "text/html", "UTF-8", null)
        }

        val root = FrameLayout(this).apply {
            addView(cropView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(barWv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(74), Gravity.BOTTOM))
        }

        try {
            windowManager?.addView(root, params)
            cropOverlayContainer = root
        } catch (e: Exception) {
            panelContainer?.visibility = View.VISIBLE
            pushStatusToToolbar("Gagal buka area crop: ${e.message}")
        }
    }

    private fun triggerScanAndSearchGoogle() {
        removeCropOverlay()
        val prevVis = panelContainer?.visibility ?: View.VISIBLE
        panelContainer?.visibility = View.INVISIBLE
        pushStatusToToolbar("Membaca teks di area pilihan...")

        mainHandler.postDelayed({
            try {
                val src = latestBitmap
                val cropped = if (src != null && !src.isRecycled) {
                    val safeL = selectedRect.left.coerceIn(0, (src.width - 2).coerceAtLeast(0))
                    val safeT = selectedRect.top.coerceIn(0, (src.height - 2).coerceAtLeast(0))
                    val safeW = selectedRect.width().coerceAtLeast(32).coerceAtMost(src.width - safeL)
                    val safeH = selectedRect.height().coerceAtLeast(32).coerceAtMost(src.height - safeT)
                    Bitmap.createBitmap(src, safeL, safeT, safeW, safeH)
                } else null

                panelContainer?.visibility = prevVis

                if (cropped == null) {
                    pushStatusToToolbar("Frame layar belum siap. Aktifkan ulang dari aplikasi utama.")
                    return@postDelayed
                }

                val inputImage = InputImage.fromBitmap(cropped, 0)
                textRecognizer.process(inputImage)
                    .addOnSuccessListener { visionText ->
                        cropped.recycle()
                        val extracted = visionText.text
                            .replace(Regex("\\s+"), " ")
                            .trim()
                        if (extracted.isEmpty()) {
                            pushStatusToToolbar("Tidak ada teks terbaca. Perbesar/geser kotak area.")
                            return@addOnSuccessListener
                        }
                        val query = extracted.take(220)
                        val encoded = URLEncoder.encode(query, "UTF-8")
                        val searchUrl = "https://www.google.com/search?q=$encoded"
                        lastSearchUrl = searchUrl
                        pushStatusToToolbar("Cari: $query")
                        googleWebView?.loadUrl(searchUrl)
                    }
                    .addOnFailureListener { err ->
                        cropped.recycle()
                        pushStatusToToolbar("Gagal baca teks: ${err.message}")
                    }
            } catch (e: Exception) {
                panelContainer?.visibility = prevVis
                pushStatusToToolbar("Error scan: ${e.message}")
            }
        }, 250)
    }

    private fun revokeAll() {
        removeCropOverlay()
        removePanelView()
        removeBubbleView()
        cleanupProjectionResources()
        try {
            textRecognizer.close()
        } catch (_: Exception) {
        }
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun cleanupProjectionResources() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            latestBitmap?.recycle()
        } catch (_: Exception) {
        }
        latestBitmap = null
    }

    private fun removePanelView() {
        try {
            toolbarWebView?.destroy()
        } catch (_: Exception) {
        }
        toolbarWebView = null

        try {
            googleWebView?.stopLoading()
            googleWebView?.destroy()
        } catch (_: Exception) {
        }
        googleWebView = null

        panelContainer?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        panelContainer = null
    }

    private fun removeBubbleView() {
        bubbleContainer?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        bubbleContainer = null
        bubbleParams = null
    }

    private fun removeCropOverlay() {
        cropOverlayContainer?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        cropOverlayContainer = null
    }

    override fun onDestroy() {
        removeCropOverlay()
        removePanelView()
        removeBubbleView()
        cleanupProjectionResources()
        try {
            textRecognizer.close()
        } catch (_: Exception) {
        }
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private inner class ToolbarBridge {
        @JavascriptInterface
        fun openCrop() {
            mainHandler.post { openCropOverlay() }
        }

        @JavascriptInterface
        fun scanGoogle() {
            mainHandler.post { triggerScanAndSearchGoogle() }
        }

        @JavascriptInterface
        fun goBack() {
            mainHandler.post {
                if (googleWebView?.canGoBack() == true) googleWebView?.goBack()
            }
        }

        @JavascriptInterface
        fun reloadPage() {
            mainHandler.post { googleWebView?.reload() }
        }

        @JavascriptInterface
        fun shrinkSize() {
            mainHandler.post { applySizePreset(sizePresetIndex - 1, updateWindow = true) }
        }

        @JavascriptInterface
        fun growSize() {
            mainHandler.post { applySizePreset(sizePresetIndex + 1, updateWindow = true) }
        }

        @JavascriptInterface
        fun openExternal() {
            mainHandler.post { openInExternalBrowser() }
        }

        @JavascriptInterface
        fun minimizeBubble() {
            mainHandler.post { minimizeToBubble() }
        }

        @JavascriptInterface
        fun revokeAll() {
            mainHandler.post { this@FloatingOverlayService.revokeAll() }
        }

        @JavascriptInterface
        fun changeOpacity(percent: Int) {
            mainHandler.post { setOverlayOpacity(percent, syncSlider = false) }
        }
    }

    private class CropBoxView(
        context: Context,
        initialRect: Rect,
        private val onRectChanged: (Rect) -> Unit
    ) : View(context) {
        private val boxRect = Rect(initialRect)
        private val borderPaint = Paint().apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 6f
            pathEffect = DashPathEffect(floatArrayOf(18f, 10f), 0f)
        }
        private val handlePaint = Paint().apply {
            color = Color.parseColor("#38BDF8")
            style = Paint.Style.FILL
        }
        private val handleInnerPaint = Paint().apply {
            color = Color.parseColor("#060A14")
            style = Paint.Style.FILL
        }
        private val dimPaint = Paint().apply {
            color = Color.parseColor("#66000000")
            style = Paint.Style.FILL
        }
        private val modeNone = 0
        private val modeMove = 1
        private val modeResize = 2
        private var mode = modeNone
        private var lastX = 0f
        private var lastY = 0f
        private val handleR = 38f

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawRect(0f, 0f, w, boxRect.top.toFloat(), dimPaint)
            canvas.drawRect(0f, boxRect.bottom.toFloat(), w, h, dimPaint)
            canvas.drawRect(0f, boxRect.top.toFloat(), boxRect.left.toFloat(), boxRect.bottom.toFloat(), dimPaint)
            canvas.drawRect(boxRect.right.toFloat(), boxRect.top.toFloat(), w, boxRect.bottom.toFloat(), dimPaint)
            canvas.drawRect(boxRect, borderPaint)
            canvas.drawCircle(boxRect.right.toFloat(), boxRect.bottom.toFloat(), handleR, handlePaint)
            canvas.drawCircle(boxRect.right.toFloat(), boxRect.bottom.toFloat(), handleR * 0.42f, handleInnerPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    val d = hypot((event.x - boxRect.right).toDouble(), (event.y - boxRect.bottom).toDouble())
                    mode = when {
                        d <= handleR * 2.0 -> modeResize
                        boxRect.contains(event.x.toInt(), event.y.toInt()) -> modeMove
                        else -> modeNone
                    }
                    return mode != modeNone
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.x - lastX).toInt()
                    val dy = (event.y - lastY).toInt()
                    lastX = event.x
                    lastY = event.y
                    when (mode) {
                        modeMove -> {
                            boxRect.offsetTo(
                                (boxRect.left + dx).coerceIn(0, (width - boxRect.width()).coerceAtLeast(0)),
                                (boxRect.top + dy).coerceIn(0, (height - boxRect.height()).coerceAtLeast(0))
                            )
                        }
                        modeResize -> {
                            boxRect.right = (boxRect.right + dx).coerceIn(boxRect.left + 120, width)
                            boxRect.bottom = (boxRect.bottom + dy).coerceIn(boxRect.top + 120, height)
                        }
                    }
                    onRectChanged(boxRect)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mode = modeNone
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
