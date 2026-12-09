package com.dongpiandi.douyintv

import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import com.bumptech.glide.Glide
import com.dongpiandi.douyintv.network.DouyinApi
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal class PublicHomeContent(private val app: Application, private val api: DouyinApi) {
    private data class Card(val key: String, val item: CardItem, val artwork: ByteArray?)
    private data class Content(val key: String, val loadedAt: Long, val videos: List<Card>, val rooms: List<Card>) {
        val cards get() = videos + rooms
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refresh: Job? = null
    private var lastAttempt = -RETRY_MS
    @Volatile private var snapshots: List<Content> = emptyList()

    fun refresh() {
        val now = SystemClock.elapsedRealtime()
        if (refresh?.isActive == true || now - lastAttempt < RETRY_MS ||
            snapshots.firstOrNull()?.let { now - it.loadedAt < FRESH_MS } == true
        ) return
        lastAttempt = now
        refresh = scope.launch {
            val videos = async {
                attempt { api.loadMobileShortVideos(1).mapNotNull(::cardForVideo).take(4) }.orEmpty()
            }
            val rooms = async {
                attempt {
                    api.loadPublicLiveRooms().take(3).map { room ->
                        CardItem(room.id, room.title, room.ownerName, room.coverUrl, "", liveRoom = room, live = true)
                    }
                }.orEmpty()
            }
            val videoItems = videos.await()
            val roomItems = rooms.await()
            if (videoItems.isEmpty() && roomItems.isEmpty()) return@launch
            val cards = (videoItems + roomItems).map { item ->
                async(Dispatchers.IO) {
                    Card(if (item.live) "room-${item.id}" else "video-${item.id}", item, loadArtwork(item.cover))
                }
            }.awaitAll()
            val content = Content(UUID.randomUUID().toString(), SystemClock.elapsedRealtime(),
                cards.filterNot { it.item.live }, cards.filter { it.item.live })
            snapshots = (listOf(content) + snapshots).take(2)
        }
    }

    fun snapshot(component: ComponentName): String {
        val content = activeSnapshots().firstOrNull()
        val items = JSONArray()
        fun shortcut(id: String, title: Int, subtitle: Int) {
            items.put(item(component, id, app.getString(title)).put("subtitle", app.getString(subtitle)))
        }
        fun placeholder(id: String, title: Int, subtitle: Int? = null, group: Int? = null) {
            val result = JSONObject().put("id", id).put("title", app.getString(title))
            subtitle?.let { result.put("subtitle", app.getString(it)) }
            group?.let { result.put("group", app.getString(it)) }
            items.put(result)
        }
        fun add(card: Card, group: Int? = null, livePreview: Boolean = false) {
            val title = if (livePreview) app.getString(R.string.home_content_live_now) else card.item.title
            val subtitle = if (livePreview) card.item.title.ifBlank { card.item.author } else card.item.author
            val result = item(component, card.key, title, "${content?.key}/${card.key}")
            label(subtitle, 160).takeIf { it.isNotBlank() }?.let { result.put("subtitle", it) }
            if (livePreview) result.put("showCaption", true)
            if (card.artwork != null && content != null) {
                result.put("image", Uri.Builder().scheme("content").authority("${app.packageName}.homecontent")
                    .appendPath(content.key).appendPath(card.key).build().toString())
            }
            group?.let { result.put("group", app.getString(it)) }
            items.put(result)
        }

        val videos = content?.videos.orEmpty()
        val rooms = content?.rooms.orEmpty()
        videos.firstOrNull()?.let { add(it) } ?: placeholder(
            "featured-empty", R.string.home_content_featured, R.string.home_content_picks_empty,
        )
        shortcut("recommend", R.string.home_shortcut_recommend, R.string.home_content_recommend_hint)
        rooms.firstOrNull()?.let { add(it, livePreview = true) }
            ?: shortcut("live", R.string.home_shortcut_live, R.string.home_content_live_hint)

        val picks = videos.drop(1)
        if (picks.isEmpty()) {
            placeholder("picks-empty", R.string.home_content_picks_empty, group = R.string.home_content_picks)
        } else {
            picks.forEach { add(it, R.string.home_content_picks) }
        }
        val moreRooms = rooms.drop(1)
        if (moreRooms.isEmpty()) {
            val message = if (rooms.isEmpty()) R.string.home_content_live_empty else R.string.home_content_live_no_more
            placeholder("live-empty", message, group = R.string.home_content_live)
        } else {
            moreRooms.forEach { add(it, R.string.home_content_live) }
        }

        return JSONObject().put("protocolMajor", 1)
            .put("snapshotId", content?.key ?: "public-shortcuts")
            .put("template", "media_grid")
            .put("title", app.getString(R.string.home_content_title))
            .put("privacy", "public")
            .put("ttlSeconds", if (content == null) 8 else 45)
            .put("items", items).toString()
    }

    fun playback(action: String): CardItem? = activeSnapshots().firstOrNull { it.key == action.substringBefore('/') }
        ?.cards?.firstOrNull { it.key == action.substringAfter('/', "") }?.item

    fun artwork(path: List<String>): ByteArray? {
        if (path.size != 2) return null
        return activeSnapshots().firstOrNull { it.key == path[0] }
            ?.cards?.firstOrNull { it.key == path[1] }?.artwork
    }

    private fun activeSnapshots(): List<Content> = snapshots.filter {
        SystemClock.elapsedRealtime() - it.loadedAt < EXPIRY_MS
    }

    private fun item(component: ComponentName, key: String, title: String, action: String = key) = JSONObject()
        .put("id", key).put("title", label(title, 80).ifBlank { app.getString(R.string.home_content_title) })
        .put("activity", component.flattenToShortString()).put("actionId", action)

    private fun label(value: String, limit: Int): String = value.filterNot {
        Character.isISOControl(it) || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
    }.trim().take(limit).trimEnd { Character.isHighSurrogate(it) }

    private suspend fun loadArtwork(url: String?): ByteArray? = withContext(Dispatchers.IO) {
        if (url?.startsWith("https://") != true) return@withContext null
        val manager = Glide.with(app)
        val target = manager.asBitmap().load(url).centerCrop().submit(480, 360)
        try {
            val image = target.get(4, TimeUnit.SECONDS)
            ByteArrayOutputStream().use { buffer ->
                if (image.compress(Bitmap.CompressFormat.JPEG, 85, buffer)) buffer.toByteArray() else null
            }
        } catch (_: Exception) {
            null
        } finally {
            manager.clear(target)
        }
    }

    private suspend fun <T> attempt(load: suspend () -> T): T? = try {
        load()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val RETRY_MS = 15_000L
        const val FRESH_MS = 45_000L
        const val EXPIRY_MS = 120_000L
    }
}
