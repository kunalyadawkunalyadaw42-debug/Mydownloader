package com.example.mydownloader

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.mydownloader.databinding.ActivityCookieLoginBinding

class CookieLoginActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_URL = "extra_login_url"
    }

    private lateinit var binding: ActivityCookieLoginBinding

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyThemeBeforeSetContent(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityCookieLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applySystemBars(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val initialUrl = normalizeUrl(intent.getStringExtra(EXTRA_URL) ?: "https://www.google.com")

        binding.toolbarCookieLogin.setNavigationOnClickListener {
            CookieManager.getInstance().flush()
            finish()
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(binding.webViewCookieLogin, true)

        binding.webViewCookieLogin.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = FormatUtils.MOBILE_USER_AGENT
        }

        binding.webViewCookieLogin.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    binding.progressCookieLogin.visibility = View.VISIBLE
                    binding.progressCookieLogin.progress = newProgress
                } else {
                    binding.progressCookieLogin.visibility = View.GONE
                }
            }
        }

        binding.webViewCookieLogin.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                cookieManager.flush()
                val current = url ?: initialUrl
                val cookies = cookieManager.getCookie(current)
                val count = if (cookies.isNullOrBlank()) 0 else cookies.split(";").size
                binding.tvCookieStatus.text = if (count > 0) {
                    "Captured $count session cookie(s) for ${android.net.Uri.parse(current).host}"
                } else {
                    "Sign in on the page above, then tap Capture & Done"
                }
            }
        }

        binding.btnCaptureCookies.setOnClickListener {
            cookieManager.flush()
            val currentUrl = binding.webViewCookieLogin.url ?: initialUrl
            val captured = cookieManager.getCookie(currentUrl)
            val msg = if (!captured.isNullOrBlank()) {
                "Session cookies saved for ${android.net.Uri.parse(currentUrl).host}"
            } else {
                "No cookies detected yet for this domain"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            finish()
        }

        binding.webViewCookieLogin.loadUrl(initialUrl)
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }
}
