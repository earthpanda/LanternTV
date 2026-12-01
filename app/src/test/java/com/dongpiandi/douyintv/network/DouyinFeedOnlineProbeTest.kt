package com.dongpiandi.douyintv.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Opt-in anonymous network probe; reports counts only and never prints request URLs. */
class DouyinFeedOnlineProbeTest {
    @Test fun probeIndependentFeedPages() {
        assumeTrue(System.getenv("LANTERN_DOUYIN_ONLINE_PROBE") == "1")
        val client = OkHttpClient.Builder().connectTimeout(12, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()
        val signer = AbogusSigner()
        val fp = signer.verifyFp()
        val webId = "7" + System.currentTimeMillis().toString().padEnd(18, '0').take(18)
        val uifid = UUID.randomUUID().toString().replace("-", "").repeat(5)
        fun live(offset: Int): List<String>? {
            val p = SignedParams().add("aid", 6383).add("app_name", "douyin_web").add("live_id", "1")
                .add("device_platform", "web").add("language", "zh-CN").add("enter_from", "link_share")
                .add("cookie_enabled", "true").add("screen_width", 1920).add("screen_height", 1080)
                .add("browser_language", "zh-CN").add("browser_platform", "Win32").add("browser_name", "Chrome")
                .add("browser_version", "131.0.0.0").add("os_name", "Windows").add("os_version", "10")
                .add("channel", "channel_pc_web").add("webid", webId).add("uifid", uifid)
                .add("verifyFp", fp).add("fp", fp).add("request_tag_from", "web").add("need_map", 1)
                .add("liveid", 1).add("is_draw", 1).add("inner_from_drawer", 0).add("custom_count", 50)
                .add("count", 50).add("offset", offset).add("action", "load_more").add("action_type", "loadmore")
                .add("enter_source", "web_homepage_hot_web_live_card").add("source_key", "web_homepage_hot_web_live_card")
                .add("is_ssr", "true").add("maxtime", 0)
            return try {
                val request = Request.Builder().url("https://live.douyin.com/webcast/feed/?${p.sign(signer)}")
                    .header("User-Agent", DouyinApi.USER_AGENT).header("Referer", "https://live.douyin.com/")
                    .header("uifid", uifid).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) { println("LIVE_PROBE offset=$offset http=${response.code}"); return null }
                    val root = Json.parseToJsonElement(response.body?.string().orEmpty()) as? JsonObject ?: return null
                    val rows = root["data"] as? JsonArray ?: return null
                    val ids = rows.mapNotNull { row ->
                        val data = (row as? JsonObject)?.get("data") as? JsonObject
                        (data?.get("id_str") as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                    }
                    println("LIVE_PROBE offset=$offset raw=${rows.size} mapped=${ids.size}")
                    ids
                }
            } catch (e: Exception) { println("LIVE_PROBE offset=$offset error=${e.javaClass.simpleName}"); null }
        }
        val first = live(0)
        if (!first.isNullOrEmpty()) {
            val second = live(first.size)
            if (second != null) println("LIVE_PROBE second_new=${second.count { it !in first.toSet() }}")
        }
    }
}
