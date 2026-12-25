package ru.derevnya.myschedule

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.lifecycle.lifecycleScope
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var credentialManager: CredentialManager
    private val appHost = "myschedule-j5.duckdns.org"
    private val appUrl = "https://myschedule-j5.duckdns.org:18445/"
    private var pendingHandoffTicket: String? = null
    private var pageReady = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        credentialManager = CredentialManager.create(this)
        pendingHandoffTicket = readHandoffTicket(intent)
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
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        return true
                    }
                    return true
                }
                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    pageReady = true
                    deliverPendingHandoff()
                }
            }
        }
        webView.addJavascriptInterface(NativeBridge(), "AndroidBridge")
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        setContentView(webView)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })
        if (savedInstanceState == null) webView.loadUrl(appUrl) else webView.restoreState(savedInstanceState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingHandoffTicket = readHandoffTicket(intent)
        deliverPendingHandoff()
    }

    private fun readHandoffTicket(source: Intent?): String? {
        val uri = source?.data ?: return null
        if (uri.scheme != "myschedule" || uri.host != "auth-callback") return null
        return uri.getQueryParameter("ticket")?.takeIf { it.isNotBlank() && it.length <= 256 }
    }

    private fun deliverPendingHandoff() {
        val ticket = pendingHandoffTicket ?: return
        if (!::webView.isInitialized || !pageReady) return
        pendingHandoffTicket = null
        webView.evaluateJavascript(
            "window.handleAppAuthTicket && window.handleAppAuthTicket(${JSONObject.quote(ticket)});",
            null
        )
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

        @JavascriptInterface
        fun openBrowserLogin() {
            runOnUiThread {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(appUrl + "?app_login=1")))
            }
        }

        @JavascriptInterface
        fun signIn(serverClientId: String) {
            runOnUiThread {
                lifecycleScope.launch {
                    try {
                        require(serverClientId.endsWith(".apps.googleusercontent.com")) {
                            "Некорректная конфигурация Google Sign-In."
                        }
                        val option = GetGoogleIdOption.Builder().setServerClientId(serverClientId)
                            .setFilterByAuthorizedAccounts(false).setAutoSelectEnabled(false).build()
                        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
                        val result = credentialManager.getCredential(this@MainActivity, request)
                        val credential = result.credential
                        if (credential !is CustomCredential || credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                            error("Google не вернул ID-токен.")
                        }
                        val googleCredential = GoogleIdTokenCredential.createFrom(credential.data)
                        val token = JSONObject.quote(googleCredential.idToken)
                        webView.evaluateJavascript(
                            "window.handleGoogleCredential && window.handleGoogleCredential({credential:$token});", null
                        )
                    } catch (e: Exception) {
                        val message = JSONObject.quote(e.message?.take(240) ?: "Не удалось выполнить вход через Google.")
                        webView.evaluateJavascript("window.nativeLoginError && window.nativeLoginError($message);", null)
                    }
                }
            }
        }
    }
}