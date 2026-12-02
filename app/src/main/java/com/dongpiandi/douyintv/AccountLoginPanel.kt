package com.dongpiandi.douyintv

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import android.view.inputmethod.EditorInfo
import androidx.core.view.isVisible
import com.dongpiandi.douyintv.databinding.ViewAccountLoginBinding
import com.dongpiandi.douyintv.network.DouyinQrLogin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class AccountLoginPanel(
    private val binding: ViewAccountLoginBinding,
    private val scope: CoroutineScope,
    private val qrLogin: DouyinQrLogin,
    private val onSignedIn: () -> Unit,
    private val onActionHidden: () -> Unit,
) {
    private var active = false
    private var job: Job? = null
    private var attempt: DouyinQrLogin.Attempt? = null
    private var code: DouyinQrLogin.Code? = null
    private var refreshAt = 0L
    private var confirmationDeadline = 0L
    private var retryRequired = false
    private var nextPollAt = 0L
    private var smsPending = false
    private var smsJob: Job? = null
    private var resendAt = 0L

    init {
        binding.loginSmsSend.setOnClickListener { requestSms() }
        binding.loginSmsSubmit.setOnClickListener { verifySms() }
        binding.loginSmsCancel.setOnClickListener {
            if (binding.loginSmsPanel.hasFocus()) onActionHidden()
            clearCode()
        }
        binding.loginSmsCode.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) return@setOnEditorActionListener false
            verifySms()
            true
        }
    }

    fun resume() {
        active = true
        if (job?.isActive == true || retryRequired) return
        job = scope.launch {
            try {
                runLogin()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                showRetry()
            }
        }
    }

    fun pause() {
        active = false
        job?.cancel()
        job = null
        smsJob?.cancel()
        smsJob = null
    }

    fun stop() {
        pause()
        retryRequired = false
        clearCode()
    }

    private suspend fun runLogin() = coroutineScope {
        var poll: Deferred<DouyinQrLogin.Poll?>? = null
        while (active) {
            val completedPoll = poll?.takeIf { it.isCompleted }
            if (completedPoll != null) {
                poll = null
                nextPollAt = SystemClock.elapsedRealtime() + POLL_INTERVAL_MS
                val result = completedPoll.await()
                when (result?.status) {
                    DouyinQrLogin.Status.SignedIn -> {
                        active = false
                        clearCode()
                        onSignedIn()
                        return@coroutineScope
                    }
                    DouyinQrLogin.Status.Scanned -> {
                        if (confirmationDeadline == 0L) confirmationDeadline = refreshAt + CONFIRMATION_GRACE_MS
                        binding.loginStatus.setText(R.string.account_login_scanned)
                    }
                    DouyinQrLogin.Status.Expired -> {
                        confirmationDeadline = 0L
                        nextPollAt = Long.MAX_VALUE
                    }
                    DouyinQrLogin.Status.Limited, null -> nextPollAt += POLL_INTERVAL_MS
                    DouyinQrLogin.Status.Blocked -> nextPollAt = Long.MAX_VALUE
                    DouyinQrLogin.Status.Verification -> {
                        if (confirmationDeadline == 0L) {
                            confirmationDeadline = SystemClock.elapsedRealtime() + CONFIRMATION_GRACE_MS
                        }
                        if (result.needsSms) showSms()
                        else binding.loginStatus.setText(R.string.account_login_phone_verification)
                    }
                    DouyinQrLogin.Status.Waiting -> Unit
                }
            }

            val now = SystemClock.elapsedRealtime()
            if (code == null || (!smsPending && now >= maxOf(refreshAt, confirmationDeadline))) {
                poll?.cancel()
                poll = null
                clearCode()
                binding.loginStatus.setText(R.string.account_login_loading)
                binding.loginProgress.isVisible = true
                val request = qrLogin.attempt()
                val issued = request.create()
                val bytes = Base64.decode(issued.image.substringAfter(',', issued.image), Base64.DEFAULT)
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: error("二维码图片无效")
                attempt = request
                code = issued
                val issuedAt = SystemClock.elapsedRealtime()
                refreshAt = issuedAt + minOf(issued.seconds * 1000, REFRESH_INTERVAL_MS)
                nextPollAt = issuedAt + POLL_INTERVAL_MS
                binding.loginQr.setImageBitmap(bitmap)
                binding.loginQr.isVisible = true
                binding.loginProgress.isVisible = false
            }

            if (confirmationDeadline == 0L) {
                val seconds = ((refreshAt - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0)
                binding.loginStatus.text = binding.root.context.getString(R.string.account_login_refresh_countdown, seconds)
            }
            if (smsPending) {
                updateSmsButtons()
            } else if (poll == null && SystemClock.elapsedRealtime() >= nextPollAt) {
                val currentAttempt = checkNotNull(attempt)
                val currentCode = checkNotNull(code)
                poll = async {
                    try {
                        currentAttempt.poll(currentCode)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            delay(250)
        }
    }

    private fun clearCode() {
        hideSms()
        code = null
        attempt = null
        refreshAt = 0L
        confirmationDeadline = 0L
        binding.loginQr.setImageDrawable(null)
        binding.loginQr.isVisible = false
        if (binding.loginStatus.hasFocus()) onActionHidden()
        binding.loginStatus.setOnClickListener(null)
        binding.loginStatus.isClickable = false
        binding.loginStatus.isFocusable = false
    }

    private fun showRetry() {
        retryRequired = true
        binding.loginProgress.isVisible = false
        binding.loginStatus.setText(R.string.account_login_retry)
        binding.loginStatus.isFocusable = true
        binding.loginStatus.setOnClickListener {
            retryRequired = false
            resume()
        }
    }

    private fun showSms() {
        smsPending = true
        binding.loginQrPanel.isVisible = false
        binding.loginSmsPanel.isVisible = true
        binding.loginSmsStatus.setText(R.string.account_login_sms_title)
        updateSmsButtons()
        binding.loginSmsSend.requestFocus()
    }

    private fun hideSms() {
        if (!smsPending) return
        smsPending = false
        smsJob?.cancel()
        smsJob = null
        resendAt = 0L
        binding.loginSmsCode.text.clear()
        binding.loginSmsPanel.isVisible = false
        binding.loginQrPanel.isVisible = true
    }

    private fun requestSms() {
        if (SystemClock.elapsedRealtime() < resendAt) return
        runSms(R.string.account_login_sms_sending, R.string.account_login_sms_send_failed) { request ->
            resendAt = SystemClock.elapsedRealtime() + REFRESH_INTERVAL_MS
            request.sendSmsCode()
            binding.loginSmsStatus.setText(R.string.account_login_sms_sent)
            binding.loginSmsCode.requestFocus()
        }
    }

    private fun verifySms() {
        if (!smsPending || smsJob?.isActive == true) return
        val value = binding.loginSmsCode.text.toString()
        if (value.length !in 4..8 || value.any { it !in '0'..'9' }) {
            binding.loginSmsStatus.setText(R.string.account_login_sms_enter_code)
            binding.loginSmsCode.requestFocus()
            return
        }
        binding.loginSmsCode.text.clear()
        runSms(R.string.account_login_sms_verifying, R.string.account_login_sms_verify_failed) { request ->
            request.verifySmsCode(value)
            smsJob = null
            hideSms()
            val now = SystemClock.elapsedRealtime()
            confirmationDeadline = now + CONFIRMATION_GRACE_MS
            nextPollAt = now
            binding.loginStatus.setText(R.string.account_login_scanned)
            onActionHidden()
        }
    }

    private fun runSms(
        progress: Int,
        failure: Int,
        action: suspend (DouyinQrLogin.Attempt) -> Unit,
    ) {
        val request = attempt ?: return
        if (!active || !smsPending || smsJob?.isActive == true) return
        binding.loginSmsStatus.setText(progress)
        smsJob = scope.launch {
            try {
                action(request)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                binding.loginSmsStatus.setText(failure)
            }
        }
        updateSmsButtons()
    }

    private fun updateSmsButtons() {
        val busy = smsJob?.isActive == true
        val seconds = ((resendAt - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0)
        binding.loginSmsSend.isEnabled = !busy && seconds == 0L
        binding.loginSmsSubmit.isEnabled = !busy
        binding.loginSmsSend.text = if (seconds == 0L) binding.root.context.getString(R.string.account_login_sms_send)
        else binding.root.context.getString(R.string.account_login_sms_retry_in, seconds)
    }

    private companion object {
        const val POLL_INTERVAL_MS = 3_000L
        const val REFRESH_INTERVAL_MS = 60_000L
        const val CONFIRMATION_GRACE_MS = 90_000L
    }
}
