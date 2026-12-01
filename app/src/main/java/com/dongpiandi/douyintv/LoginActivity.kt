package com.dongpiandi.douyintv

import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.dongpiandi.douyintv.databinding.ActivityLoginBinding
import com.dongpiandi.douyintv.network.DouyinApi

class LoginActivity : DesignPointsActivity() {
    private lateinit var binding: ActivityLoginBinding
    private val handler = Handler(Looper.getMainLooper())
    private val poll = object : Runnable {
        override fun run() {
            val session = (application as DouyinTvApplication).container.sessionStore
            val cookie = CookieManager.getInstance().getCookie("https://www.douyin.com")
            if (!cookie.isNullOrBlank() && session.hasSessionCookie(cookie) && session.saveCookieHeader(cookie)) {
                CookieManager.getInstance().flush(); finish(); return
            }
            handler.postDelayed(this, 700)
        }
    }
    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLoginBinding.inflate(layoutInflater); setContentView(binding.root)
        binding.webview.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true; userAgentString = DouyinApi.USER_AGENT
            useWideViewPort = true; loadWithOverviewMode = true; mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(binding.webview, true)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            listOf(DESKTOP_LOGIN_JS, LOGIN_MODAL_FIT_JS, AUTO_OPEN_LOGIN_JS).forEach {
                WebViewCompat.addDocumentStartJavaScript(binding.webview, it, setOf("https://*.douyin.com"))
            }
        }
        binding.webview.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) { view.evaluateJavascript(AUTO_OPEN_LOGIN_JS, null); view.evaluateJavascript(LOGIN_MODAL_FIT_JS, null) }
            override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                val uri = request.url; val host = uri.host?.lowercase().orEmpty()
                return uri.scheme != "https" || !(host == "douyin.com" || host.endsWith(".douyin.com") || host.endsWith(".iesdouyin.com") || host.endsWith(".snssdk.com") || host.endsWith(".bytedance.com"))
            }
        }
        binding.webview.loadUrl("https://www.douyin.com/user/self")
        handler.post(poll)
    }
    override fun onDestroy() { handler.removeCallbacks(poll); binding.webview.stopLoading(); binding.webview.destroy(); super.onDestroy() }
}
