package com.dongpiandi.douyintv

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.core.view.isVisible
import com.dongpiandi.douyintv.data.SessionStore
import com.dongpiandi.douyintv.databinding.ViewAccountLoginBinding
import org.json.JSONObject

internal class AccountLoginPanel(
    private val binding: ViewAccountLoginBinding,
    private val sessionStore: SessionStore,
    private val onSignedIn: () -> Unit,
    private val onActionHidden: () -> Unit,
) {
    private var webView: WebView? = null
    private var loadDeadline = 0L
    private var refreshAt = 0L
    private val hasQr get() = refreshAt != 0L
    private var scanned = false
    private var showingVerification = false
    private var active = false
    private val poll = Runnable { pollLogin() }

    fun resume() {
        if (active) return
        active = true
        val page = webView
        if (page == null && !hasQr) {
            start()
        } else {
            page?.onResume()
            pollLogin()
        }
    }

    fun pause() {
        active = false
        binding.root.removeCallbacks(poll)
        webView?.onPause()
    }

    private fun start() {
        if (webView != null) return
        clearStatusAction()
        binding.loginStatus.setText(R.string.account_login_loading)
        binding.loginProgress.isVisible = true
        loadDeadline = SystemClock.elapsedRealtime() + LOAD_TIMEOUT_MS
        val page = WebView(binding.root.context)
        webView = page
        page.configureDouyinLogin(
            onLoadError = { if (page === webView && !hasQr) showRetry() },
            onRenderProcessGone = {
                if (page === webView) {
                    releaseWebView()
                    if (!hasQr) showRetry() else schedulePoll()
                }
            },
        )
        binding.loginWebHost.addView(page, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        page.loadUrl(DOUYIN_LOGIN_URL)
        schedulePoll()
    }

    fun stop() {
        binding.root.removeCallbacks(poll)
        releaseWebView()
        refreshAt = 0L
        scanned = false
        showingVerification = false
        binding.loginContent.isVisible = true
        binding.loginWebHost.alpha = 0f
        binding.loginWebHost.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        binding.loginWebHost.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        binding.loginQr.isVisible = false
        binding.loginQr.setImageDrawable(null)
        clearStatusAction()
    }

    private fun releaseWebView() {
        val page = webView ?: return
        webView = null
        binding.loginWebHost.removeView(page)
        page.destroy()
    }

    private fun pollLogin() {
        if (!active) return
        if (sessionStore.saveDouyinWebSession()) {
            pause()
            stop()
            onSignedIn()
            return
        }
        val page = webView
        if (page == null || !page.isDouyinLoginPage() || showingVerification) {
            updateLoadingStatus()
            if (webView != null || hasQr) schedulePoll()
            return
        }
        page.evaluateJavascript("($READ_LOGIN_QR_JS)($hasQr)") { result ->
            if (!active || page !== webView) return@evaluateJavascript
            val status = runCatching { JSONObject(result.orEmpty()) }.getOrNull()
            when (status?.optString("state")) {
                "ready" -> {
                    if (!hasQr) showQr(status.optString("image"))
                    updateLoadingStatus()
                }
                "scanned" -> {
                    scanned = true
                    binding.loginStatus.setText(R.string.account_login_scanned)
                }
                "expired" -> updateLoadingStatus(expired = true)
                "verify" -> showStatusAction(R.string.account_login_verify, ::showVerification)
                else -> updateLoadingStatus()
            }
            if (page === webView) schedulePoll()
        }
    }

    private fun showQr(image: String) {
        val bitmap = runCatching {
            val data = Base64.decode(image.substringAfter(',', ""), Base64.DEFAULT)
            BitmapFactory.decodeByteArray(data, 0, data.size)
        }.getOrNull() ?: return
        refreshAt = SystemClock.elapsedRealtime() + REFRESH_INTERVAL_MS
        binding.loginQr.setImageBitmap(bitmap)
        binding.loginQr.isVisible = true
        binding.loginProgress.isVisible = false
        clearStatusAction()
    }

    private fun updateLoadingStatus(expired: Boolean = false) {
        if (showingVerification) return
        val now = SystemClock.elapsedRealtime()
        if (!hasQr) {
            if (now >= loadDeadline) showRetry()
            return
        }
        val remaining = refreshAt - now
        if (remaining <= 0 && (!scanned || expired || now >= refreshAt + SCAN_GRACE_MS)) {
            reload()
        } else if (!scanned) {
            binding.loginStatus.text = binding.root.context.getString(
                R.string.account_login_refresh_countdown,
                (remaining + 999) / 1000,
            )
        }
    }

    private fun schedulePoll() {
        binding.root.removeCallbacks(poll)
        if (active) binding.root.postDelayed(poll, POLL_INTERVAL_MS)
    }

    private fun reload() {
        stop()
        start()
    }

    private fun showRetry() {
        stop()
        binding.loginProgress.isVisible = false
        showStatusAction(R.string.account_login_retry, ::start)
    }

    private fun showVerification() {
        val page = webView ?: return
        showingVerification = true
        binding.loginContent.isVisible = false
        binding.loginWebHost.alpha = 1f
        binding.loginWebHost.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        binding.loginWebHost.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        page.requestFocus()
    }

    private fun clearStatusAction() {
        if (binding.loginStatus.hasFocus()) onActionHidden()
        binding.loginStatus.setOnClickListener(null)
        binding.loginStatus.isClickable = false
        binding.loginStatus.isFocusable = false
    }

    private fun showStatusAction(message: Int, action: () -> Unit) {
        binding.loginStatus.setText(message)
        binding.loginStatus.isFocusable = true
        binding.loginStatus.setOnClickListener { action() }
    }

    private companion object {
        const val POLL_INTERVAL_MS = 700L
        const val LOAD_TIMEOUT_MS = 25_000L
        const val REFRESH_INTERVAL_MS = 60_000L
        const val SCAN_GRACE_MS = 90_000L
    }
}
