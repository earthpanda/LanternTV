package com.dongpiandi.douyintv.network

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Extract only the requested room's stream from the page's structured hydration data. */
internal fun livePageStream(html: String, roomId: String): String? {
    if (roomId.isBlank() || !roomId.all(Char::isDigit)) return null
    // A page can contain a single hundreds-of-kilobytes JS string. A nested
    // regex hits Android's matching limit, so scan the quoted chunks linearly.
    val marker = "self.__pace_f.push([1,\""
    var next = 0
    while (true) {
        val start = html.indexOf(marker, next)
        if (start < 0) break
        val quoteStart = start + marker.length - 1
        var end = quoteStart + 1
        while (end < html.length) {
            when (html[end]) {
                '\\' -> end += 2
                '"' -> break
                else -> end++
            }
        }
        if (end >= html.length) break
        next = end + 1
        val literal = html.substring(quoteStart, end + 1)
        if (!literal.contains(roomId)) continue
        val chunk = runCatching { JSONTokener(literal).nextValue() as? String }.getOrNull() ?: continue
        if (!chunk.contains(roomId)) continue
        for (line in chunk.lineSequence()) {
            val payload = line.substringAfter(':', "")
            if (payload.isEmpty() || !payload.contains(roomId)) continue
            val node = runCatching { JSONTokener(payload).nextValue() }.getOrNull() ?: continue
            findRoomStream(node, roomId, 0)?.let { return it }
        }
    }
    return null
}

private fun findRoomStream(value: Any?, roomId: String, depth: Int): String? {
    if (depth > 30) return null
    when (value) {
        is JSONObject -> {
            if (value.optString("id_str") == roomId) {
                val stream = value.optJSONObject("stream_url")
                val hls = stream?.optString("hls_pull_url").orEmpty().asHttps()
                if (hls.startsWith("https://")) return hls
                val map = stream?.optJSONObject("hls_pull_url_map")
                val keys = map?.keys()
                while (keys != null && keys.hasNext()) {
                    val url = map.optString(keys.next()).asHttps()
                    if (url.startsWith("https://")) return url
                }
            }
            val keys = value.keys()
            while (keys.hasNext()) findRoomStream(value.opt(keys.next()), roomId, depth + 1)?.let { return it }
        }
        is JSONArray -> for (i in 0 until value.length()) {
            findRoomStream(value.opt(i), roomId, depth + 1)?.let { return it }
        }
    }
    return null
}

private fun String.asHttps(): String =
    if (startsWith("http://")) "https://" + removePrefix("http://") else this
