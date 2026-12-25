package ru.derevnya.myschedule

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private val appHost = "myschedule-j5.duckdns.org"
    private val appUrl = "https://myschedule-j5.duckdns.org:18445/"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.rgb(9, 10, 13))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val uri = request.url
                    if (uri.scheme == "https" && uri.host == appHost && uri.port == 18445) return false
                    if (uri.scheme == "https" || uri.scheme == "http") {
                        startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri))
                        return true
                    }
                    return true
                }
            }
        }
        webView.addJavascriptInterface(NativeBridge(), "AndroidBridge")
        setContentView(webView)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })
        if (savedInstanceState == null) webView.loadUrl(appUrl) else webView.restoreState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    private inner class NativeBridge {
        @JavascriptInterface
        fun updateScheduleWidget(payload: String) {
            try {
                JSONObject(payload)
                getSharedPreferences("myschedule_widget", MODE_PRIVATE).edit().putString("snapshot", payload).apply()
                runOnUiThread { ScheduleWidgetProvider.refresh(this@MainActivity) }
            } catch (_: Exception) {
                // Widget update failures must not interrupt the main timetable.
            }
        }
    }
}
