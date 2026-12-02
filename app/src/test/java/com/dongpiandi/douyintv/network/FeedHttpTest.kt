package com.dongpiandi.douyintv.network

import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedHttpTest {
    @Test
    fun cancellingDuringTheResponseBodyClosesTheHttpCall() = runBlocking {
        val readingBody = CompletableDeferred<Unit>()
        val client = OkHttpClient.Builder()
            .readTimeout(15, TimeUnit.SECONDS)
            .eventListener(object : EventListener() {
                override fun responseBodyStart(call: Call) {
                    readingBody.complete(Unit)
                }
            })
            .build()
        try {
            ServerSocket(0).use { server ->
                server.soTimeout = 5_000
                val peer = async(Dispatchers.IO) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream().bufferedReader()
                        while (input.readLine()?.isNotEmpty() == true) {
                            // Consume the request headers.
                        }
                        val output = socket.getOutputStream()
                        output.write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\na".toByteArray())
                        output.flush()
                        input.read()
                    }
                }
                val call = client.newCall(Request.Builder().url("http://127.0.0.1:${server.localPort}/").build())
                val result = async { call.awaitFeedResponse() }
                withTimeout(5_000) { readingBody.await() }
                result.cancelAndJoin()
                assertTrue(call.isCanceled())
                assertEquals(-1, peer.await())
            }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
