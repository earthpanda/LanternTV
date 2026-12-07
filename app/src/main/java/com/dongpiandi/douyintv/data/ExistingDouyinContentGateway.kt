package com.dongpiandi.douyintv.data

import com.dongpiandi.douyintv.AppContainer
import com.dongpiandi.douyintv.contract.DouyinContentGateway
import com.dongpiandi.douyintv.model.LiveRoom
import com.dongpiandi.douyintv.model.ShortVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Temporary adapter over the reference data layer; the data implementation can replace it. */
class ExistingDouyinContentGateway(
    private val container: AppContainer,
    private val primaryRecommendations: suspend (Int) -> List<ShortVideo> = { container.api.loadShortVideos(it) },
) : DouyinContentGateway {
    private val api get() = container.api
    override fun hasSession() = container.sessionStore.hasSession()
    override suspend fun recommendations(page: Int) = if (hasSession()) {
        primaryRecommendations(page)
    } else {
        firstUsableSource(
            listOf({ primaryRecommendations(page) }, { api.loadTabShortVideos(page) }),
        ) { it.isNotEmpty() || page > 1 }
    }
    override suspend fun search(keyword: String, cursor: Long, searchId: String, backtrace: String) = api.searchVideos(keyword, cursor, searchId, backtrace)
    override suspend fun selfProfile() = api.loadSelfProfile()
    override suspend fun authorProfile(authorSecUid: String) = api.loadAuthorProfile(authorSecUid)
    override suspend fun authorVideos(authorSecUid: String, cursor: Long) = api.loadAuthorVideos(authorSecUid, cursor)
    override suspend fun authorLikedVideos(authorSecUid: String, cursor: Long) = api.loadAuthorLikedVideos(authorSecUid, cursor)
    override suspend fun selfLikedVideos(accountSecUid: String, cursor: Long) = api.loadSelfLikedVideos(accountSecUid, cursor)
    override suspend fun authorCollections(authorSecUid: String, cursor: Long) = api.loadAuthorCollections(authorSecUid, cursor)
    override suspend fun collectionVideos(collectionId: String, cursor: Long) = api.loadCollectionVideos(collectionId, cursor)
    override suspend fun favorites(cursor: Long) = api.loadFavoriteVideos(cursor)
    override suspend fun watchLater(cursor: Long) = api.loadWatchLaterVideos(cursor)
    override suspend fun history(cursor: Long) = api.loadAccountHistory(cursor)
    override suspend fun comments(videoId: String, cursor: Long) = api.loadComments(videoId, cursor)
    override suspend fun danmaku(videoId: String, durationMs: Long) = api.loadDanmaku(videoId, durationMs)
    override suspend fun liveRooms() = api.loadLiveRooms()
    override suspend fun liveRoomsPage(offset: Long) = api.loadLiveRoomsPage(offset)
    override suspend fun resolveLive(room: LiveRoom) = firstUsableSource(
        listOf({ api.resolveLiveRoom(room) }, { api.resolveLivePage(room) }),
    ) { it.streamUrl.isNotBlank() }
    override suspend fun resolveLiveAfterFailure(room: LiveRoom) = api.resolveLivePage(room)
    override suspend fun setFavorite(videoId: String, favorite: Boolean) = api.setFavorite(videoId, favorite)
    override suspend fun setWatchLater(videoId: String, add: Boolean) = api.setWatchLater(videoId, add)
    override suspend fun setFollow(authorUid: String, authorSecUid: String, follow: Boolean) = api.setFollow(authorUid, authorSecUid, follow)
    override suspend fun writeHistory(videoId: String, authorId: String, previousVideoId: String, previousSeen: Int) = api.writeAccountHistory(videoId, authorId, previousVideoId, previousSeen)
    override suspend fun writeProgress(videoId: String, durationMs: Long, positionMs: Long) = api.writePlaybackProgress(videoId, durationMs, positionMs)
    override suspend fun localProgress(videoId: String) = withContext(Dispatchers.IO) {
        val key = progressKey(videoId, container.sessionStore.cookieHeader())
        container.progressStore.load(listOf(key))[key]
    }
    override suspend fun saveLocalProgress(videoId: String, positionMs: Long, durationMs: Long) = withContext(Dispatchers.IO) {
        if (videoId.isNotBlank()) {
            container.progressStore.save(progressKey(videoId, container.sessionStore.cookieHeader()), positionMs, durationMs)
        }
    }
}

/** A session change starts a separate progress namespace; legacy unscoped records are not imported. */
internal fun progressKey(videoId: String, cookieHeader: String?): String {
    val scope = if (!cookieHeader.isNullOrBlank() && SessionCookie.hasSession(cookieHeader)) {
        SessionCookie.loginSessionFingerprint(cookieHeader)
    } else {
        "guest"
    }
    return "v2:$scope:$videoId"
}
