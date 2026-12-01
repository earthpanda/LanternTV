package com.dongpiandi.douyintv

import com.dongpiandi.douyintv.network.DouyinApi
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One playback's loopback-only bridge. URLs and account cookies never leave this process. */
internal class MediaProxy(private val upstream: String, private val source: Source, private val cookie: String?,
    private val validateUpstream: (HttpUrl) -> Boolean = ::safeUpstream) : Closeable {
    private val server = ServerSocket().apply { reuseAddress = false; bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 4) }
    private val token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
    private val workers = Executors.newFixedThreadPool(3)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    private class Route(val upstream: String) { @Volatile var resolved: HttpUrl? = null; val lock = Any() }
    private val routes = ConcurrentHashMap<String, Route>()
    private val routeIds = ConcurrentHashMap<String, String>()
    private val rootRoute = Route(upstream)
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    val url = "http://127.0.0.1:${server.localPort}/$token"
    @Volatile private var closed = false

    init {
        Thread({
            while (!closed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                if (closed) { socket.close(); break }
                sockets.add(socket)
                try { workers.execute { serve(socket) } } catch (_: java.util.concurrent.RejectedExecutionException) { sockets.remove(socket); socket.close() }
            }
        }, "media-proxy-accept").apply { isDaemon = true; start() }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            val input = socket.getInputStream().buffered()
            val output = socket.getOutputStream().buffered()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            val route = if (parts.size == 3 && parts[1] == "/$token") rootRoute
                else if (parts.size == 3 && parts[1].startsWith("/$token/")) routes[parts[1].substringAfterLast('/')]
                else null
            if (parts.size != 3 || parts[0] !in setOf("GET", "HEAD") || route == null) {
                writeError(output, 404); return
            }
            var total = requestLine.length
            var range: String? = null
            var ifRange: String? = null
            while (true) {
                val line = readLine(input) ?: return
                total += line.length
                if (total > 16_384) { writeError(output, 431); return }
                if (line.isEmpty()) break
                val index = line.indexOf(':')
                if (index <= 0) { writeError(output, 400); return }
                val name = line.substring(0, index).trim().lowercase()
                val value = line.substring(index + 1).trim()
                if (name == "range") range = value
                if (name == "if-range") ifRange = value
            }
            if (range != null && !range.matches(Regex("bytes=\\d*-\\d*"))) { writeError(output, 416); return }
            val response = fetch(route, parts[0], range, ifRange)
            response.use {
                val status = it.code
                if (status !in setOf(200, 206, 416)) { writeError(output, 502); return }
                val isManifest = it.request.url.encodedPath.endsWith(".m3u8", ignoreCase = true) ||
                    it.header("Content-Type").orEmpty().let { type -> type.contains("mpegurl", ignoreCase = true) }
                if (isManifest && status == 200 && parts[0] == "GET") {
                    val body = it.body ?: throw IOException("empty playlist")
                    val text = body.byteStream().use { stream ->
                        val bytes = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            if (bytes.size() + count > 2 * 1024 * 1024) throw IOException("playlist too large")
                            bytes.write(buffer, 0, count)
                        }
                        bytes.toString("UTF-8")
                    }
                    val rewritten = rewritePlaylist(text, it.request.url).toByteArray(Charsets.UTF_8)
                    output.write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${rewritten.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    output.write(rewritten); output.flush(); return
                }
                val reason = when (status) { 200 -> "OK"; 206 -> "Partial Content"; else -> "Range Not Satisfiable" }
                output.write("HTTP/1.1 $status $reason\r\nConnection: close\r\n".toByteArray(Charsets.US_ASCII))
                for (header in listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "ETag", "Last-Modified")) {
                    it.header(header)?.takeIf { value -> value.none { ch -> ch == '\r' || ch == '\n' } }?.let { value ->
                        output.write("$header: $value\r\n".toByteArray(Charsets.US_ASCII))
                    }
                }
                output.write("\r\n".toByteArray(Charsets.US_ASCII))
                if (parts[0] == "GET") it.body?.byteStream()?.copyTo(output, 32 * 1024)
                output.flush()
            }
        } catch (_: IOException) {
            // The player may close a connection during seek or shutdown.
        } finally { sockets.remove(socket); try { socket.close() } catch (_: IOException) {} }
    }

    private fun fetch(route: Route, method: String, range: String?, ifRange: String?): okhttp3.Response = synchronized(route.lock) {
        var current = route.resolved ?: route.upstream.toHttpUrlOrNull() ?: throw IOException("invalid URL")
        for (step in 0..5) {
            if (!validateUpstream(current)) throw IOException("invalid upstream")
            val builder = Request.Builder().url(current).header("User-Agent", DouyinApi.USER_AGENT)
                .header("Referer", "https://www.douyin.com/")
                .header("Accept-Encoding", "identity")
            if (method == "HEAD") builder.head()
            range?.let { builder.header("Range", it) }
            ifRange?.let { builder.header("If-Range", it) }
            if (!cookie.isNullOrBlank() && source == Source.DOUYIN && trustedDouyinHost(current.host)) builder.header("Cookie", cookie)
            val call = client.newCall(builder.build()); calls.add(call)
            val response = try { call.execute() } finally { calls.remove(call) }
            if (response.code !in setOf(301, 302, 303, 307, 308)) {
                if (response.isSuccessful) route.resolved = current
                return@synchronized response
            }
            val next = response.header("Location")?.let(current::resolve)
            response.close()
            current = next ?: throw IOException("invalid redirect")
        }
        throw IOException("too many redirects")
    }

    private fun rewritePlaylist(content: String, base: HttpUrl): String {
        if (!content.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("#EXTM3U")) throw IOException("invalid playlist")
        fun local(raw: String): String {
            val remote = base.resolve(raw) ?: throw IOException("invalid playlist URL")
            if (!validateUpstream(remote)) throw IOException("invalid playlist URL")
            val key = remote.toString()
            val routeId = routeIds[key] ?: synchronized(routeIds) {
                routeIds[key] ?: run {
                    if (routes.size >= 10_000) throw IOException("playlist too large")
                    val id = UUID.randomUUID().toString().replace("-", "")
                    routes[id] = Route(key); routeIds[key] = id; id
                }
            }
            return "$url/$routeId"
        }
        val uriAttribute = Regex("URI=\"([^\"]+)\"")
        return content.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> uriAttribute.replace(line) { match -> "URI=\"${local(match.groupValues[1])}\"" }
                else -> local(trimmed)
            }
        }
    }

    override fun close() {
        closed = true
        try { server.close() } catch (_: IOException) {}
        calls.forEach { it.cancel() }
        sockets.forEach { try { it.close() } catch (_: IOException) {} }
        workers.shutdownNow()
    }

    private fun readLine(input: java.io.InputStream): String? {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() <= 8192) {
            val b = input.read()
            if (b < 0) return null
            if (b == 10) return bytes.toString("US-ASCII").trimEnd('\r')
            bytes.write(b)
        }
        throw IOException("header too large")
    }
    private fun writeError(output: java.io.OutputStream, status: Int) {
        output.write("HTTP/1.1 $status Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)); output.flush()
    }
}

internal fun trustedDouyinHost(host: String): Boolean = host == "douyin.com" || host.endsWith(".douyin.com") || host == "iesdouyin.com" || host.endsWith(".iesdouyin.com")
private fun safeUpstream(url: HttpUrl): Boolean = url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
    url.host != "localhost" && !url.host.endsWith(".localhost") && !url.host.contains(':') && !url.host.matches(Regex("[0-9.]+"))
