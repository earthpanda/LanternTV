package com.dongpiandi.douyintv.data

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dongpiandi.douyintv.DouyinTvApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/** Reports counts and coarse outcomes only. It never prints account or media data. */
@RunWith(AndroidJUnit4::class)
class DouyinReadOnlyDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun report(name: String, result: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\nDATA_CHECK $name $result\n") })
    }

    private suspend fun <T> check(name: String, block: suspend () -> T, describe: (T) -> String): T? = try {
        block().also { report(name, describe(it)) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Exception details may include credentials, account data, or signed URLs.
        val kind = when {
            e is java.net.SocketTimeoutException -> "timeout"
            e is java.io.IOException -> "network"
            e.javaClass.simpleName == "ApiException" -> "api_error"
            else -> "${e.javaClass.simpleName}"
        }
        report(name, "FAIL category=$kind")
        null
    }

    @Test
    fun playerActionsReadOnly() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as DouyinTvApplication
        val api = app.container.content
        report("session", if (api.hasSession()) "PRESENT" else "ABSENT")
        val videos = check("recommendations", { api.recommendations(1) }) { "OK count=${it.size}" }.orEmpty()
        val sample = videos.firstOrNull { it.authorSecUid.isNotBlank() }
        if (sample != null) {
            check("comments", { api.comments(sample.id) }) { "OK count=${it.comments.size}" }
            check("author_profile", { api.authorProfile(sample.authorSecUid) }) { "OK nickname_present=${it.nickname.isNotBlank()}" }
            check("author_works", { api.authorVideos(sample.authorSecUid) }) { "OK count=${it.videos.size}" }
        } else report("author_and_comments", "SKIP no_video_with_author")
        videos.filter { it.durationMs > 0 }.take(3).forEachIndexed { index, video ->
            check("danmaku_${index + 1}", { api.danmaku(video.id, video.durationMs) }) { "OK count=${it.size}" }
        }
        check("favorites", { api.favorites() }) { "OK count=${it.videos.size}" }
        check("watch_later", { api.watchLater() }) { "OK count=${it.videos.size}" }
        Unit
    }

    @Test
    fun readOnlyCapabilities() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as DouyinTvApplication
        val api = app.container.content
        report("session", if (api.hasSession()) "PRESENT" else "ABSENT")
        val recommended = check("recommendations", { api.recommendations(1) }) { "OK count=${it.size}" }
        if (!recommended.isNullOrEmpty()) {
            check("recommendations_page_2", { api.recommendations(2) }) {
                val firstIds = recommended.map { video -> video.id }.toSet()
                "OK count=${it.size} new=${it.count { video -> video.id !in firstIds }}"
            }
        }
        val profile = check("self_profile", { api.selfProfile() }) {
            "OK nickname_present=${it.nickname.isNotBlank()} sec_uid_present=${it.secUid.isNotBlank()}"
        }
        val favorites = check("favorites", { api.favorites() }) { "OK count=${it.videos.size} has_more=${it.hasMore}" }
        check("watch_later", { api.watchLater() }) { "OK count=${it.videos.size} has_more=${it.hasMore}" }
        check("history", { api.history() }) { "OK count=${it.videos.size} has_more=${it.hasMore} remote_progress=${it.videos.count { video -> video.remoteProgressMs > 0 }}" }
        if (profile?.secUid?.isNotBlank() == true) {
            check("self_works", { api.authorVideos(profile.secUid) }) { "OK count=${it.videos.size} has_more=${it.hasMore}" }
        } else report("self_works", "SKIP no_verified_profile")
        check("search", { api.search("风景") }) {
            if (it.verificationRequired) "RESTRICTED verification_required" else "OK count=${it.videos.size} has_more=${it.hasMore}"
        }
        val video = (recommended.orEmpty() + favorites?.videos.orEmpty()).firstOrNull { it.authorSecUid.isNotBlank() }
        if (video != null) {
            check("author_profile", { api.authorProfile(video.authorSecUid) }) { "OK nickname_present=${it.nickname.isNotBlank()}" }
            val authorPage = check("author_works", { api.authorVideos(video.authorSecUid) }) { "OK count=${it.videos.size} has_more=${it.hasMore}" }
            if (authorPage?.hasMore == true && authorPage.cursor != 0L) {
                check("author_works_page_2", { api.authorVideos(video.authorSecUid, authorPage.cursor) }) {
                    val prior = authorPage.videos.map { item -> item.id }.toSet()
                    "OK count=${it.videos.size} new=${it.videos.count { item -> item.id !in prior }} has_more=${it.hasMore}"
                }
            } else report("author_works_page_2", "SKIP no_next_page")
            check("author_collections", { api.authorCollections(video.authorSecUid) }) { "OK count=${it.collections.size} has_more=${it.hasMore}" }
            check("comments", { api.comments(video.id) }) { "OK count=${it.comments.size}" }
            check("media_metadata", { video }) { "OK urls_present=${it.playUrls.isNotEmpty()} duration_present=${it.durationMs > 0}" }
        } else report("author_and_comments", "SKIP no_video_with_author")
        val liveFirst = check("live_rooms", { api.liveRoomsPage(0) }) {
            "OK count=${it.rooms.size} next_offset=${it.nextOffset} has_more=${it.hasMore}"
        }
        val live = liveFirst?.rooms
        if (liveFirst?.hasMore == true && liveFirst.nextOffset > 0) {
            check("live_rooms_page_2", { api.liveRoomsPage(liveFirst.nextOffset) }) {
                val firstIds = liveFirst.rooms.map { room -> room.id }.toSet()
                "OK count=${it.rooms.size} new=${it.rooms.count { room -> room.id !in firstIds }} next_offset=${it.nextOffset} has_more=${it.hasMore}"
            }
        }
        if (!live.isNullOrEmpty()) {
            val playback = check("live_resolve", { api.resolveLive(live.first()) }) {
                val uri = android.net.Uri.parse(it.streamUrl)
                val path = uri.path.orEmpty().lowercase()
                val type = when { path.endsWith(".m3u8") -> "hls"; path.endsWith(".flv") -> "flv"; else -> "unknown" }
                "OK https=${uri.scheme == "https"} format=$type"
            }
            if (playback != null) {
                check("live_media_http", {
                    withContext(Dispatchers.IO) {
                        val client = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
                            .readTimeout(10, TimeUnit.SECONDS).build()
                        val request = Request.Builder().url(playback.streamUrl)
                            .header("User-Agent", com.dongpiandi.douyintv.network.DouyinApi.USER_AGENT)
                            .header("Referer", "https://live.douyin.com/").get().build()
                        client.newCall(request).execute().use { response ->
                            val body = response.body?.source()
                            val text = if (response.isSuccessful && body != null) {
                                body.request(64 * 1024L)
                                body.buffer.clone().readUtf8(minOf(body.buffer.size, 64 * 1024L))
                            } else ""
                            val variants = text.lineSequence().count { it.startsWith("#EXT-X-STREAM-INF:") }
                            "http=${response.code} playlist=${text.startsWith("#EXTM3U")} variants=$variants"
                        }
                    }
                }) { "OK $it" }
            }
        } else report("live_resolve", "SKIP no_live_rooms")
        Unit
    }
}
