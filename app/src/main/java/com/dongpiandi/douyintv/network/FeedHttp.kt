package com.dongpiandi.douyintv.network

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response

internal data class FeedHttpResponse(val response: Response, val body: String, val bodyReadMs: Long)

internal class FeedRequestTimeoutException : Exception("列表请求超时，请稍后重试")

internal suspend fun Call.awaitFeedResponse(readBody: Boolean = true): FeedHttpResponse = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWith(Result.failure(e))
        }

        override fun onResponse(call: Call, response: Response) {
            val result = try {
                response.use {
                    if (!continuation.isActive) return
                    val started = System.nanoTime()
                    val body = if (readBody) response.body?.string().orEmpty() else ""
                    Result.success(FeedHttpResponse(response, body, (System.nanoTime() - started) / 1_000_000))
                }
            } catch (error: Exception) {
                Result.failure(error)
            }
            continuation.resumeWith(result)
        }
    })
}

internal class FeedHttpTiming : EventListener() {
    private var dnsStarted = 0L
    private var connectionStarted = 0L
    private var tlsStarted = 0L
    private var requestSent = 0L
    private var dnsNs = 0L
    private var connectNs = 0L
    private var tlsNs = 0L
    private var responseWaitNs = 0L
    private var connectionAttempts = 0

    override fun dnsStart(call: Call, domainName: String) {
        dnsStarted = System.nanoTime()
    }

    override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
        dnsNs += System.nanoTime() - dnsStarted
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connectionAttempts++
        connectionStarted = System.nanoTime()
    }

    override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
        connectNs += System.nanoTime() - connectionStarted
    }

    override fun connectFailed(
        call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException,
    ) {
        connectNs += System.nanoTime() - connectionStarted
    }

    override fun secureConnectStart(call: Call) {
        tlsStarted = System.nanoTime()
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        tlsNs += System.nanoTime() - tlsStarted
    }

    override fun requestHeadersEnd(call: Call, request: Request) {
        requestSent = System.nanoTime()
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        responseWaitNs += System.nanoTime() - requestSent
    }

    fun summary(): String =
        "connectAttempts=$connectionAttempts dnsMs=${dnsNs / 1_000_000} " +
            "connectMs=${connectNs / 1_000_000} tlsMs=${tlsNs / 1_000_000} " +
            "responseWaitMs=${responseWaitNs / 1_000_000}"
}
