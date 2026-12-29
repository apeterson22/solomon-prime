package com.solomonprime.edge.s6

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Full-screen @tactical_cyan_hud Web Kiosk activity for ASUS ZenFone 5Z (IPS LCD)
 * and Samsung Galaxy S6 (with subtle periodic OLED burn-in pixel shift).
 * Loads strictly the parameterized hud_url from local enrollment.json.
 */
class HudKioskActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var statusBanner: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var shiftStep = 0

    private val pixelShiftTask = object : Runnable {
        override fun run() {
            val offsets = arrayOf(Pair(0f, 0f), Pair(2f, 0f), Pair(2f, 2f), Pair(0f, 2f), Pair(-2f, 0f))
            val (dx, dy) = offsets[shiftStep % offsets.size]
            webView.translationX = dx
            webView.translationY = dy
            shiftStep++
            handler.postDelayed(this, 60_000L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val cfg = EdgeEnrollmentConfig.load(this)
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#060B12"))
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#060B12"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = object : WebViewClient() {
                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?,
                ) {
                    if (request?.isForMainFrame == true) {
                        statusBanner.visibility = View.VISIBLE
                        statusBanner.text = "HUD LINK UNREACHABLE — CHECK WIFI OR USB TUNNEL"
                    }
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: SslError?,
                ) {
                    // Fail closed on untrusted certificates; always cancel the SSL error handler.
                    handler?.cancel()
                    statusBanner.visibility = View.VISIBLE
                    statusBanner.text = "TLS CERT NOT TRUSTED — INSTALL LOCAL CA IN ANDROID CREDENTIALS"
                }
            }
        }

        statusBanner = TextView(this).apply {
            setBackgroundColor(Color.parseColor("#CC0D1924"))
            setTextColor(Color.parseColor("#FFB020"))
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setPadding(24, 16, 24, 16)
            visibility = View.GONE
        }

        val exitBg = GradientDrawable().apply {
            setColor(Color.parseColor("#CC0D1924"))
            setStroke(2, Color.parseColor("#00E5FF"))
            cornerRadius = 24f
        }
        val exitBtn = Button(this).apply {
            text = "EXIT HUD"
            textSize = 11f
            typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            setTextColor(Color.parseColor("#00E5FF"))
            background = exitBg
            setPadding(28, 8, 28, 8)
            setOnClickListener { finish() }
        }
        val exitParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END,
        ).apply {
            topMargin = 36
            rightMargin = 24
        }

        root.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        root.addView(
            statusBanner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )
        root.addView(exitBtn, exitParams)
        setContentView(root)

        val targetUrl = cfg.hudUrl
        val allowLoopback = EdgeTlsTransport.isLoopbackUrl(targetUrl)
        if (targetUrl.isBlank()) {
            showInlineStatus("NO HUD URL CONFIGURED", "Set hud_url in local enrollment.json to enable Tactical Web HUD Kiosk.")
        } else if (!targetUrl.startsWith("https://") && !allowLoopback) {
            showInlineStatus("CLEARTEXT BLOCKED", "Remote hud_url must use https:// (cleartext permitted on loopback only).")
        } else {
            webView.loadUrl(targetUrl)
        }
        handler.postDelayed(pixelShiftTask, 60_000L)
    }

    private fun showInlineStatus(title: String, detail: String) {
        val html = """
            <html><body style="background:#060B12;color:#E6F1FF;font-family:monospace;padding:36px;">
            <h2 style="color:#00E5FF;letter-spacing:2px;">SOLOMONPRIME // TACTICAL HUD</h2>
            <p style="color:#FFB020;font-weight:bold;">$title</p>
            <p style="color:#5B738C;">$detail</p>
            </body></html>
        """.trimIndent()
        webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    override fun onDestroy() {
        handler.removeCallbacks(pixelShiftTask)
        webView.destroy()
        super.onDestroy()
    }
}
