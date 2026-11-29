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
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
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
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.net.URLEncoder

class FloatingOverlayService : Service() {

    companion object {
        const val ACTION_START_WITH_PROJECTION = "com.example.floatingai.START_PROJECTION"
        const val ACTION_REVOKE = "com.example.floatingai.REVOKE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_DATA_INTENT = "extra_data_intent"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val textRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private var windowManager: WindowManager? = null
    private var panelContainer: LinearLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var googleWebView: WebView? = null
    private var infoBar: TextView? = null
    private var bubbleView: TextView? = null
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

    private var panelWidthPx = 660
    private var panelHeightPx = 540
    private var sizePresetIndex = 0 // 0 = Compact, 1 = Medium, 2 = Large

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            when (intent?.action) {
                ACTION_REVOKE -> {
                    revokeAll()
                    return START_NOT_STICKY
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
            infoBar?.text = "Error: ${e.message}"
        }
        return START_STICKY
    }

    private fun initScreenMetrics() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels.coerceAtLeast(480)
        screenHeight = metrics.heightPixels.coerceAtLeast(800)
        screenDensity = metrics.densityDpi.coerceAtLeast(160)

        val prefs = getSharedPreferences("ai_prefs", MODE_PRIVATE)
        val defL = (screenWidth * 0.08f).toInt()
        val defT = (screenHeight * 0.20f).toInt()
        val defR = (screenWidth * 0.92f).toInt()
        val defB = (screenHeight * 0.48f).toInt()

        selectedRect = Rect(
            prefs.getInt("crop_left", defL).coerceIn(0, screenWidth - 120),
            prefs.getInt("crop_top", defT).coerceIn(0, screenHeight - 120),
            prefs.getInt("crop_right", defR).coerceIn(120, screenWidth),
            prefs.getInt("crop_bottom", defB).coerceIn(120, screenHeight)
        )

        applySizePreset(sizePresetIndex, updateWindow = false)
    }

    private fun applySizePreset(index: Int, updateWindow: Boolean = true) {
        sizePresetIndex = ((index % 3) + 3) % 3
        when (sizePresetIndex) {
            0 -> {
                panelWidthPx = (screenWidth * 0.68f).toInt().coerceAtLeast(380)
                panelHeightPx = (screenHeight * 0.30f).toInt().coerceAtLeast(280)
            }
            1 -> {
                panelWidthPx = (screenWidth * 0.84f).toInt().coerceAtLeast(440)
                panelHeightPx = (screenHeight * 0.42f).toInt().coerceAtLeast(360)
            }
            else -> {
                panelWidthPx = (screenWidth * 0.94f).toInt().coerceAtLeast(480)
                panelHeightPx = (screenHeight * 0.56f).toInt().coerceAtLeast(450)
            }
        }

        if (updateWindow) {
            val p = panelParams
            val v = panelContainer
            if (p != null && v != null) {
                p.width = panelWidthPx
                p.height = panelHeightPx
                try {
                    windowManager?.updateViewLayout(v, p)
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
            .setContentTitle("ScreenAi Google Search Aktif")
            .setContentText("Ambil teks layar & cari ke Google")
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
            infoBar?.text = "Gagal setup capture: ${e.message}"
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun showPanel() {
        removeBubbleView()
        removeCropOverlay()

        if (panelContainer != null && panelParams != null) {
            panelParams?.width = panelWidthPx
            panelParams?.height = panelHeightPx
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
            x = 20
            y = 110
        }
        panelParams = params

        val dragBar = TextView(this).apply {
            text = "  ≡ Google Floating  •  Geser"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
            setBackgroundColor(Color.parseColor("#FF0F172A"))
            setPadding(12, 10, 8, 10)
        }

        val shrinkBtn = TextView(this).apply {
            text = "−"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 14f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#FF1E293B"))
            setPadding(22, 6, 22, 6)
            setOnClickListener { applySizePreset(sizePresetIndex - 1, updateWindow = true) }
        }

        val growBtn = TextView(this).apply {
            text = "+"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 14f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#FF1E293B"))
            setPadding(22, 6, 22, 6)
            setOnClickListener { applySizePreset(sizePresetIndex + 1, updateWindow = true) }
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#FF0F172A"))
            addView(dragBar, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(shrinkBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(growBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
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
                    params.x = initialX + (event.rawX - touchX).toInt()
                    params.y = initialY + (event.rawY - touchY).toInt()
                    try {
                        windowManager?.updateViewLayout(panelContainer, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                else -> false
            }
        }

        fun makeMiniBtn(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 10.5f
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(fgHex))
                setBackgroundColor(Color.parseColor(bgHex))
                setPadding(18, 10, 18, 10)
                setOnClickListener { onClick() }
            }
        }

        val actionScroll = HorizontalScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#FF111827"))
            isHorizontalScrollBarEnabled = false
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(6, 6, 6, 6)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(4, 0, 4, 0)
            }
            addView(makeMiniBtn("Atur Area", "#FF0284C7", "#FFFFFFFF") { openCropOverlay() }, lp)
            addView(makeMiniBtn("Scan & Cari Google", "#FF38BDF8", "#FF04101A") { triggerScanAndSearchGoogle() }, lp)
            addView(makeMiniBtn("← Back", "#FF1E293B", "#FFE2E8F0") {
                if (googleWebView?.canGoBack() == true) googleWebView?.goBack()
            }, lp)
            addView(makeMiniBtn("Reload", "#FF1E293B", "#FFE2E8F0") { googleWebView?.reload() }, lp)
            addView(makeMiniBtn("Browser", "#FF1E293B", "#FF38BDF8") { openInExternalBrowser() }, lp)
            addView(makeMiniBtn("Tutup ke Icon", "#FF334155", "#FFFFFFFF") { minimizeToBubble() }, lp)
            addView(makeMiniBtn("Revoke", "#FF7F1D1D", "#FFFECACA") { revokeAll() }, lp)
        }
        actionScroll.addView(actionRow)

        val status = TextView(this).apply {
            text = "Atur area teks/soal, lalu tekan Scan & Cari Google."
            setTextColor(Color.parseColor("#93C5FD"))
            textSize = 10f
            setBackgroundColor(Color.parseColor("#FF090D16"))
            setPadding(12, 6, 12, 6)
            maxLines = 2
        }
        infoBar = status

        val wv = WebView(this).apply {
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
        googleWebView = wv

        val resizeHandle = TextView(this).apply {
            text = "⤡ Tarik Ukuran"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 10f
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#FF0F172A"))
            setPadding(12, 6, 14, 6)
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
                        .coerceIn((screenWidth * 0.45f).toInt(), (screenWidth * 0.96f).toInt())
                    val newH = (startH + (event.rawY - resTouchY).toInt())
                        .coerceIn((screenHeight * 0.22f).toInt(), (screenHeight * 0.78f).toInt())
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

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FF0A101D"))
            addView(topBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(actionScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(wv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(resizeHandle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        try {
            windowManager?.addView(container, params)
            panelContainer = container
        } catch (e: Exception) {
            infoBar?.text = "Gagal tampilkan overlay: ${e.message}"
        }
    }

    private fun openInExternalBrowser() {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(lastSearchUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            infoBar?.text = "Gagal buka browser: ${e.message}"
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun minimizeToBubble() {
        removeCropOverlay()
        removePanelView()
        if (bubbleView != null) return

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 260
        }

        val bubble = TextView(this).apply {
            text = "G"
            setTextColor(Color.WHITE)
            textSize = 15f
            setBackgroundColor(Color.parseColor("#E60284C7"))
            setPadding(30, 22, 30, 22)
        }

        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        bubble.setOnTouchListener { _, event ->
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
                    if (kotlin.math.abs(dx) > 10 || kotlin.math.abs(dy) > 10) moved = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    try {
                        windowManager?.updateViewLayout(bubble, params)
                    } catch (_: Exception) {
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) showPanel()
                    true
                }
                else -> false
            }
        }

        try {
            windowManager?.addView(bubble, params)
            bubbleView = bubble
        } catch (_: Exception) {
        }
    }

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

        val saveBtn = Button(this).apply {
            text = "Simpan Area"
            setBackgroundColor(Color.parseColor("#FF0284C7"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                saveSelectedRect(draftRect)
                removeCropOverlay()
                panelContainer?.visibility = View.VISIBLE
                infoBar?.text = "Area tersimpan (${selectedRect.width()}x${selectedRect.height()}). Tekan Scan & Cari Google."
            }
        }

        val cancelBtn = Button(this).apply {
            text = "Batal"
            setBackgroundColor(Color.parseColor("#FF1E293B"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                removeCropOverlay()
                panelContainer?.visibility = View.VISIBLE
                infoBar?.text = "Pengaturan area dibatalkan."
            }
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#E6020617"))
            setPadding(24, 24, 24, 40)
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(10, 0, 10, 0)
            }
            addView(cancelBtn, lp)
            addView(saveBtn, lp)
        }

        val root = FrameLayout(this).apply {
            addView(cropView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        }

        try {
            windowManager?.addView(root, params)
            cropOverlayContainer = root
        } catch (e: Exception) {
            panelContainer?.visibility = View.VISIBLE
            infoBar?.text = "Gagal buka area crop: ${e.message}"
        }
    }

    private fun triggerScanAndSearchGoogle() {
        removeCropOverlay()
        val prevVis = panelContainer?.visibility ?: View.VISIBLE
        panelContainer?.visibility = View.INVISIBLE
        infoBar?.text = "Mengambil teks dari area pilihan..."

        mainHandler.postDelayed({
            try {
                val src = latestBitmap
                val cropped = if (src != null && !src.isRecycled) {
                    val safeL = selectedRect.left.coerceIn(0, src.width - 2)
                    val safeT = selectedRect.top.coerceIn(0, src.height - 2)
                    val safeW = selectedRect.width().coerceAtLeast(32).coerceAtMost(src.width - safeL)
                    val safeH = selectedRect.height().coerceAtLeast(32).coerceAtMost(src.height - safeT)
                    Bitmap.createBitmap(src, safeL, safeT, safeW, safeH)
                } else null

                panelContainer?.visibility = prevVis

                if (cropped == null) {
                    infoBar?.text = "Frame layar belum siap. Aktifkan ulang izin tangkap layar dari aplikasi utama."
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
                            infoBar?.text = "Tidak ada teks terbaca di area tersebut. Coba geser/perbesar kotak area."
                            return@addOnSuccessListener
                        }
                        val query = extracted.take(220)
                        val encoded = URLEncoder.encode(query, "UTF-8")
                        val searchUrl = "https://www.google.com/search?q=$encoded"
                        lastSearchUrl = searchUrl
                        infoBar?.text = "Cari: \"$query\""
                        googleWebView?.loadUrl(searchUrl)
                    }
                    .addOnFailureListener { err ->
                        cropped.recycle()
                        infoBar?.text = "Gagal baca teks (OCR): ${err.message}"
                    }
            } catch (e: Exception) {
                panelContainer?.visibility = prevVis
                infoBar?.text = "Error scan: ${e.message}"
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
        bubbleView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        bubbleView = null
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

    private inner class CropBoxView(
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
        private val dimPaint = Paint().apply {
            color = Color.parseColor("#66000000")
            style = Paint.Style.FILL
        }
        private enum class Mode { NONE, MOVE, RESIZE }
        private var mode = Mode.NONE
        private var lastX = 0f
        private var lastY = 0f
        private val handleR = 40f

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
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    val d = kotlin.math.hypot((event.x - boxRect.right).toDouble(), (event.y - boxRect.bottom).toDouble())
                    mode = when {
                        d <= handleR * 2.0 -> Mode.RESIZE
                        boxRect.contains(event.x.toInt(), event.y.toInt()) -> Mode.MOVE
                        else -> Mode.NONE
                    }
                    return mode != Mode.NONE
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.x - lastX).toInt()
                    val dy = (event.y - lastY).toInt()
                    lastX = event.x
                    lastY = event.y
                    when (mode) {
                        Mode.MOVE -> {
                            boxRect.offsetTo(
                                (boxRect.left + dx).coerceIn(0, (width - boxRect.width()).coerceAtLeast(0)),
                                (boxRect.top + dy).coerceIn(0, (height - boxRect.height()).coerceAtLeast(0))
                            )
                        }
                        Mode.RESIZE -> {
                            boxRect.right = (boxRect.right + dx).coerceIn(boxRect.left + 120, width)
                            boxRect.bottom = (boxRect.bottom + dy).coerceIn(boxRect.top + 120, height)
                        }
                        Mode.NONE -> Unit
                    }
                    onRectChanged(boxRect)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mode = Mode.NONE
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
