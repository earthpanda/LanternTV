package com.dongpiandi.douyintv.network

import android.os.Build
import com.dongpiandi.douyintv.model.ShortVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Guest recommendation fallback using the mobile feed response. */
internal class MobileRecommendationFeed(private val client: OkHttpClient) {
    suspend fun resolveVideo(videoId: String): List<String> = withContext(Dispatchers.IO) {
        if (videoId.length !in 8..24 || !videoId.all(Char::isDigit)) return@withContext emptyList()
        val version = Build.VERSION.RELEASE.orEmpty().ifBlank { "13" }
        val model = Build.MODEL.orEmpty().ifBlank { "Android" }
        val url = "https://aweme.snssdk.com/aweme/v1/feed/".toHttpUrl().newBuilder()
            .addQueryParameter("device_platform", "android")
            .addQueryParameter("aid", "1128")
            .addQueryParameter("channel", "douyin")
            .addQueryParameter("version_code", "391000")
            .addQueryParameter("version_name", "39.10.0")
            .addQueryParameter("device_type", model)
            .addQueryParameter("os_version", version)
            .addQueryParameter("os_api", Build.VERSION.SDK_INT.toString())
            .addQueryParameter("device_id", "0")
            .addQueryParameter("install_id", "0")
            .addQueryParameter("aweme_id", videoId)
            .build()
        val request = Request.Builder().url(url)
            .header("User-Agent", "com.ss.android.ugc.aweme/391000 (Linux; U; Android $version; zh_CN; $model)")
            .header("Accept", "application/json").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("视频地址请求失败：HTTP ${response.code}")
            val body = response.body ?: throw IOException("视频地址响应为空")
            if (body.contentLength() > MAX_RESPONSE_BYTES) throw IOException("视频地址响应过大")
            val root = Json.parseToJsonElement(readBounded(body.byteStream()).toString(Charsets.UTF_8)) as? JsonObject
                ?: throw IOException("视频地址响应无效")
            val items = root["aweme_list"] as? JsonArray ?: return@use emptyList()
            val item = items.filterIsInstance<JsonObject>().firstOrNull {
                (it["aweme_id"] as? JsonPrimitive)?.contentOrNull == videoId
            } ?: return@use emptyList()
            val video = item["video"] as? JsonObject ?: return@use emptyList()
            listOf("play_addr_h264", "play_addr").flatMap { key ->
                val address = video[key] as? JsonObject
                (address?.get("url_list") as? JsonArray).orEmpty().mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.replaceFirst("http://", "https://")
                        ?.takeIf { candidate -> candidate.startsWith("https://") }
                }
            }.distinct()
        }
    }

    suspend fun load(page: Int): List<ShortVideo> = withContext(Dispatchers.IO) {
        val version = Build.VERSION.RELEASE.orEmpty().ifBlank { "13" }
        val model = Build.MODEL.orEmpty().ifBlank { "Android" }
        val userAgent = "com.ss.android.ugc.aweme/391000 (Linux; U; Android $version; zh_CN; $model)"
        val url = "https://aweme.snssdk.com/aweme/v2/feed/".toHttpUrl().newBuilder()
            .addQueryParameter("device_platform", "android")
            .addQueryParameter("aid", "1128")
            .addQueryParameter("channel", "douyin")
            .addQueryParameter("version_code", "391000")
            .addQueryParameter("version_name", "39.10.0")
            .addQueryParameter("device_type", model)
            .addQueryParameter("os_version", version)
            .addQueryParameter("os_api", Build.VERSION.SDK_INT.toString())
            .addQueryParameter("language", "zh")
            .addQueryParameter("count", "10")
            .addQueryParameter("refresh_index", page.coerceAtLeast(1).toString())
            .addQueryParameter("device_id", "0")
            .addQueryParameter("install_id", "0")
            .addQueryParameter("cold_start", if (page <= 1) "1" else "0")
            .addQueryParameter("refer", "1")
            .addQueryParameter("pull_type", if (page <= 1) "2" else "0")
            .addQueryParameter("aweme_rec_raw_data", "{\"is_client\":false}")
            .build()
        val request = Request.Builder().url(url).header("User-Agent", userAgent).header("Accept", "*/*").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("推荐请求失败：HTTP ${response.code}")
            val body = response.body ?: throw IOException("推荐响应为空")
            if (body.contentLength() > MAX_RESPONSE_BYTES) throw IOException("推荐响应过大")
            val bytes = readBounded(body.byteStream())
            decodeMobileRecommendations(bytes)
        }
    }

    private fun readBounded(stream: java.io.InputStream): ByteArray = stream.use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (output.size() + count > MAX_RESPONSE_BYTES) throw IOException("响应过大")
            output.write(buffer, 0, count)
        }
        output.toByteArray()
    }

    private companion object { const val MAX_RESPONSE_BYTES = 5 * 1024 * 1024 }
}

internal fun decodeMobileRecommendations(bytes: ByteArray): List<ShortVideo> {
    val root = ProtoFields.parse(bytes)
    if (root.number(1) != 0L) throw IOException("推荐接口返回错误")
    return root.messages(5).mapNotNull { item ->
        val id = item.string(1).ifBlank { item.number(1).takeIf { it > 0 }?.toString().orEmpty() }
        if (id.length < 8 || !id.all(Char::isDigit)) return@mapNotNull null
        val video = (item.messages(7) + item.messages(8)).firstOrNull { it.messages(1).isNotEmpty() }
            ?: return@mapNotNull null
        val urls = (video.messages(1) + video.messages(9) + video.messages(8))
            .flatMap { it.urls() }.distinct()
        if (urls.isEmpty()) return@mapNotNull null
        val author = (item.messages(4) + item.messages(5)).firstOrNull()
        val stats = (item.messages(10) + item.messages(11)).firstOrNull()
        ShortVideo(
            id = id,
            description = item.string(2),
            authorName = author?.string(3).orEmpty().ifBlank { author?.string(2).orEmpty() },
            authorSecUid = author?.string(191).orEmpty().takeIf { it.startsWith("MS4wLjAB") }.orEmpty(),
            authorUid = author?.string(1).orEmpty(),
            authorAvatarUrl = author?.let { (it.messages(6) + it.messages(7) + it.messages(8)).firstNotNullOfOrNull { avatar -> avatar.urls().firstOrNull() } },
            playUrls = urls,
            coverUrl = (video.messages(2) + video.messages(10) + video.messages(5))
                .firstNotNullOfOrNull { it.urls().firstOrNull() },
            videoWidth = video.number(3).coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
            videoHeight = video.number(4).coerceIn(0, Int.MAX_VALUE.toLong()).toInt(),
            durationMs = listOf(12, 22, 32).firstNotNullOfOrNull { video.number(it).takeIf { n -> n > 0 } } ?: 0,
            likeCount = stats?.number(3) ?: 0,
            commentCount = stats?.number(2) ?: 0,
        )
    }.distinctBy(ShortVideo::id)
}

/** Reads only the fields needed by the feed; malformed lengths are rejected. */
private class ProtoFields(private val values: Map<Int, List<Any>>) {
    fun number(field: Int): Long = values[field]?.filterIsInstance<Long>()?.firstOrNull() ?: 0
    fun string(field: Int): String = values[field]?.filterIsInstance<ByteArray>()?.firstOrNull()
        ?.toString(Charsets.UTF_8).orEmpty()
    fun messages(field: Int): List<ProtoFields> = values[field].orEmpty().filterIsInstance<ByteArray>()
        .mapNotNull { runCatching { parse(it) }.getOrNull() }
    fun urls(): List<String> = values[2].orEmpty().filterIsInstance<ByteArray>()
        .map { it.toString(Charsets.UTF_8) }.filter { it.startsWith("https://") || it.startsWith("http://") }

    companion object {
        fun parse(bytes: ByteArray): ProtoFields {
            var pos = 0
            fun readVarint(): Long {
                var result = 0L
                for (shift in 0..63 step 7) {
                    if (pos >= bytes.size) throw IOException("推荐响应不完整")
                    val b = bytes[pos++].toInt() and 0xff
                    result = result or ((b and 0x7f).toLong() shl shift)
                    if (b and 0x80 == 0) return result
                }
                throw IOException("推荐响应格式错误")
            }
            val values = mutableMapOf<Int, MutableList<Any>>()
            while (pos < bytes.size) {
                val tag = readVarint()
                val field = (tag ushr 3).toInt()
                if (field <= 0) throw IOException("推荐响应格式错误")
                val value: Any? = when ((tag and 7).toInt()) {
                    0 -> readVarint()
                    1 -> { if (bytes.size - pos < 8) throw IOException("推荐响应不完整"); pos += 8; null }
                    2 -> {
                        val size = readVarint()
                        if (size < 0 || size > bytes.size - pos) throw IOException("推荐响应不完整")
                        bytes.copyOfRange(pos, pos + size.toInt()).also { pos += size.toInt() }
                    }
                    5 -> { if (bytes.size - pos < 4) throw IOException("推荐响应不完整"); pos += 4; null }
                    else -> throw IOException("推荐响应格式错误")
                }
                if (value != null) values.getOrPut(field) { mutableListOf() }.add(value)
            }
            return ProtoFields(values)
        }
    }
}
