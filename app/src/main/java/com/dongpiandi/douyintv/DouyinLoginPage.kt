package com.dongpiandi.douyintv

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.dongpiandi.douyintv.data.SessionStore
import com.dongpiandi.douyintv.network.DouyinApi

private const val DOUYIN_ORIGIN = "https://www.douyin.com"
internal const val DOUYIN_LOGIN_URL = "$DOUYIN_ORIGIN/user/self"

@SuppressLint("SetJavaScriptEnabled")
internal fun WebView.configureDouyinLogin(
    onLoadError: () -> Unit = {},
    onRenderProcessGone: (() -> Unit)? = null,
) {
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        userAgentString = DouyinApi.USER_AGENT
        useWideViewPort = true
        loadWithOverviewMode = true
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
    }
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
    if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
        listOf(DESKTOP_LOGIN_JS, LOGIN_MODAL_FIT_JS, AUTO_OPEN_LOGIN_JS).forEach {
            WebViewCompat.addDocumentStartJavaScript(this, it, setOf("https://*.douyin.com"))
        }
    }
    webViewClient = object : WebViewClient() {
        override fun onPageFinished(view: WebView, url: String) {
            if (view.isDouyinLoginPage()) {
                view.evaluateJavascript(AUTO_OPEN_LOGIN_JS, null)
                view.evaluateJavascript(LOGIN_MODAL_FIT_JS, null)
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val host = request.url.host.orEmpty().lowercase()
            return request.url.scheme != "https" ||
                !LOGIN_DOMAINS.any { host == it || host.endsWith(".$it") }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) onLoadError()
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (request.isForMainFrame) onLoadError()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            val handle = onRenderProcessGone ?: return false
            handle()
            return true
        }
    }
}

internal fun WebView.isDouyinLoginPage(): Boolean {
    val uri = url?.let(android.net.Uri::parse) ?: return false
    val host = uri.host.orEmpty()
    return uri.scheme == "https" && (host == "douyin.com" || host.endsWith(".douyin.com"))
}

internal fun SessionStore.saveDouyinWebSession(): Boolean {
    val manager = CookieManager.getInstance()
    val cookies = manager.getCookie(DOUYIN_ORIGIN) ?: return false
    if (!saveCookieHeader(cookies)) return false
    manager.flush()
    return true
}

internal fun SessionStore.clearDouyinLogin() {
    clear()
    val manager = CookieManager.getInstance()
    val expired = "Max-Age=0; Path=/; Secure"
    for (name in ACCOUNT_COOKIES) {
        manager.setCookie(DOUYIN_ORIGIN, "$name=; $expired")
        manager.setCookie(DOUYIN_ORIGIN, "$name=; $expired; Domain=douyin.com")
    }
    manager.flush()
}

private val LOGIN_DOMAINS = setOf("douyin.com", "iesdouyin.com", "snssdk.com", "bytedance.com")
private val ACCOUNT_COOKIES = listOf(
    "sessionid", "sessionid_ss", "sid_tt", "sid_guard", "sid_ucp_v1", "ssid_ucp_v1",
    "uid_tt", "uid_tt_ss", "passport_auth_status", "passport_auth_status_ss",
)
