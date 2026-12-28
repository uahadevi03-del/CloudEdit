package com.example.cloudplayx

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.example.cloudplayx.databinding.ActivityWebAuthBinding
import java.util.concurrent.atomic.AtomicBoolean

class WebAuthActivity : AppCompatActivity() {
    private lateinit var binding: ActivityWebAuthBinding
    private lateinit var authManager: AuthManager
    private val hasCompleted = AtomicBoolean(false)
    private val isVerifying = AtomicBoolean(false)

    companion object {
        private const val GOOGLE_CLIENT_ID = "YOUR_GOOGLE_CLIENT_ID"
        private const val GOOGLE_REDIRECT_URI = "com.example.cloudplayx://oauth2redirect"
        private const val TERABOX_URL = "https://www.terabox.com/main"
        private val TERABOX_DOMAINS = listOf("terabox.com", "1024tera.com", "teraboxapp.com", "terabox.app")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWebAuthBinding.inflate(layoutInflater)
        setContentView(binding.root)
        authManager = AuthManager(applicationContext)

        if (handleOAuthRedirect(intent)) return

        val provider = intent.getStringExtra("provider") ?: "terabox"
        when (provider) {
            "google_drive" -> startGoogleOAuth()
            "terabox" -> startTeraBoxWebLogin()
            else -> finish()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOAuthRedirect(intent)
    }

    private fun startGoogleOAuth() {
        val authUri = Uri.parse("https://accounts.google.com/o/oauth2/v2/auth")
            .buildUpon()
            .appendQueryParameter("client_id", GOOGLE_CLIENT_ID)
            .appendQueryParameter("redirect_uri", GOOGLE_REDIRECT_URI)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", "https://www.googleapis.com/auth/drive.file")
            .appendQueryParameter("access_type", "offline")
            .build()

        startActivity(Intent(Intent.ACTION_VIEW, authUri))
    }

    private fun handleOAuthRedirect(intent: Intent?): Boolean {
        val data = intent?.data ?: return false
        if (data.scheme != "com.example.cloudplayx" || data.host != "oauth2redirect") return false

        val code = data.getQueryParameter("code")
        val error = data.getQueryParameter("error")
        when {
            !code.isNullOrBlank() -> {
                authManager.saveToken(AuthManager.Provider.GOOGLE_DRIVE, code)
                Toast.makeText(this, getString(R.string.google_connected), Toast.LENGTH_SHORT).show()
            }
            !error.isNullOrBlank() -> {
                Toast.makeText(this, "Google sign-in failed: $error", Toast.LENGTH_SHORT).show()
            }
        }
        finish()
        return true
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun startTeraBoxWebLogin() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(binding.webView, true)

        binding.webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = TeraBoxApiClient.DESKTOP_USER_AGENT
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
        }

        binding.webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean = false

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (hasCompleted.get() || url.isNullOrBlank()) return
                val parsed = Uri.parse(url)
                val host = parsed.host.orEmpty()
                if (TERABOX_DOMAINS.none { host.contains(it, ignoreCase = true) }) return

                val cookies = cookieManager.getCookie("https://$host/main")
                    ?: cookieManager.getCookie(url)
                    ?: ""
                val ndusValue = cookies.split(";")
                    .map { it.trim() }
                    .firstOrNull { it.startsWith("ndus=") }
                    ?.substringAfter("ndus=")
                    .orEmpty()

                if (ndusValue.length < 10) return
                if (!isVerifying.compareAndSet(false, true)) return

                Thread {
                    try {
                        val client = TeraBoxApiClient(cookies, host)
                        if (client.verifySession()) {
                            if (hasCompleted.compareAndSet(false, true)) {
                                cookieManager.flush()
                                authManager.saveToken(AuthManager.Provider.TERA_BOX, cookies)
                                authManager.saveTeraBoxHost(client.getActiveHost())
                                CloudDocumentsProvider.notifyRootsChanged(this@WebAuthActivity)
                                runOnUiThread {
                                    Toast.makeText(
                                        this@WebAuthActivity,
                                        "TeraBox verified & mounted (${client.getActiveHost()})",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    finish()
                                }
                            }
                        }
                    } finally {
                        isVerifying.set(false)
                    }
                }.start()
            }
        }

        binding.webView.loadUrl(TERABOX_URL)
    }
}
