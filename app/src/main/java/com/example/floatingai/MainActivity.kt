package com.example.floatingai

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            try {
                val intent = Intent(this, FloatingOverlayService::class.java).apply {
                    action = FloatingOverlayService.ACTION_START_WITH_PROJECTION
                    putExtra(FloatingOverlayService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(FloatingOverlayService.EXTRA_DATA_INTENT, result.data)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                updateWebStatus("Floating overlay & capture layar aktif.")
            } catch (e: Exception) {
                updateWebStatus("Gagal memulai service: ${e.message}")
            }
        } else {
            updateWebStatus("Izin tangkap layar dibatalkan.")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#060913"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            addJavascriptInterface(MainBridge(), "ScreenAiBridge")
        }
        setContentView(webView)
        renderSetupHtml()
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) {
            val permText = if (Settings.canDrawOverlays(this)) "AKTIF" else "BELUM AKTIF"
            val savedOpacity = getSharedPreferences("ai_prefs", MODE_PRIVATE).getInt("overlay_opacity", 92)
            runOnUiThread {
                webView.evaluateJavascript("setOverlayPermStatus('$permText'); syncOpacityUi($savedOpacity);", null)
            }
        }
    }

    private fun updateWebStatus(msg: String) {
        val safeMsg = msg.replace("'", "\\'").replace("\n", " ")
        runOnUiThread {
            webView.evaluateJavascript("setStatusText('$safeMsg');", null)
        }
    }

    private fun renderSetupHtml() {
        val permStatus = if (Settings.canDrawOverlays(this)) "AKTIF" else "BELUM AKTIF"
        val savedOpacity = getSharedPreferences("ai_prefs", MODE_PRIVATE).getInt("overlay_opacity", 92)

        val html = """
            <!DOCTYPE html>
            <html lang="id">
            <head>
            <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
            <style>
              * { box-sizing: border-box; font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif; -webkit-tap-highlight-color: transparent; }
              body {
                margin: 0; padding: clamp(14px, 4vw, 28px); min-height: 100vh;
                background: radial-gradient(circle at 85% 10%, rgba(56,189,248,0.18), transparent 45%),
                            radial-gradient(circle at 15% 90%, rgba(14,165,233,0.12), transparent 45%), #060913;
                color: #F8FAFC; display: flex; justify-content: center; align-items: flex-start;
              }
              .wrap { width: 100%; max-width: 520px; }
              .card {
                background: rgba(13, 19, 34, 0.92); border: 1px solid rgba(56, 189, 248, 0.22);
                border-radius: 20px; padding: clamp(16px, 4vw, 24px);
                box-shadow: 0 20px 50px rgba(0,0,0,0.55);
              }
              .head-row { display: flex; align-items: center; gap: 12px; margin-bottom: 12px; }
              .logo-box {
                width: 44px; height: 44px; border-radius: 14px;
                background: linear-gradient(135deg, rgba(2,132,199,0.28), rgba(56,189,248,0.12));
                border: 1px solid rgba(56,189,248,0.4);
                display: flex; align-items: center; justify-content: center; flex-shrink: 0;
              }
              .badge {
                display: inline-block; padding: 3px 9px; border-radius: 999px;
                background: rgba(56,189,248,0.14); color: #38BDF8; font-size: 10px; font-weight: 700;
                letter-spacing: 0.7px; margin-bottom: 3px;
              }
              h1 { margin: 0; font-size: clamp(18px, 4.8vw, 22px); font-weight: 700; letter-spacing: -0.2px; }
              p.sub { margin: 0 0 16px; font-size: 12.5px; color: #94A3B8; line-height: 1.5; }
              .box {
                background: rgba(6, 10, 20, 0.78); border: 1px solid rgba(148,163,184,0.14);
                border-radius: 14px; padding: 12px 14px; margin-bottom: 12px;
              }
              .row-between { display: flex; justify-content: space-between; align-items: center; font-size: 12px; }
              .pill-ok { color: #4ADE80; font-weight: 700; }
              .pill-no { color: #FBBF24; font-weight: 700; }
              input[type=range] {
                width: 100%; margin-top: 10px; accent-color: #38BDF8; cursor: pointer;
              }
              .btn {
                width: 100%; padding: 13px 16px; border: none; border-radius: 13px;
                font-size: 13.5px; font-weight: 700; cursor: pointer; margin-bottom: 10px;
                display: flex; align-items: center; justify-content: center; gap: 9px;
                transition: transform 0.1s ease;
              }
              .btn:active { transform: scale(0.985); }
              .btn-sec { background: rgba(30, 41, 59, 0.85); color: #F8FAFC; border: 1px solid rgba(148,163,184,0.22); }
              .btn-pri { background: linear-gradient(135deg, #0284C7, #38BDF8); color: #031019; }
              .btn-red { background: rgba(239, 68, 68, 0.14); color: #F87171; border: 1px solid rgba(248,113,113,0.35); margin-bottom: 0; }
              .status {
                margin-top: 14px; padding: 11px 13px; border-radius: 12px;
                background: rgba(6, 10, 20, 0.9); border: 1px solid rgba(56,189,248,0.15);
                color: #93C5FD; font-size: 12px; line-height: 1.45;
              }
            </style>
            </head>
            <body>
              <div class="wrap">
                <div class="card">
                  <div class="head-row">
                    <div class="logo-box">
                      <svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="#38BDF8" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round">
                        <path d="M3 7V5a2 2 0 0 1 2-2h2"/><path d="M17 3h2a2 2 0 0 1 2 2v2"/>
                        <path d="M21 17v2a2 2 0 0 1-2 2h-2"/><path d="M7 21H5a2 2 0 0 1-2-2v-2"/>
                        <circle cx="11" cy="11" r="4"/><path d="m16 16-2.2-2.2"/>
                      </svg>
                    </div>
                    <div>
                      <div class="badge">SCREENAI • RESPONSIVE SVG</div>
                      <h1>Floating Google Lens Search</h1>
                    </div>
                  </div>
                  <p class="sub">Pilih area teks di layar, pindai otomatis dengan OCR, dan buka hasil pencarian Google di jendela melayang yang bisa diatur transparansinya.</p>

                  <div class="box">
                    <div class="row-between">
                      <span>Izin Tampil di Atas Aplikasi</span>
                      <span id="permBadge" class="${if (permStatus == "AKTIF") "pill-ok" else "pill-no"}">$permStatus</span>
                    </div>
                  </div>

                  <div class="box">
                    <div class="row-between">
                      <span>Opacity Floating & Icon</span>
                      <span id="opLabel" style="color:#38BDF8;font-weight:700;">$savedOpacity%</span>
                    </div>
                    <input id="opRange" type="range" min="20" max="100" value="$savedOpacity" oninput="onOpacityChange(this.value)" />
                  </div>

                  <button class="btn btn-sec" onclick="ScreenAiBridge.openOverlayPermission()">
                    <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                      <rect x="3" y="3" width="18" height="18" rx="3"/><path d="M9 3v18"/><path d="M14 9l3 3-3 3"/>
                    </svg>
                    <span>1. Buka Izin Overlay</span>
                  </button>

                  <button class="btn btn-pri" onclick="ScreenAiBridge.launchOverlay()">
                    <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
                      <polygon points="5 3 19 12 5 21 5 3"/>
                    </svg>
                    <span>2. Aktifkan Floating Overlay</span>
                  </button>

                  <button class="btn btn-red" onclick="ScreenAiBridge.revokeAll()">
                    <svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                      <path d="M18.36 6.64a9 9 0 1 1-12.73 0"/><line x1="12" y1="2" x2="12" y2="12"/>
                    </svg>
                    <span>Revoke (Hentikan & Hapus Semua)</span>
                  </button>

                  <div id="statusBox" class="status">Status: Siap digunakan.</div>
                </div>
              </div>
              <script>
                function onOpacityChange(val) {
                  document.getElementById('opLabel').innerText = val + '%';
                  ScreenAiBridge.updateOpacity(parseInt(val, 10));
                }
                function syncOpacityUi(val) {
                  document.getElementById('opRange').value = val;
                  document.getElementById('opLabel').innerText = val + '%';
                }
                function setStatusText(txt) {
                  document.getElementById('statusBox').innerText = 'Status: ' + txt;
                }
                function setOverlayPermStatus(state) {
                  const el = document.getElementById('permBadge');
                  el.innerText = state;
                  el.className = state === 'AKTIF' ? 'pill-ok' : 'pill-no';
                }
              </script>
            </body>
            </html>
        """.trimIndent()

        webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    inner class MainBridge {
        @JavascriptInterface
        fun openOverlayPermission() {
            runOnUiThread {
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Gagal buka pengaturan: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun updateOpacity(percent: Int) {
            val clamped = percent.coerceIn(20, 100)
            getSharedPreferences("ai_prefs", MODE_PRIVATE)
                .edit()
                .putInt("overlay_opacity", clamped)
                .apply()
            runOnUiThread {
                try {
                    val intent = Intent(this@MainActivity, FloatingOverlayService::class.java).apply {
                        action = FloatingOverlayService.ACTION_SET_OPACITY
                        putExtra(FloatingOverlayService.EXTRA_OPACITY, clamped)
                    }
                    startService(intent)
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun launchOverlay() {
            runOnUiThread {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    updateWebStatus("Aktifkan dulu izin Tampil di atas aplikasi lain.")
                    openOverlayPermission()
                    return@runOnUiThread
                }
                try {
                    val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    projectionLauncher.launch(mpm.createScreenCaptureIntent())
                } catch (e: Exception) {
                    updateWebStatus("Gagal memulai screen capture: ${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun revokeAll() {
            runOnUiThread {
                try {
                    val intent = Intent(this@MainActivity, FloatingOverlayService::class.java).apply {
                        action = FloatingOverlayService.ACTION_REVOKE
                    }
                    startService(intent)
                    updateWebStatus("Semua overlay & sesi di-revoke.")
                } catch (e: Exception) {
                    updateWebStatus("Error revoke: ${e.message}")
                }
            }
        }
    }
}
