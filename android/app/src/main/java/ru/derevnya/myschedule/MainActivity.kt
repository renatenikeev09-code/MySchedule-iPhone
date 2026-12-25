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
    // The D-Link WAN interface captures public TCP/443. Use the confirmed UPnP mapping.
    private val appUrl = "https://myschedule-j5.duckdns.org:18445/"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        credentialManager = CredentialManager.create(this)

        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.rgb(7, 11, 14))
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

        if (savedInstanceState == null) webView.loadUrl(appUrl)
        else webView.restoreState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    private inner class NativeBridge {
        @JavascriptInterface
        fun signIn(serverClientId: String) {
            runOnUiThread {
                lifecycleScope.launch {
                    try {
                        require(serverClientId.endsWith(".apps.googleusercontent.com")) {
                            "Некорректная конфигурация Google Sign-In."
                        }
                        val option = GetGoogleIdOption.Builder()
                            .setServerClientId(serverClientId)
                            .setFilterByAuthorizedAccounts(false)
                            .setAutoSelectEnabled(false)
                            .build()
                        val request = GetCredentialRequest.Builder()
                            .addCredentialOption(option)
                            .build()
                        val result = credentialManager.getCredential(this@MainActivity, request)
                        val credential = result.credential
                        if (credential !is CustomCredential ||
                            credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                            error("Google не вернул ID-токен.")
                        }
                        val googleCredential = GoogleIdTokenCredential.createFrom(credential.data)
                        val token = JSONObject.quote(googleCredential.idToken)
                        webView.evaluateJavascript(
                            "window.handleGoogleCredential && window.handleGoogleCredential({credential:$token});",
                            null
                        )
                    } catch (e: Exception) {
                        val message = JSONObject.quote(
                            e.message?.take(240) ?: "Не удалось выполнить вход через Google."
                        )
                        webView.evaluateJavascript(
                            "window.nativeLoginError && window.nativeLoginError($message);",
                            null
                        )
                    }
                }
            }
        }
    }
}
