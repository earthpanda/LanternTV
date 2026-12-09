package com.dongpiandi.douyintv.network

import android.os.SystemClock
import android.webkit.CookieManager
import android.util.Log
import com.dongpiandi.douyintv.data.DeviceIdentityStore
import com.dongpiandi.douyintv.data.SessionCookie
import com.dongpiandi.douyintv.data.SessionStore
import com.dongpiandi.douyintv.model.CollectionPage
import com.dongpiandi.douyintv.model.CommentPage
import com.dongpiandi.douyintv.model.DanmakuMessage
import com.dongpiandi.douyintv.model.LivePlayback
import com.dongpiandi.douyintv.model.LiveRoom
import com.dongpiandi.douyintv.model.LiveRoomPage
import com.dongpiandi.douyintv.model.SearchPage
import com.dongpiandi.douyintv.model.ShortComment
import com.dongpiandi.douyintv.model.ShortVideo
import com.dongpiandi.douyintv.model.UserProfile
import com.dongpiandi.douyintv.model.VideoCollection
import com.dongpiandi.douyintv.model.VideoPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class DouyinApi(
    private val identityStore: DeviceIdentityStore,
    private val sessionStore: SessionStore,
    private val signer: AbogusSigner = AbogusSigner(),
    private val webTransport: DouyinWebTransport? = null,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        encodeDefaults = true
    }
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .eventListenerFactory { call -> call.request().tag(FeedHttpTiming::class.java) ?: EventListener.NONE }
        .build()
    private val searchClient = client.newBuilder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()
    private val mobileRecommendationFeed = MobileRecommendationFeed(client)

    internal suspend fun loadMobileShortVideos(page: Int): List<ShortVideo> = mobileRecommendationFeed.load(page)
    internal suspend fun resolveMobileVideo(videoId: String): List<String> = mobileRecommendationFeed.resolveVideo(videoId)
    private val ttwidMutex = Mutex()
    private val selfUidMutex = Mutex()
    private val csrfMutex = Mutex()
    private val searchRequests = SearchRequests(SystemClock::elapsedRealtime)
    private var searchSession: SearchSession? = null
    @Volatile
    private var cachedSelfUid: String? = null
    @Volatile
    private var cachedSelfUidSessionFingerprint: String? = null
    @Volatile
    private var cachedCsrfToken: String? = null
    @Volatile
    private var cachedCsrfSessionFingerprint: String? = null
    @Volatile
    private var csrfTokenExpiresAtMs = 0L

    suspend fun loadShortVideos(page: Int): List<ShortVideo> = loadFeed("recommend", page, buildRequest = { cookies ->
        val params = commonWebParams(cookies)
            .add("count", 20)
            .add("tag_id", "")
            .add("Seo-Flag", 0)
            .add("refresh_index", page.coerceAtLeast(1))
            .add(
                "awemePcRecRawData",
                """{"is_xigua_user":0,"danmaku_switch_status":0,"is_client":false}""",
            )
        requestBuilder(
            url = "$WEB_HOST/aweme/v1/web/channel/feed/?${params.sign(signer)}",
            referer = "$WEB_HOST/discover",
            cookies = cookies,
        ).get().build()
    }) { body ->
        val response = json.decodeFromString<ChannelFeedResponse>(body)
        if (response.status_code != 0) {
            throw ApiException(response.status_msg ?: "短视频接口返回 ${response.status_code}")
        }
        response.aweme_list.mapNotNull(::mapVideo)
    }

    /** Guest fallback feed; all results use the same normalized video model. */
    internal suspend fun loadTabShortVideos(page: Int): List<ShortVideo> =
        loadFeed("recommend_tab", page, buildRequest = { cookies ->
            val params = commonWebParams(cookies)
                .add("count", 20)
                .add("refresh_index", page.coerceAtLeast(1))
                .add("tag_id", "")
                .add("channel_id", 0)
                .add("cursor", (page.coerceAtLeast(1) - 1) * 20)
            requestBuilder(
                url = "$WEB_HOST/aweme/v1/web/tab/feed/?${params.sign(signer)}",
                referer = "$WEB_HOST/",
                cookies = cookies,
            ).get().build()
        }) { body ->
            val response = json.decodeFromString<ChannelFeedResponse>(body)
            if (response.status_code != 0) throw ApiException(response.status_msg ?: "推荐接口返回 ${response.status_code}")
            response.aweme_list.mapNotNull(::mapVideo)
        }

    suspend fun loadComments(
        awemeId: String,
        cursor: Long = 0,
        count: Int = 50,
    ): CommentPage = withContext(Dispatchers.IO) {
        val webPage = try {
            loadWebComments(awemeId, cursor, count)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (cursor != 0L) throw error
            null
        }
        if (webPage != null && (cursor > 0 || webPage.comments.isNotEmpty())) {
            return@withContext webPage
        }
        loadMobileComments(awemeId, count)
    }

    private suspend fun loadWebComments(awemeId: String, cursor: Long, count: Int): CommentPage {
        ensureTtwid()
        val cookies = cookieEntries()
        val params = commonWebParams(cookies)
            .add("aweme_id", awemeId)
            .add("cursor", cursor)
            .add("count", count.coerceIn(1, 20))
            .add("item_type", 0)
            .add("insert_ids", "")
            .add("whale_cut_token", "")
            .add("cut_version", 1)
        val request = requestBuilder(
            url = "$WEB_HOST/aweme/v1/web/comment/list/?${params.sign(signer)}",
            referer = "$WEB_HOST/video/$awemeId",
            cookies = cookies,
        ).get().build()
        val response = json.decodeFromString<WebCommentListResponse>(executeText(request))
        if (response.status_code != 0) {
            throw ApiException(response.status_msg.orEmpty().ifBlank { "评论接口返回 ${response.status_code}" })
        }
        val comments = response.comments.orEmpty().mapNotNull(::mapComment).distinctBy(ShortComment::id)
        val more = response.has_more?.let { it.booleanOrNull ?: (it.intOrNull == 1) } == true
        return CommentPage(comments, response.cursor, more && response.cursor > cursor, response.total)
    }

    private fun loadMobileComments(awemeId: String, count: Int): CommentPage {
        val params = SignedParams()
            .add("aweme_id", awemeId)
            .add("cursor", 0)
            .add("count", count.coerceIn(1, 50))
        val request = Request.Builder()
            .url("$IES_HOST/web/api/v2/comment/list/?${params.encoded()}")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json, text/plain, */*")
            .header("Referer", "$WEB_HOST/video/$awemeId")
            .get()
            .build()
        val response = json.decodeFromString<MobileCommentListResponse>(executeText(request))
        val statusCode = response.status_code?.statusCode ?: 0
        if (statusCode != 0) {
            val message = response.status_code?.statusMsg.orEmpty()
            throw ApiException(message.ifBlank { "评论接口返回 $statusCode" })
        }
        val comments = response.comments.orEmpty()
            .mapNotNull(::mapComment)
            .distinctBy(ShortComment::id)
        return CommentPage(
            comments = comments,
            cursor = 0,
            hasMore = false,
            total = 0,
        )
    }

    suspend fun loadDanmaku(
        itemId: String,
        durationMs: Long,
    ): List<DanmakuMessage> = withContext(Dispatchers.IO) {
        if (itemId.isBlank() || durationMs <= 0) return@withContext emptyList()
        ensureTtwid()
        val listMessages = try {
            loadDanmakuList(itemId, durationMs)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptyList()
        }
        if (listMessages.isNotEmpty()) return@withContext listMessages
        loadDanmakuByTimeWindow(itemId, durationMs)
    }

    private suspend fun loadDanmakuList(
        itemId: String,
        durationMs: Long,
    ): List<DanmakuMessage> {
        val collected = linkedMapOf<String, DanmakuMessage>()
        var offset = 0
        var page = 0
        while (page < DANMAKU_MAX_PAGES) {
            val params = commonWebParams()
                .add("app_name", "aweme")
                .add("format", "json")
                .add("group_id", itemId)
                .add("item_id", itemId)
                .add("offset", offset)
                .add("count", DANMAKU_LIST_PAGE_SIZE)
            val request = requestBuilder(
                url = "$WEB_HOST/aweme/v1/web/danmaku/list/?${params.sign(signer)}",
                referer = "$WEB_HOST/video/$itemId",
            ).get().build()
            val response = json.decodeFromString<DanmakuListResponse>(executeText(request))
            if (response.status_code != 0) {
                throw ApiException(
                    response.status_msg ?: "弹幕列表接口返回 ${response.status_code}",
                )
            }
            val entries = response.danmaku_list.orEmpty()
            val before = collected.size
            entries.mapNotNull(::mapDanmaku).forEach { message ->
                if (message.offsetMs <= durationMs) {
                    collected.putIfAbsent(message.id, message)
                }
            }
            val added = collected.size - before
            val hasMore = response.has_more.asHasMore()
            if (!hasMore || entries.isEmpty()) break
            if (added == 0 && page > 0) break
            offset += DANMAKU_LIST_PAGE_SIZE
            page += 1
            if (page < DANMAKU_MAX_PAGES) delay(DANMAKU_PAGE_DELAY_MS)
        }
        return collected.values.sortedBy(DanmakuMessage::offsetMs)
    }

    private suspend fun loadDanmakuByTimeWindow(
        itemId: String,
        durationMs: Long,
    ): List<DanmakuMessage> {
        val collected = linkedMapOf<String, DanmakuMessage>()
        var startTimeMs = 0L
        var page = 0
        while (startTimeMs < durationMs && page < DANMAKU_MAX_PAGES) {
            val params = commonWebParams()
                .add("item_id", itemId)
                .add("duration", durationMs)
                .add("start_time", startTimeMs)
                .add("end_time", (durationMs - 1).coerceAtLeast(0))
                .add("danmaku_switch_status", 1)
            val request = requestBuilder(
                url = "$WEB_HOST/aweme/v1/web/danmaku/get_v2/?${params.sign(signer)}",
                referer = "$WEB_HOST/video/$itemId",
            ).get().build()
            val response = json.decodeFromString<DanmakuListResponse>(executeText(request))
            if (response.status_code != 0) {
                throw ApiException(
                    response.status_msg ?: "弹幕接口返回 ${response.status_code}",
                )
            }
            val entries = response.danmaku_list.orEmpty()
            entries.mapNotNull(::mapDanmaku).forEach { message ->
                if (message.offsetMs <= durationMs) {
                    collected.putIfAbsent(message.id, message)
                }
            }
            val maxOffsetMs = entries.maxOfOrNull { it.offset_time } ?: break
            if (response.total > 0L && collected.size >= response.total) break
            if (maxOffsetMs >= durationMs - 1) break
            val nextStartTimeMs = maxOffsetMs + 1
            if (nextStartTimeMs <= startTimeMs) break
            startTimeMs = nextStartTimeMs
            page += 1
            if (page < DANMAKU_MAX_PAGES) delay(DANMAKU_PAGE_DELAY_MS)
        }
        return collected.values.sortedBy(DanmakuMessage::offsetMs)
    }

    suspend fun loadFavoriteVideos(
        cursor: Long = 0,
        count: Int = 20,
    ): VideoPage = withContext(Dispatchers.IO) {
        ensureTtwid()
        val body = SignedParams()
            .add("count", count.coerceIn(1, 20))
            .add("cursor", cursor.coerceAtLeast(0))
            .encoded()
        val params = commonWebParams()
        val request = writeRequestBuilder(
            url = "$WEB_HOST/aweme/v1/web/aweme/listcollection/?" +
                params.sign(signer),
            referer =
                "$WEB_HOST/user/self?from_tab_name=main&showTab=favorite_collection",
        )
            .header("Origin", WEB_HOST)
            .post(body.toRequestBody(FORM_MEDIA_TYPE))
            .build()
        val response = json.decodeFromString<FavoriteListResponse>(executeText(request))
        if (response.status_code != 0) {
            throw ApiException(response.status_msg ?: "收藏列表接口返回 ${response.status_code}")
        }
        VideoPage(
            videos = response.aweme_list.orEmpty().mapNotNull(::mapVideo),
            cursor = response.max_cursor.takeIf { it > 0L } ?: response.cursor,
            hasMore = response.has_more != 0,
        )
    }

    suspend fun loadWatchLaterVideos(
        offset: Long = 0,
        count: Int = 20,
    ): VideoPage = withContext(Dispatchers.IO) {
        ensureTtwid()
        val pageSize = count.coerceIn(1, 20)
        val params = commonWebParams()
            .add("offset", offset.coerceAtLeast(0))
            .add("list_type", 0)
            .add("operate_type", 0)
        val request = requestBuilder(
            url = "$WEB_HOST/aweme/v1/web/watchlater/list/?" +
                params.sign(signer),
            referer =
                "$WEB_HOST/user/self?from_tab_name=main&showTab=watch_later",
        ).get().build()
        val response = json.decodeFromString<WatchLaterListResponse>(
            executeText(request),
        )
        if (response.status_code != 0) {
            throw ApiException(
                response.status_msg ?: "稍后再看接口返回 ${response.status_code}",
            )
        }
        val videos = response.videoDtos(json).mapNotNull(::mapVideo)
        VideoPage(
            videos = videos,
            cursor = response.nextOffset(offset, pageSize),
            hasMore = response.hasMore && videos.isNotEmpty(),
        )
    }

    suspend fun setWatchLater(
        awemeId: String,
        add: Boolean,
    ) = withContext(Dispatchers.IO) {
        require(awemeId.isNotBlank()) { "视频标识不能为空" }
        ensureTtwid()
        val params = commonWebParams()
        val accountUid = selfUidForWrite()
        val path = if (add) {
            "/aweme/v1/web/watchlater/upsert/"
        } else {
            "/aweme/v1/web/watchlater/remove/"
        }
        val body = if (add) {
            json.encodeToString(
                WatchLaterUpsertPayload.serializer(),
                WatchLaterUpsertPayload(
                    item_to_playinfo = mapOf(
                        awemeId to WatchLaterPlayInfoDto(),
                    ),
                ),
            )
        } else {
            json.encodeToString(
                WatchLaterRemovePayload.serializer(),
                WatchLaterRemovePayload(remove_item_ids = listOf(awemeId)),
            )
        }
        val signedParams = params.sign(signer, body)
        val responseBody = sendActionWrite(
            path = path,
            signedParams = signedParams,
            accountUid = accountUid,
            body = body,
            referer =
                "$WEB_HOST/user/self?from_tab_name=main&showTab=watch_later",
            useWebTransport = false,
            host = WEB_HOST,
        )
        if (responseBody.isBlank()) {
            throw ApiException("稍后观看操作未确认，请稍后重试")
        }
        val response = json.decodeFromString<WatchLaterActionResponse>(
            responseBody,
        )
        val status = response.status_code ?: throw ApiException("稍后观看操作未确认，请稍后重试")
        if (status != 0) {
            invalidateCsrfToken()
            Log.w(
                "DouyinTvHistory",
                "watch later action rejected status=$status " +
                    "message=${response.status_msg.orEmpty().take(80)} " +
                    "bodyLength=${responseBody.length}",
            )
            throw ApiException(
                response.status_msg ?: "稍后观看操作返回 $status",
            )
        }
    }

    suspend fun loadAccountHistory(
        cursor: Long = 0,
        count: Int = 20,
    ): VideoPage = withContext(Dispatchers.IO) {
        ensureTtwid()
        val params = commonWebParams()
            .add("count", count.coerceIn(1, 20))
            .add("max_cursor", cursor.coerceAtLeast(0))
            .add("directory", 0)
            .add("category", 0)
            .add("status", -1)
        val request = requestBuilder(
            url = "$WEB_HOST/aweme/v1/web/history/read/?" + params.sign(signer),
            referer = "$WEB_HOST/user/self?from_tab_name=main&showTab=history",
        ).get().build()
        val responseBody = executeText(request)
        val response = json.decodeFromString<VideoListResponse>(responseBody)
        if (response.status_code != 0) {
            throw ApiException(
                response.status_msg ?: "账号历史接口返回 ${response.status_code}",
            )
        }
        val videos = response.aweme_list.orEmpty().mapNotNull(::mapVideo)
        Log.d(
            "DouyinTvHistory",
            "history read status=${response.status_code} " +
                "raw=${response.aweme_list.orEmpty().size} " +
                "mapped=${videos.size} cursor=${response.max_cursor} " +
                "hasMore=${response.has_more}",
        )
        VideoPage(
            videos = videos,
            cursor = response.max_cursor.takeIf { it > 0L } ?: response.cursor,
            hasMore = response.has_more != 0,
        )
    }

    suspend fun writePlaybackProgress(
        itemId: String,
        durationMs: Long,
        positionMs: Long,
    ) = withContext(Dispatchers.IO) {
        require(itemId.isNotBlank()) { "视频标识不能为空" }
        if (durationMs <= 0L) return@withContext
        ensureTtwid()
        val params = commonWebParams()
        val accountUid = selfUidForWrite()
        val body = SignedParams()
            .add("item_id", itemId)
            .add("item_duration", durationMs.coerceAtLeast(0L))
            .add("item_progress", positionMs.coerceIn(0L, durationMs))
            .encoded()
        val signedParams = params.sign(signer, body)
        val request = writeRequestBuilder(
            url = "$WEB_HOST/aweme/v1/web/play/progress/?" +
                signedParams +
                "&uid=" + accountUidParam(accountUid),
            referer = "$WEB_HOST/?recommend=1",
        )
            .header("Origin", WEB_HOST)
            .post(body.toRequestBody(FORM_MEDIA_TYPE))
            .build()
        val responseBody = executeText(request, allowEmpty = true)
        val status = progressWriteStatus(json, responseBody)
            ?: throw ApiException("播放进度写入未确认")
        if (status != 0) {
            invalidateCsrfToken()
            throw ApiException("播放进度接口返回 $status")
        }
    }

    suspend fun setFavorite(
        awemeId: String,
        favorite: Boolean,
    ) = withContext(Dispatchers.IO) {
        require(awemeId.isNotBlank()) { "视频标识不能为空" }
        ensureTtwid()
        val body = json.encodeToString(
            FavoriteActionPayload.serializer(),
            FavoriteActionPayload(
                action = if (favorite) 1 else 0,
                aweme_id = awemeId,
            ),
        )
        val params = commonWebParams()
        val accountUid = selfUidForWrite()
        val signedParams = params.sign(signer, body)
        val responseBody = sendActionWrite(
            path = "/aweme/v1/web/aweme/collect/",
            signedParams = signedParams,
            accountUid = accountUid,
            body = body,
            referer = if (favorite) {
                "$WEB_HOST/?recommend=1"
            } else {
                "$WEB_HOST/user/self?from_tab_name=main&showTab=favorite_collection"
            },
        )
        if (responseBody.isBlank()) {
            throw ApiException("收藏操作未确认，请稍后重试")
        }
        val response = json.decodeFromString<FavoriteActionResponse>(responseBody)
        val status = response.status_code ?: throw ApiException("收藏操作未确认，请稍后重试")
        if (status != 0) {
            invalidateCsrfToken()
            throw ApiException(response.status_msg ?: "收藏操作返回 $status")
        }
    }

    suspend fun writeAccountHistory(
        awemeId: String,
        authorId: String,
        preItemId: String,
        preItemSeen: Int,
    ) = withContext(Dispatchers.IO) {
        require(awemeId.isNotBlank()) { "视频标识不能为空" }
        require(authorId.isNotBlank()) { "作者标识不能为空" }
        ensureTtwid()
        val body = SignedParams()
            .add("aweme_id", awemeId)
            .add("author_id", authorId)
        if (preItemId.isNotBlank()) {
            body.add("pre_item_seen", preItemSeen.coerceIn(0, 1))
                .add("pre_item_id", preItemId)
        }
        val encodedBody = body.encoded()
        val params = commonWebParams()
        val accountUid = selfUidForWrite()
        val signedParams = params.sign(signer, encodedBody)
        val request = writeRequestBuilder(
            url = "$WEB_HOST/aweme/v1/web/history/write/?" +
                signedParams +
                "&uid=" + accountUidParam(accountUid),
            referer = "$WEB_HOST/?recommend=1",
        )
            .header("Origin", WEB_HOST)
            .post(encodedBody.toRequestBody(FORM_MEDIA_TYPE))
            .build()
        val response = json.decodeFromString<HistoryWriteResponse>(executeText(request))
        if (response.status_code != 0) {
            invalidateCsrfToken()
            throw ApiException(
                response.status_msg ?: "账号历史写入返回 ${response.status_code}",
            )
        }
    }

    suspend fun setFollow(
        authorUid: String,
        authorSecUid: String,
        follow: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        if (authorUid.isBlank() && authorSecUid.isBlank()) {
            throw ApiException("作者信息不完整")
        }
        val targetUid = authorUid.trim().ifBlank {
            loadAuthorProfile(authorSecUid).uid.trim()
        }
        if (targetUid.isBlank()) {
            throw ApiException("作者信息不完整")
        }
        ensureTtwid()
        val accountUid = selfUidForWrite()
        if (targetUid == accountUid) {
            throw ApiException("不能关注自己")
        }
        val encodedBody = json.encodeToString(
            FollowUserPayload.serializer(),
            FollowUserPayload(
                user_id = targetUid,
                type = if (follow) 1 else 0,
            ),
        )
        val params = commonWebParams()
        val signedParams = params.sign(signer, encodedBody)
        val responseBody = sendActionWrite(
            path = "/aweme/v1/web/commit/follow/user/",
            signedParams = signedParams,
            accountUid = accountUid,
            body = encodedBody,
            referer = "$WEB_HOST/user/${authorSecUid.ifBlank { targetUid }}",
        )
        if (responseBody.isBlank()) {
            if (authorSecUid.isBlank()) {
                throw ApiException("关注状态未确认，请稍后重试")
            }
            val latestFollowStatus = loadAuthorProfile(authorSecUid).followStatus
            val expected = if (follow) 1 else 0
            if ((latestFollowStatus > 0) != (expected > 0)) {
                throw ApiException("关注状态未确认，请稍后重试")
            }
            return@withContext latestFollowStatus > 0
        }
        val response = json.decodeFromString<FollowUserResponse>(responseBody)
        if (response.status_code != 0) {
            invalidateCsrfToken()
            throw ApiException(response.status_msg ?: "关注操作返回 ${response.status_code}")
        }
        val followStatus = response.follow_status
            ?: throw ApiException("关注状态未确认，请稍后重试")
        followStatus > 0
    }

    private suspend fun sendActionWrite(
        path: String,
        signedParams: String,
        accountUid: String,
        body: String,
        referer: String,
        useWebTransport: Boolean = true,
        host: String = WRITE_HOST,
    ): String {
        val transport = webTransport
        if (useWebTransport && transport != null) {
            return transport.post(
                path = path,
                body = body,
                queryParams = WEB_SEARCH_PARAMS,
            ).body
        }
        val request = writeRequestBuilder(
            url = "$host$path?" +
                signedParams +
                "&uid=" + accountUidParam(accountUid),
            referer = referer,
            fetchSite = if (host == WEB_HOST) "same-origin" else "same-site",
        )
            .header("Origin", WEB_HOST)
            .post(body.toRequestBody(FORM_MEDIA_TYPE))
            .build()
        return executeText(request, allowEmpty = true)
    }

    suspend fun loadAuthorVideos(
        authorSecUid: String,
        cursor: Long = 0,
        count: Int = 20,
    ): VideoPage = withContext(Dispatchers.IO) {
        if (authorSecUid.isBlank()) throw ApiException("作者信息不完整")
        ensureTtwid()
        val params = commonWebParams()
            .add("sec_user_id", authorSecUid)
            .add("max_cursor", cursor.coerceAtLeast(0))
            .add("count", count.coerceIn(1, 20))
            .add("locate_item_id", "")
            .add("locate_query", "false")
            .add("show_live_replay_strategy", 1)
            .add("need_time_list", 1)
            .add("time_list_query", 0)
            .add("publish_video_strategy_type", 2)
        val request = requestBuilder(
            url = "$WEB_HOST/aweme/v1/web/aweme/post/?" + params.sign(signer),
            referer = "$WEB_HOST/user/$authorSecUid",
        ).get().build()
        val response = json.decodeFromString<AuthorPostResponse>(executeText(request))
        if (response.status_code != 0) {
            throw ApiException(response.status_msg ?: "博主视频接口返回 ${response.status_code}")
        }
        VideoPage(
            videos = response.aweme_list.orEmpty().mapNotNull(::mapVideo),
            cursor = response.max_cursor.takeIf { it > 0L } ?: response.cursor,
            hasMore = response.has_more != 0,
        )
    }

    suspend fun loadSelfLikedVideos(
        accountSecUid: String,
        cursor: Long = 0,
    ): VideoPage = withContext(Dispatchers.IO) {
        if (!sessionStore.hasSession()) throw DouyinSessionExpiredException()
        if (accountSecUid.isBlank()) throw ApiException("账号标识不可用")
        ensureTtwid()
        val cookies = cookieEntries()
        val verifyFp = cookies["s_v_web_id"] ?: identityStore.verifyFp
        val params = commonWebParams(cookies, includeWebId = false)
            .add("verifyFp", verifyFp)
            .add("fp", verifyFp)
            .add("sec_user_id", accountSecUid)
            .add("max_cursor", cursor.coerceAtLeast(0))
            .add("min_cursor", 0)
            .add("count", 18)
        val request = requestBuilder(
            url = "$WEB_HOST/aweme/v1/web/aweme/favorite/?${params.sign(signer)}",
            referer = "$WEB_HOST/user/self?showTab=like",
            cookies = cookies,
        ).build()
        val body = executeText(request, emptyMessage = "喜欢列表暂未返回，请稍后重试", checkSession = true)
        val response = json.decodeFromString<SelfLikedVideoListResponse>(body)
        Log.i("LanternLikes", "list status=${response.status_code} items=${response.aweme_list?.size ?: 0}")
        val status = response.status_code ?: throw ApiException("喜欢列表回执无效")
        if (isSelfProfileSessionExpired(status, response.status_msg)) throw DouyinSessionExpiredException()
        if (status != 0) throw ApiException(response.status_msg?.takeIf(String::isNotBlank) ?: "喜欢列表加载失败")
        val nextCursor = response.max_cursor.takeIf { it > 0 } ?: response.cursor
        VideoPage(
            videos = response.aweme_list.orEmpty().mapNotNull(::mapVideo),
            cursor = nextCursor,
            hasMore = response.has_more.asHasMore() && nextCursor > cursor,
        )
    }

    suspend fun loadAuthorLikedVideos(
        authorSecUid: String,
        cursor: Long = 0,
        count: Int = 20,
    ): VideoPage = withContext(Dispatchers.IO) {
        if (authorSecUid.isBlank()) throw ApiException("作者信息不完整")
        ensureTtwid()
        val params = commonWebParams()
            .add("sec_user_id", authorSecUid)
            .add("max_cursor", cursor.coerceAtLeast(0))
            .add("min_cursor", 0)
            .add("count", count.coerceIn(1, 20))
            .add("whale_cut_token", "")
            .add("cut_version", 1)
            .add("publish_video_strategy_type", 2)
        val request = requestBuilder(
            url = "$WEB_HOST/aweme/v1/web/aweme/favorite/?" + params.sign(signer),
            referer = "$WEB_HOST/user/$authorSecUid?from_tab_name=main&showTab=favorite",
        ).get().build()
        val response = json.decodeFromString<VideoListResponse>(
            executeText(request, emptyMessage = "博主未公开喜欢列表"),
        )
        if (response.status_code != 0) {
            throw ApiException(
                response.status_msg ?: "博主喜欢列表接口返回 ${response.status_code}",
            )
        }
        VideoPage(
            videos = response.aweme_list.orEmpty().mapNotNull(::mapVideo),
            cursor = response.max_cursor.takeIf { it > 0L } ?: response.cursor,
            hasMore = response.has_more != 0,
        )
    }

    suspend fun loadAuthorCollections(
        authorSecUid: String,
        cursor: Long = 0,
        count: Int = 20,
    ): CollectionPage = withContext(Dispatchers.IO) {
        if (authorSecUid.isBlank()) throw ApiException("作者信息不完整")
        ensureTtwid()
        val params = commonWebParams()
            .add("sec_user_id", authorSecUid)
            .add("cursor", cursor.coerceAtLeast(0))
            .add("count", count.coerceIn(1, 20))
            .add("req_from", "channel_pc_web")
        val request = requestBuilder(
            url = "$WEB_HOST/aweme/v1/web/mix/list/?" + params.sign(signer),
            referer = "$WEB_HOST/user/$authorSecUid?from_tab_name=main&showTab=collection",
        ).get().build()
        val response = json.decodeFromString<MixListResponse>(executeText(request))
        if (response.status_code != 0) {
            throw ApiException(
                response.status_msg ?: "博主合集列表接口返回 ${response.status_code}",
            )
        }
        val data = response.data
        val items = response.mix_infos.orEmpty() + data?.mix_infos.orEmpty()
        CollectionPage(
            collections = items.mapNotNull(::mapCollection),
            cursor = data?.max_cursor?.takeIf { it > 0L }
                ?: data?.cursor?.takeIf { it > 0L }
                ?: response.max_cursor.takeIf { it > 0L }
                ?: response.cursor,
            hasMore = (data?.has_more ?: response.has_more) != 0,
        )
    }

    suspend fun loadCollectionVideos(
        mixId: String,
        cursor: Long = 0,
        count: Int = 20,
    ): VideoPage = withContext(Dispatchers.IO) {
        if (mixId.isBlank()) throw ApiException("合集信息不完整")
        ensureTtwid()
        val params = commonWebParams()
            .add("mix_id", mixId)
            .add("cursor", cursor.coerceAtLeast(0))
            .add("count", count.coerceIn(1, 20))
        val request = requestBuilder(
            url = "$WEB_HOST/aweme/v1/web/mix/aweme/?" + params.sign(signer),
            referer = "$WEB_HOST/collection/$mixId",
        ).get().build()
        val response = json.decodeFromString<VideoListResponse>(executeText(request))
        if (response.status_code != 0) {
            throw ApiException(
                response.status_msg ?: "合集视频接口返回 ${response.status_code}",
            )
        }
        VideoPage(
            videos = response.aweme_list.orEmpty().mapNotNull(::mapVideo),
            cursor = response.max_cursor.takeIf { it > 0L } ?: response.cursor,
            hasMore = response.has_more != 0,
        )
    }

    suspend fun searchVideos(
        keyword: String,
        cursor: Long = 0,
        searchId: String = "",
        backtrace: String = "",
        count: Int = 20,
    ): SearchPage = withContext(Dispatchers.IO) {
        val queryText = keyword.trim()
        if (queryText.isBlank()) throw ApiException("请输入搜索关键词")
        val session = SessionCookie.loginSessionFingerprint(sessionStore.cookieHeader().orEmpty())
        val query = SearchRequests.Query(queryText, cursor.coerceAtLeast(0), count.coerceIn(1, 20),
            searchId, backtrace, session)
        val page = searchRequests.load(query, prepare = { prepareSearchSession(session) }) { fallback ->
            querySearchEndpoint(query, fallback)
        }
        if (SessionCookie.loginSessionFingerprint(sessionStore.cookieHeader().orEmpty()) != session) {
            throw ApiException("登录状态已变化，请重新搜索")
        }
        page
    }

    private class SearchSession(val fingerprint: String) {
        var bootstrapAfterMs = 0L
        var lastBootstrapMs: Long? = null
    }

    internal suspend fun prepareSearchInBackground() = withContext(Dispatchers.IO) {
        searchRequests.prepare {
            val session = SessionCookie.loginSessionFingerprint(sessionStore.cookieHeader().orEmpty())
            prepareSearchSession(session)
        }
    }

    private suspend fun prepareSearchSession(fingerprint: String) {
        val storedCookies = sessionStore.cookieHeader().orEmpty()
        if (SessionCookie.loginSessionFingerprint(storedCookies) != fingerprint) {
            return
        }
        val session = searchSession?.takeIf { it.fingerprint == fingerprint }
            ?: SearchSession(fingerprint).also { searchSession = it }
        val now = SystemClock.elapsedRealtime()
        if (now < session.bootstrapAfterMs) return
        session.bootstrapAfterMs = now + SEARCH_BOOTSTRAP_RETRY_MS
        val cookies = searchCookies(storedCookies)
        val lastBootstrap = session.lastBootstrapMs
        if (lastBootstrap == null || now - lastBootstrap >= SEARCH_BOOTSTRAP_MAX_AGE_MS ||
            cookies["__ac_nonce"].isNullOrBlank() || cookies["msToken"].isNullOrBlank()
        ) {
            val request = searchRequestBuilder("$WEB_HOST/")
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Cookie", mergedCookie(identityStore.ttwid(), cookies))
                .build()
            val response = searchBootstrapRequest(request, readBody = false)?.response
            Log.i("LanternSearch", "bootstrap status=${response?.code}")
            if (response?.isSuccessful == true &&
                SessionCookie.loginSessionFingerprint(sessionStore.cookieHeader().orEmpty()) == fingerprint
            ) {
                persistResponseCookies(response, searchSession = fingerprint)
                session.lastBootstrapMs = SystemClock.elapsedRealtime()
            }
        }

        val registeredAt = identityStore.searchTtwidRegisteredAt()
        val age = System.currentTimeMillis() - registeredAt
        if (identityStore.searchTtwid().isNullOrBlank() || age !in 0L until SEARCH_TTWID_MAX_AGE_MS) {
            registerSearchTtwid()
        }
        if (identityStore.searchWebId().isNullOrBlank()) {
            fetchSearchWebId()
        }
    }

    private suspend fun registerSearchTtwid() {
        val request = searchRequestBuilder("$SEARCH_TTWID_HOST/ttwid/union/register/")
            .post(
                """{"aid":10006,"service":"sso.douyin.com","needFid":false,"union":true,"unionHost":"$SEARCH_TTWID_HOST","migrate_info":null,"fid":""}"""
                    .toRequestBody(JSON_MEDIA_TYPE),
            ).build()
        val registration = searchBootstrapRequest(request) ?: return
        val redirect = registration.response.header("Location") ?: searchJsonString(registration.body, "redirect_url")
        val redirectUrl = redirect?.toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty() &&
                (it.host == "ttwid.bytedance.com" || it.host == "douyin.com" || it.host.endsWith(".douyin.com"))
        }
        val finalResponse = redirectUrl?.let { searchBootstrapRequest(searchRequestBuilder(it.toString()).build()) }
        val ttwid = listOfNotNull(finalResponse?.response, registration.response).firstNotNullOfOrNull { response ->
            response.headers.values("Set-Cookie").firstNotNullOfOrNull { parseCookieValue(it, "ttwid") }
        }
        Log.i("LanternSearch", "ttwid status=${registration.response.code} registered=${ttwid != null}")
        if (ttwid != null) identityStore.saveSearchTtwid(ttwid, System.currentTimeMillis())
    }

    private suspend fun fetchSearchWebId() {
        val body = buildJsonObject {
            put("app_id", 6383)
            put("url", "$WEB_HOST/")
            put("user_agent", USER_AGENT)
            put("referer", "")
            put("user_unique_id", "")
        }
        val request = searchRequestBuilder("https://mcs.zijieapi.com/webid")
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val result = searchBootstrapRequest(request) ?: return
        val webId = searchJsonString(result.body, "web_id")?.takeIf(SEARCH_WEB_ID::matches)
        Log.i("LanternSearch", "webid status=${result.response.code} registered=${webId != null}")
        if (result.response.isSuccessful && webId != null) identityStore.saveSearchWebId(webId)
    }

    private suspend fun searchBootstrapRequest(request: Request, readBody: Boolean = true): FeedHttpResponse? =
        try {
            val call = searchClient.newCall(request)
            call.timeout().timeout(SEARCH_BOOTSTRAP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            call.awaitFeedResponse(readBody)
        } catch (_: IOException) {
            null
        }

    private fun searchJsonString(body: String, name: String): String? =
        runCatching { (json.decodeFromString<Map<String, JsonElement>>(body)[name] as? JsonPrimitive)?.contentOrNull }
            .getOrNull()

    private fun searchRequestBuilder(url: String): Request.Builder = Request.Builder()
        .url(url)
        .header("User-Agent", USER_AGENT)
        .header("Accept", "application/json, text/plain, */*")
        .header("Accept-Language", "zh-CN,zh;q=0.9")
        .header("Accept-Encoding", "identity")

    private fun searchCookies(storedCookies: String): LinkedHashMap<String, String> =
        linkedMapOf<String, String>().apply {
            if (storedCookies.isBlank()) {
                parseCookieHeader(freshCookieHeader())
                    .filter { (name, _) -> name in SEARCH_ANONYMOUS_COOKIES }
                    .forEach { (name, value) -> put(name, value) }
            } else {
                parseCookieHeader(storedCookies).forEach { (name, value) -> put(name, value) }
            }
            identityStore.searchTtwid()?.let { putIfAbsent("ttwid", it) }
        }

    private fun searchWebParams(uifid: String): SignedParams = SignedParams().apply {
        add("device_platform", "webapp")
        add("aid", 6383)
        add("channel", "channel_pc_web")
        add("pc_client_type", 1)
        add("version_code", "190500")
        add("version_name", "19.5.0")
        add("cookie_enabled", "true")
        add("screen_width", 1536)
        add("screen_height", 864)
        add("browser_language", "zh-CN")
        add("browser_platform", "Win32")
        add("browser_name", "Chrome")
        add("browser_version", "131.0.0.0")
        add("browser_online", "true")
        add("engine_name", "Blink")
        add("engine_version", "131.0.0.0")
        add("os_name", "Windows")
        add("os_version", "10")
        add("cpu_core_num", 16)
        add("device_memory", 8)
        add("platform", "PC")
        add("downlink", 10)
        add("effective_type", "4g")
        add("round_trip_time", 50)
        identityStore.searchWebId()?.let { add("webid", it) }
        add("uifid", uifid)
    }

    private fun Response.searchMsToken(): String? = header("X-Ms-Token")
        ?.takeIf { it.isNotBlank() && it.none { char -> char.isWhitespace() || char == ';' } }

    private suspend fun querySearchEndpoint(
        query: SearchRequests.Query,
        fallback: Boolean,
    ): SearchPage {
        val storedCookies = sessionStore.cookieHeader().orEmpty()
        val session = SessionCookie.loginSessionFingerprint(storedCookies)
        if (session != query.session) throw ApiException("登录状态已变化，请重新搜索")
        val cookies = searchCookies(storedCookies)
        val uifid = cookies["UIFID"] ?: cookies["UIFID_TEMP"] ?: identityStore.uifid
        val params = searchWebParams(uifid)
            .add("search_channel", "aweme_video_web")
            .add("enable_history", 1)
            .add("keyword", query.keyword)
            .add("search_source", "tab_search")
            .add("query_correct_type", 1)
            .add("is_filter_search", 0)
            .add("from_group_id", "")
            .add("offset", query.offset)
            .add("count", query.count)
            .add("need_filter_settings", 0)
            .add("list_type", "single")
            .add("disable_rs", 0)
        if (query.searchId.isNotBlank()) params.add("search_id", query.searchId)
        if (query.backtrace.isNotBlank()) params.add("backtrace", query.backtrace)
        params.add("msToken", cookies["msToken"] ?: identityStore.msToken)
        val path = if (fallback) "/aweme/v1/web/search/item/" else "/aweme/v1/web/general/search/single/"
        val referer = if (fallback) {
            "$WEB_HOST/search".toHttpUrl().newBuilder().addPathSegment(query.keyword)
                .addQueryParameter("type", "video").build().toString()
        } else "$WEB_HOST/search"
        val request = searchRequestBuilder("$WEB_HOST$path?" + params.sign(signer))
            .header("Referer", referer)
            .header("Origin", WEB_HOST)
            .header("x-tt-argus", "1")
            .header("uifid", uifid)
            .header("Cookie", mergedCookie(identityStore.ttwid(), cookies))
            .build()
        val (httpResponse, body) = try {
            searchClient.newCall(request).awaitFeedResponse()
        } catch (_: IOException) {
            throw ApiException("网络连接失败，请检查网络后重试")
        }
        val response = runCatching { json.decodeFromString<SearchResponse>(body) }.getOrNull()
        if (response?.search_nil_info?.search_nil_type == "verify_check") {
            Log.i("LanternSearch", "verify_check status=${httpResponse.code}")
            return SearchRequests.verificationRequired(query.offset)
        }
        validateTextResponse(httpResponse, body, searchSession = session)
        if (response == null) throw ApiException("搜索响应格式异常，请稍后重试")
        if (response.status_code != 0) {
            throw ApiException(
                response.status_msg ?: "搜索接口返回 ${response.status_code}",
            )
        }
        val nextPage = response.business_config?.next_page
        val nextCursor = nextPage?.cursor?.takeIf { it > 0L }
            ?: nextPage?.offset?.takeIf { it > 0L }
            ?: response.cursor
        val hasMore = (response.business_config?.has_more ?: response.has_more) != 0
        return SearchPage(
            videos = ((response.data.orEmpty() + response.search_item_list.orEmpty())
                .mapNotNull(SearchItemDto::aweme_info) + response.aweme_list.orEmpty())
                .mapNotNull(::mapVideo)
                .distinctBy(ShortVideo::id),
            cursor = if (hasMore && nextCursor <= query.offset) query.offset + query.count else nextCursor,
            hasMore = hasMore,
            searchId = nextPage?.search_id?.takeIf(String::isNotBlank)
                ?: response.log_pb?.impr_id?.takeIf(String::isNotBlank)
                ?: response.extra?.logid?.takeIf(String::isNotBlank)
                ?: query.searchId,
            backtrace = nextPage?.backtrace?.takeIf(String::isNotBlank) ?: query.backtrace,
            fallbackAllowed = response.search_nil_info?.search_nil_type.isNullOrBlank(),
        )
    }

    suspend fun loadSelfProfile(): UserProfile = withContext(Dispatchers.IO) {
        ensureTtwid()
        val params = commonWebParams()
            .add("publish_video_strategy_type", 2)
            .add("personal_center_strategy", 1)
        val request = requestBuilder(
            url = "$WEB_HOST/aweme/v1/web/user/profile/self/?" + params.sign(signer),
            referer = "$WEB_HOST/user/self",
        ).get().build()
        val response = json.decodeFromString<UserProfileResponse>(
            executeText(request, checkSession = true),
        )
        if (isSelfProfileSessionExpired(response.status_code, response.status_msg)) {
            throw DouyinSessionExpiredException()
        }
        if (response.status_code != 0) {
            throw ApiException(response.status_msg ?: "账号资料接口返回 ${response.status_code}")
        }
        response.user?.let(::mapUserProfile)
            ?.also { profile ->
                cacheSelfUid(
                    uid = profile.uid,
                    sessionFingerprint = SessionCookie.loginSessionFingerprint(
                        sessionStore.cookieHeader().orEmpty(),
                    ),
                )
            }
            ?: throw ApiException("账号资料暂时不可用")
    }

    private suspend fun selfUidForWrite(): String {
        val sessionFingerprint = SessionCookie.loginSessionFingerprint(
            sessionStore.cookieHeader().orEmpty(),
        )
        cachedSelfUid
            ?.takeIf {
                it.isNotBlank() &&
                    cachedSelfUidSessionFingerprint == sessionFingerprint
            }
            ?.let { return it }
        return selfUidMutex.withLock {
            cachedSelfUid
                ?.takeIf {
                    it.isNotBlank() &&
                        cachedSelfUidSessionFingerprint == sessionFingerprint
                }
                ?.let { return@withLock it }
            val uid = loadSelfProfile().uid.trim()
            if (uid.isBlank()) {
                throw ApiException("无法获取当前账号标识，播放进度暂未写回")
            }
            uid
        }
    }

    private fun cacheSelfUid(
        uid: String,
        sessionFingerprint: String,
    ) {
        if (uid.isBlank() || sessionFingerprint.isBlank()) return
        cachedSelfUid = uid
        cachedSelfUidSessionFingerprint = sessionFingerprint
    }

    suspend fun loadAuthorProfile(authorSecUid: String): UserProfile =
        withContext(Dispatchers.IO) {
            if (authorSecUid.isBlank()) throw ApiException("作者信息不完整")
            ensureTtwid()
            val params = commonWebParams()
                .add("sec_user_id", authorSecUid)
                .add("publish_video_strategy_type", 2)
                .add("personal_center_strategy", 1)
            val request = requestBuilder(
                url = "$WEB_HOST/aweme/v1/web/user/profile/other/?" + params.sign(signer),
                referer = "$WEB_HOST/user/$authorSecUid",
            ).get().build()
            val response = json.decodeFromString<UserProfileResponse>(executeText(request))
            if (response.status_code != 0) {
                throw ApiException(
                    response.status_msg ?: "博主资料接口返回 ${response.status_code}",
                )
            }
            response.user?.let(::mapUserProfile)
                ?: throw ApiException("博主资料暂时不可用")
        }

    suspend fun loadLiveRooms(): List<LiveRoom> = loadLiveRoomsPage(0).rooms

    suspend fun loadLiveRoomsPage(offset: Long = 0): LiveRoomPage {
        return loadLiveRoomsPage(offset, publicOnly = false)
    }

    internal suspend fun loadPublicLiveRooms(): List<LiveRoom> = loadLiveRoomsPage(0, publicOnly = true).rooms

    private suspend fun loadLiveRoomsPage(offset: Long, publicOnly: Boolean): LiveRoomPage {
        val requestedOffset = offset.coerceAtLeast(0)
        val count = if (requestedOffset == 0L) 12 else 50
        return loadFeed("live", requestedOffset, publicOnly = publicOnly, buildRequest = { cookies ->
            val params = commonLiveParams()
                .add("request_tag_from", "web")
                .add("need_map", 1)
                .add("liveid", 1)
                .add("is_draw", 1)
                .add("inner_from_drawer", 0)
                .add("custom_count", count)
                .add("count", count)
                .add("offset", requestedOffset)
                .add("action", "load_more")
                .add("action_type", "loadmore")
                .add("enter_source", "web_homepage_hot_web_live_card")
                .add("source_key", "web_homepage_hot_web_live_card")
                .add("is_ssr", "true")
                .add("maxtime", 0)
            requestBuilder(
                url = "$LIVE_HOST/webcast/feed/?${params.sign(signer)}",
                referer = "$LIVE_HOST/",
                cookies = cookies,
            ).get().build()
        }) { body ->
            val response = json.decodeFromString<LiveFeedResponse>(body)
            if (response.status_code != 0) {
                throw ApiException("直播列表接口返回 ${response.status_code}")
            }
            val rooms = response.data.mapNotNull { it.data }.mapNotNull(::mapLiveRoom).distinctBy { it.id }
            LiveRoomPage(rooms, requestedOffset + response.data.size, response.data.isNotEmpty())
        }
    }

    suspend fun resolveLiveRoom(room: LiveRoom): LivePlayback = withContext(Dispatchers.IO) {
        val ttwid = ensureTtwid() ?: throw ApiException("无法初始化直播会话")
        val params = commonWebParams()
            .add("app_name", "douyin_web")
            .add("live_id", "1")
            .add("device_platform", "web")
            .add("language", "zh-CN")
            .add("enter_from", "link_share")
            .add("web_rid", room.webRid)
            .add("room_id_str", room.id)
            .add("enter_source", "")
        val request = requestBuilder(
            url = "$LIVE_HOST/webcast/room/web/enter/?${params.sign(signer)}",
            referer = "$LIVE_HOST/${room.webRid}",
            cookieOverride = mergedCookie(ttwid),
        ).get().build()
        val response = json.decodeFromString<LiveEnterResponse>(executeText(request))
        if (response.status_code != 0) {
            throw ApiException("直播取流接口返回 ${response.status_code}")
        }
        val resolved = response.data?.data?.firstOrNull()
            ?: throw ApiException("直播间当前不可用")
        if (resolved.id_str != room.id) throw ApiException("直播间信息不匹配")
        val streamUrl = resolveStreamUrl(resolved.stream_url)
            ?: throw ApiException("直播间没有可用的 HLS 地址")
        LivePlayback(
            roomId = room.id,
            streamUrl = streamUrl,
            title = resolved.title.ifBlank { room.title },
            ownerName = resolved.owner?.nickname.orEmpty().ifBlank { room.ownerName },
        )
    }

    internal suspend fun resolveLivePage(room: LiveRoom): LivePlayback {
        require(room.webRid.isNotBlank() && room.webRid.all(Char::isDigit))
        return loadFeed("live_room_page", room.webRid.toLongOrNull() ?: 0L, buildRequest = {
            Request.Builder().url("$LIVE_HOST/${room.webRid}")
                .header("User-Agent", USER_AGENT).get().build()
        }) { body ->
            val url = livePageStream(body, room.id) ?: throw ApiException("直播网页未返回匹配房间的播放地址")
            LivePlayback(room.id, url, room.title, room.ownerName, sourceId = "live_page")
        }
    }

    suspend fun refreshTtwid(): String? {
        identityStore.clearTtwid()
        return ensureTtwid()
    }

    internal suspend fun ttwidForQrLogin(): String? = withTimeoutOrNull(2_000L) {
        ensureTtwid(callTimeoutMs = 2_000L)
    }

    private suspend fun ensureTtwid(callTimeoutMs: Long? = null): String? {
        identityStore.ttwid()?.takeIf { it.isNotBlank() }?.let { return it }
        return ttwidMutex.withLock {
            identityStore.ttwid()?.takeIf { it.isNotBlank() }?.let { return@withLock it }
            val url = "https://ttwid.bytedance.com/ttwid/union/register/" +
                "?aid=6383&service=www.douyin.com"
            val body = """{"aid":6383,"service":"www.douyin.com"}"""
                .toRequestBody("application/json".toMediaType())
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .header("Referer", WEB_HOST)
                .post(body)
                .build()
            runCatching {
                val call = client.newCall(request)
                if (callTimeoutMs != null) call.timeout().timeout(callTimeoutMs, TimeUnit.MILLISECONDS)
                call.execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    response.headers.values("Set-Cookie")
                        .firstNotNullOfOrNull { parseCookieValue(it, "ttwid") }
                        ?.also(identityStore::saveTtwid)
                }
            }.getOrNull()
        }
    }

    private fun commonWebParams(
        cookies: Map<String, String> = cookieEntries(),
        includeWebId: Boolean = true,
    ): SignedParams = SignedParams().apply {
        add("device_platform", "webapp")
        add("aid", 6383)
        add("channel", "channel_pc_web")
        add("pc_client_type", 1)
        add("pc_libra_divert", "Windows")
        add("update_version_code", "170400")
        add("support_h265", 1)
        add("support_dash", 1)
        add("version_code", "170400")
        add("version_name", "17.4.0")
        add("cookie_enabled", "true")
        add("screen_width", 1920)
        add("screen_height", 1080)
        add("browser_language", "zh-CN")
        add("browser_platform", "Win32")
        add("browser_name", "Chrome")
        add("browser_version", "131.0.0.0")
        add("browser_online", "true")
        add("engine_name", "Blink")
        add("engine_version", "131.0.0.0")
        add("os_name", "Windows")
        add("os_version", "10")
        add("cpu_core_num", 8)
        add("device_memory", 8)
        add("platform", "PC")
        add("downlink", 10)
        add("effective_type", "4g")
        add("round_trip_time", 0)
        if (includeWebId) add("webid", identityStore.webId)
        add("uifid", cookies["UIFID"] ?: identityStore.uifid)
        add("verifyFp", identityStore.verifyFp)
        add("fp", identityStore.verifyFp)
        add("msToken", cookies["msToken"] ?: identityStore.msToken)
    }

    private fun commonLiveParams(): SignedParams = SignedParams().apply {
        add("aid", 6383)
        add("app_name", "douyin_web")
        add("live_id", "1")
        add("device_platform", "web")
        add("language", "zh-CN")
        add("enter_from", "link_share")
        add("cookie_enabled", "true")
        add("screen_width", 1920)
        add("screen_height", 1080)
        add("browser_language", "zh-CN")
        add("browser_platform", "Win32")
        add("browser_name", "Chrome")
        add("browser_version", "131.0.0.0")
        add("os_name", "Windows")
        add("os_version", "10")
        add("channel", "channel_pc_web")
        add("webid", identityStore.webId)
        add("uifid", identityStore.uifid)
        add("verifyFp", identityStore.verifyFp)
        add("fp", identityStore.verifyFp)
    }

    private fun requestBuilder(
        url: String,
        referer: String,
        cookieOverride: String? = null,
        fetchSite: String = "same-origin",
        cookies: Map<String, String> = cookieEntries(),
    ): Request.Builder {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .header("Referer", referer)
            .header("uifid", cookies["UIFID"] ?: identityStore.uifid)
            .header("x-tt-argus", "1")
            .header("sec-fetch-site", fetchSite)
            .header("sec-fetch-mode", "cors")
            .header("sec-fetch-dest", "empty")
            .header("sec-ch-ua-mobile", "?0")
            .header("sec-ch-ua-platform", "\"Windows\"")
            .header("priority", "u=1, i")
            .header("pragma", "no-cache")
            .header("cache-control", "no-cache")
        val cookie = cookieOverride ?: mergedCookie(identityStore.ttwid(), cookies)
        if (cookie.isNotBlank()) builder.header("Cookie", cookie)
        return builder
    }

    private suspend fun writeRequestBuilder(
        url: String,
        referer: String,
        fetchSite: String = "same-origin",
    ): Request.Builder = requestBuilder(
        url = url,
        referer = referer,
        fetchSite = fetchSite,
    ).also { builder ->
        val token = csrfToken()
            ?: throw ApiException("安全校验初始化失败，请稍后重试")
        builder.header("x-secsdk-csrf-token", token)
    }

    private fun invalidateCsrfToken() {
        cachedCsrfToken = null
        cachedCsrfSessionFingerprint = null
        csrfTokenExpiresAtMs = 0L
    }

    private suspend fun csrfToken(): String? {
        val now = System.currentTimeMillis()
        val sessionFingerprint = SessionCookie.loginSessionFingerprint(
            sessionStore.cookieHeader().orEmpty(),
        )
        cachedCsrfToken
            ?.takeIf {
                it.isNotBlank() &&
                    csrfTokenExpiresAtMs > now &&
                    cachedCsrfSessionFingerprint == sessionFingerprint
            }
            ?.let { return it }
        return csrfMutex.withLock {
            cachedCsrfToken
                ?.takeIf {
                    it.isNotBlank() &&
                        csrfTokenExpiresAtMs > now &&
                        cachedCsrfSessionFingerprint == sessionFingerprint
                }
                ?.let { return@withLock it }
            runCatching {
                val request = requestBuilder(
                    url = "$WEB_HOST/service/2/abtest_config/",
                    referer = WEB_HOST,
                )
                    .header("x-secsdk-csrf-request", "1")
                    .header("x-secsdk-csrf-version", "1.2.22")
                    .head()
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    persistResponseCookies(response)
                    response.header("x-ware-csrf-token")
                        ?.split(',')
                        ?.getOrNull(1)
                        ?.trim()
                        ?.takeIf { it.isNotBlank() }
                }
            }.getOrNull()?.also { token ->
                cachedCsrfToken = token
                cachedCsrfSessionFingerprint = sessionFingerprint
                csrfTokenExpiresAtMs = now + CSRF_TOKEN_TTL_MS
            }
        }
    }

    private fun mergedCookie(ttwid: String?, cookies: Map<String, String> = cookieEntries()): String {
        val entries = LinkedHashMap(cookies)
        if (!ttwid.isNullOrBlank() && "ttwid" !in entries) entries["ttwid"] = ttwid
        if ("UIFID_TEMP" !in entries && "UIFID" !in entries) {
            entries["UIFID_TEMP"] = identityStore.uifid
        }
        if ("s_v_web_id" !in entries) {
            entries["s_v_web_id"] = identityStore.verifyFp
        }
        if ("msToken" !in entries) {
            entries["msToken"] = identityStore.msToken
        }
        return entries.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun cookieEntries(storedCookies: String = sessionStore.cookieHeader().orEmpty()): LinkedHashMap<String, String> {
        val entries = linkedMapOf<String, String>()
        parseCookieHeader(
            SessionCookie.mergeRuntime(
                storedCookies,
                freshCookieHeader(),
            ).orEmpty(),
        )
            .forEach { (name, value) -> entries[name] = value }
        return entries
    }

    private fun freshCookieHeader(): String =
        runCatching {
            CookieManager.getInstance()
                .getCookie(DOUYIN_WEB_COOKIE_URL)
                .orEmpty()
        }.getOrDefault("")

    private suspend fun <T> loadFeed(
        name: String,
        position: Number,
        publicOnly: Boolean = false,
        buildRequest: (Map<String, String>) -> Request,
        parse: (String) -> T,
    ): T = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val timing = FeedHttpTiming()
        val request = buildRequest(if (publicOnly) emptyMap() else cookieEntries()).newBuilder()
            .tag(FeedHttpTiming::class.java, timing)
            .build()
        val prepared = System.nanoTime()
        val call = client.newCall(request)
        call.timeout().timeout(30, TimeUnit.SECONDS)
        try {
            val (response, body, bodyReadMs) = call.awaitFeedResponse()
            val received = System.nanoTime()
            ensureActive()
            validateTextResponse(response, body)
            val cookiesSaved = System.nanoTime()
            val result = parse(body)
            val finished = System.nanoTime()
            Log.i("LanternHttpTiming", "$name position=$position " +
                "prepareMs=${(prepared - started) / 1_000_000} ${timing.summary()} " +
                "httpMs=${(received - prepared) / 1_000_000} " +
                "bodyMs=$bodyReadMs " +
                "cookiesMs=${(cookiesSaved - received) / 1_000_000} " +
                "parseMs=${(finished - cookiesSaved) / 1_000_000} protocol=${response.protocol}")
            result
        } catch (cancelled: CancellationException) {
            Log.i("LanternHttpTiming", "$name position=$position cancelledMs=${(System.nanoTime() - started) / 1_000_000}")
            throw cancelled
        } catch (error: IOException) {
            Log.i("LanternHttpTiming", "$name position=$position failedMs=${(System.nanoTime() - started) / 1_000_000}")
            if (error is InterruptedIOException) throw FeedRequestTimeoutException()
            throw ApiException("网络连接失败，请检查网络后重试")
        }
    }

    private fun parseCookieHeader(header: String): List<Pair<String, String>> =
        header.split(';').mapNotNull { part ->
            val value = part.trim()
            val separator = value.indexOf('=')
            if (separator <= 0) return@mapNotNull null
            val name = value.substring(0, separator).trim()
            val cookieValue = value.substring(separator + 1).trim()
            if (name.isBlank() || cookieValue.isBlank()) {
                null
            } else {
                name to cookieValue
            }
        }

    private fun parseCookieValue(setCookie: String, name: String): String? {
        val first = setCookie.substringBefore(';').trim()
        val separator = first.indexOf('=')
        if (separator <= 0 || first.substring(0, separator) != name) return null
        return first.substring(separator + 1).takeIf { it.isNotBlank() }
    }

    private fun executeText(
        request: Request,
        emptyMessage: String = "接口返回为空，请稍后重试",
        allowEmpty: Boolean = false,
        checkSession: Boolean = false,
    ): String {
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                validateTextResponse(response, body, emptyMessage, allowEmpty, checkSession, request.method == "POST")
                return body
            }
        } catch (error: ApiException) {
            throw error
        } catch (error: IOException) {
            // IOException messages can contain the full request URL and signed query parameters.
            throw ApiException("网络连接失败，请检查网络后重试")
        }
    }

    private fun validateTextResponse(
        response: Response,
        body: String,
        emptyMessage: String = "接口返回为空，请稍后重试",
        allowEmpty: Boolean = false,
        checkSession: Boolean = false,
        invalidateCsrfOnError: Boolean = false,
        searchSession: String? = null,
    ) {
        if (!response.isSuccessful) {
            if (checkSession && response.code == 401) throw DouyinSessionExpiredException()
            if (invalidateCsrfOnError && response.code in 400..499) invalidateCsrfToken()
            throw ApiException("网络请求失败：HTTP ${response.code}")
        }
        persistResponseCookies(response, searchSession)
        if (body.isBlank() && !allowEmpty) throw ApiException(emptyMessage)
    }

    private fun persistResponseCookies(response: Response, searchSession: String? = null) {
        val token = searchSession?.let { response.searchMsToken() }
        val rawCookies = response.headers.values("Set-Cookie").filterNot {
            token != null && it.substringBefore('=').trim() == "msToken"
        } + listOfNotNull(token?.let { "msToken=$it; Path=/; Secure" })
        if (rawCookies.isEmpty()) return
        val runtimeCookies = rawCookies.filterNot { header ->
            val name = header.substringBefore('=').trim()
            SessionCookie.isLoginCookie(name)
        }
        if (runtimeCookies.isEmpty()) return
        val cookiePairs = runtimeCookies.mapNotNull { header ->
            val first = header.substringBefore(';').trim()
            val separator = first.indexOf('=')
            if (separator <= 0) return@mapNotNull null
            val name = first.substring(0, separator).trim()
            val value = first.substring(separator + 1).trim()
            if (name.isBlank() || value.isBlank()) null else "$name=$value"
        }
        if (cookiePairs.isEmpty()) return
        val requestCookies = response.request.header("Cookie").orEmpty()
        val requestSession = searchSession ?: SessionCookie.loginSessionFingerprint(requestCookies)
        sessionStore.mergeRuntimeCookieHeader(cookiePairs.joinToString("; "), expectedSession = requestSession)
        if (searchSession != null && (SessionCookie.hasSession(requestCookies) || sessionStore.hasSession())) return
        val cookieManager = CookieManager.getInstance()
        runtimeCookies.forEach { header ->
            cookieManager.setCookie(DOUYIN_WEB_COOKIE_URL, header)
        }
        cookieManager.flush()
    }

    private fun mapVideo(dto: AwemeDto): ShortVideo? {
        if (dto.aweme_id.isBlank()) return null
        val defaultUrls = dto.video?.play_addr?.url_list.orEmpty().sortedBy { url ->
            if (forceHttps(url).startsWith("$WEB_HOST/aweme/v1/play/")) 0 else 1
        }
        val playUrls = (dto.video?.play_addr_h264?.url_list.orEmpty() + defaultUrls)
            .map(::forceHttps)
            .filter { it.startsWith("https://") }
            .distinct()
        if (playUrls.isEmpty()) return null
        return ShortVideo(
            id = dto.aweme_id,
            description = dto.desc.trim(),
            authorName = dto.author?.nickname.orEmpty().trim(),
            authorSecUid = dto.author?.sec_uid.orEmpty().trim(),
            authorAvatarUrl = dto.author?.avatar_thumb?.url_list?.firstOrNull()?.let(::forceHttps),
            playUrls = playUrls,
            coverUrl = dto.video?.cover?.url_list?.firstOrNull()?.let(::forceHttps),
            videoWidth = dto.video?.width ?: 0,
            videoHeight = dto.video?.height ?: 0,
            durationMs = dto.video?.duration ?: 0,
            likeCount = dto.statistics?.digg_count ?: 0,
            commentCount = dto.statistics?.comment_count ?: 0,
            authorUid = dto.author?.uid.orEmpty().trim(),
            authorFollowStatus = dto.author?.follow_status ?: 0,
            remoteProgressMs = remotePlaybackProgressMs(dto),
        )
    }

    private fun remotePlaybackProgressMs(dto: AwemeDto): Long {
        val durationMs = dto.video?.duration?.coerceAtLeast(0L) ?: 0L
        val candidates = buildList {
            dto.play_progress?.play_progress
                ?.takeIf { it > 0L }
                ?.let(::add)
            dto.history_info?.watched_duration
                ?.takeIf { it > 0L }
                ?.let(::add)
            parseProgressRate(dto.history_info?.play_progress)
                ?.takeIf { it in 0.0..1.0 }
                ?.times(durationMs)
                ?.toLong()
                ?.takeIf { it > 0L }
                ?.let(::add)
            parseProgressRate(dto.history_progress_rate)
                ?.takeIf { it in 0.0..1.0 }
                ?.times(durationMs)
                ?.toLong()
                ?.takeIf { it > 0L }
                ?.let(::add)
        }
        val progress = candidates.maxOrNull() ?: 0L
        return if (durationMs > 0L) {
            progress.coerceIn(0L, durationMs)
        } else {
            progress.coerceAtLeast(0L)
        }
    }

    private fun mapCollection(dto: MixInfoDto): VideoCollection? {
        val mixId = dto.mix_id.trim()
        if (mixId.isBlank()) return null
        val stats = dto.statis ?: dto.stats ?: dto.statistics
        val cover = dto.cover_url ?: dto.cover
        return VideoCollection(
            id = mixId,
            name = listOf(dto.mix_name, dto.name, dto.title)
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                ?: "未命名合集",
            description = listOf(dto.desc, dto.mix_desc)
                .firstOrNull { it.isNotBlank() }
                .orEmpty()
                .trim(),
            coverUrl = cover?.url_list?.firstOrNull()?.let(::forceHttps),
            videoCount = stats?.updated_to_episode?.takeIf { it > 0 }
                ?: dto.aweme_count.takeIf { it > 0 }
                ?: dto.video_count.takeIf { it > 0 }
                ?: stats?.total?.takeIf { it > 0 }
                ?: 0,
            playCount = stats?.play_vv?.takeIf { it > 0L }
                ?: stats?.play_count
                ?: 0L,
        )
    }

    private fun mapUserProfile(dto: UserProfileDto): UserProfile = UserProfile(
        nickname = dto.nickname.trim().ifBlank { "抖音用户" },
        uniqueId = dto.unique_id.trim().ifBlank { dto.short_id.trim() },
        secUid = dto.sec_uid.trim(),
        avatarUrl = dto.avatar_thumb?.url_list?.firstOrNull()?.let(::forceHttps),
        followerCount = dto.follower_count,
        followingCount = dto.following_count,
        totalFavorited = dto.total_favorited,
        likingCount = dto.favoriting_count,
        signature = dto.signature.trim(),
        uid = dto.uid.trim(),
        followStatus = dto.follow_status,
        awemeCount = dto.aweme_count,
    )

    private fun mapComment(dto: CommentDto): ShortComment? {
        val text = dto.text.trim()
        if (dto.cid.isBlank() || text.isBlank()) return null
        return ShortComment(
            id = dto.cid,
            text = text,
            nickname = dto.user?.nickname.orEmpty().trim().ifBlank { "抖音用户" },
            avatarUrl = dto.user?.avatar_thumb?.url_list?.firstOrNull()?.let(::forceHttps),
            likeCount = dto.digg_count,
            replyCount = dto.reply_comment_total,
            ipLabel = dto.ip_label.trim(),
        )
    }

    private fun mapDanmaku(dto: DanmakuDto): DanmakuMessage? {
        val text = dto.text.trim()
        if (text.isBlank()) return null
        return DanmakuMessage(
            id = dto.danmaku_id.ifBlank { "${dto.offset_time}-$text" },
            text = text,
            offsetMs = dto.offset_time.coerceAtLeast(0),
        )
    }

    private fun mapLiveRoom(dto: LiveRoomDto): LiveRoom? {
        val webRid = dto.owner?.web_rid.orEmpty()
        val feedStreamUrl = resolveStreamUrl(dto.stream_url)
        if (dto.id_str.isBlank() || (webRid.isBlank() && feedStreamUrl == null)) return null
        val viewer = when {
            dto.room_view_stats?.is_hidden == false &&
                dto.room_view_stats.display_short.isNotBlank() ->
                dto.room_view_stats.display_short
            dto.stats?.user_count_str?.isNotBlank() == true -> dto.stats.user_count_str
            else -> dto.stats?.total_user_str.orEmpty()
        }
        return LiveRoom(
            id = dto.id_str,
            webRid = webRid,
            title = dto.title.trim().ifBlank { "抖音直播" },
            ownerName = dto.owner?.nickname.orEmpty().trim(),
            ownerAvatarUrl = dto.owner?.avatar?.firstOrNull()?.let(::forceHttps),
            coverUrl = dto.cover?.url_list?.firstOrNull()?.let(::forceHttps),
            viewerText = viewer,
            feedStreamUrl = feedStreamUrl,
        )
    }

    private fun resolveStreamUrl(stream: LiveStreamDto?): String? {
        if (stream == null) return null
        val hls = stream.hls_pull_url_map.values.firstOrNull { it.isNotBlank() }
            ?: stream.hls_pull_url.takeIf { it.isNotBlank() }
            ?: stream.flv_pull_url.values.firstOrNull { it.isNotBlank() }
        return hls?.let(::forceHttps)?.takeIf { it.startsWith("https://") }
    }

    private fun forceHttps(url: String): String = when {
        url.startsWith("http://") -> "https://" + url.removePrefix("http://")
        else -> url
    }

    companion object {
        private const val SEARCH_BOOTSTRAP_MAX_AGE_MS = 30 * 60_000L
        private const val SEARCH_BOOTSTRAP_RETRY_MS = 60_000L
        private const val SEARCH_BOOTSTRAP_TIMEOUT_MS = 8_000L
        private const val SEARCH_TTWID_MAX_AGE_MS = 12 * 60 * 60_000L
        private const val SEARCH_TTWID_HOST = "https://ttwid.bytedance.com"
        private val SEARCH_WEB_ID = Regex("[0-9]{6,25}")
        private val SEARCH_ANONYMOUS_COOKIES = setOf(
            "__ac_nonce", "ttwid", "UIFID", "UIFID_TEMP", "s_v_web_id", "msToken",
        )
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        private const val DANMAKU_MAX_PAGES = 200
        private const val DANMAKU_LIST_PAGE_SIZE = 200
        private const val DANMAKU_PAGE_DELAY_MS = 80L
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val WEB_HOST = "https://www.douyin.com"
        private const val WRITE_HOST = "https://www-hj.douyin.com"
        private const val DOUYIN_WEB_COOKIE_URL = "https://www.douyin.com"
        private const val IES_HOST = "https://www.iesdouyin.com"
        private const val LIVE_HOST = "https://live.douyin.com"
        private val WEB_SEARCH_PARAMS = mapOf(
            "device_platform" to "webapp",
            "aid" to "6383",
            "channel" to "channel_pc_web",
        )
        private val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()
        private const val CSRF_TOKEN_TTL_MS = 5 * 60_000L
    }
}

internal fun JsonElement?.asHasMore(): Boolean {
    val primitive = this as? JsonPrimitive ?: return false
    if (primitive.isString) {
        return primitive.content == "1" ||
            primitive.content.equals("true", ignoreCase = true)
    }
    return primitive.booleanOrNull == true || primitive.intOrNull == 1
}

/** An empty, malformed or incomplete response cannot confirm an account write. */
internal fun progressWriteStatus(json: Json, response: String): Int? = runCatching {
    val obj = json.parseToJsonElement(response) as? kotlinx.serialization.json.JsonObject
    (obj?.get("status_code") as? JsonPrimitive)?.intOrNull
}.getOrNull()

internal fun accountUidParam(uid: String): String =
    MessageDigest.getInstance("MD5")
        .digest(uid.trim().toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte) }

class ApiException(message: String) : Exception(message)

internal class DouyinSessionExpiredException : Exception("抖音登录已失效")

internal fun isSelfProfileSessionExpired(code: Int, message: String?): Boolean {
    if (code == 8 || code == 401) return true
    if (code == 0 || message == null) return false
    return listOf("未登录", "请先登录", "请重新登录", "登录已过期", "登录状态已失效", "登录状态失效")
        .any(message::contains)
}
