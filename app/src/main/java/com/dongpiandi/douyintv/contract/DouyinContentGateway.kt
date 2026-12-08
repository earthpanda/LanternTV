package com.dongpiandi.douyintv.contract

import com.dongpiandi.douyintv.model.CollectionPage
import com.dongpiandi.douyintv.model.CommentPage
import com.dongpiandi.douyintv.model.DanmakuMessage
import com.dongpiandi.douyintv.model.LivePlayback
import com.dongpiandi.douyintv.model.LiveRoom
import com.dongpiandi.douyintv.model.LiveRoomPage
import com.dongpiandi.douyintv.model.PlaybackProgress
import com.dongpiandi.douyintv.model.SearchPage
import com.dongpiandi.douyintv.model.ShortVideo
import com.dongpiandi.douyintv.model.UserProfile
import com.dongpiandi.douyintv.model.VideoPage

/** UI-facing data contract. Reads do not mutate account data; writes require an explicit call. */
interface DouyinContentGateway {
    fun hasSession(): Boolean
    suspend fun recommendations(page: Int): List<ShortVideo>
    suspend fun refreshVideoUrls(videoId: String): List<String> = emptyList()
    suspend fun search(keyword: String, cursor: Long = 0, searchId: String = "", backtrace: String = ""): SearchPage
    suspend fun selfProfile(): UserProfile
    suspend fun authorProfile(authorSecUid: String): UserProfile
    suspend fun authorVideos(authorSecUid: String, cursor: Long = 0): VideoPage
    suspend fun authorLikedVideos(authorSecUid: String, cursor: Long = 0): VideoPage =
        throw UnsupportedOperationException("喜欢列表暂不可用")
    suspend fun selfLikedVideos(accountSecUid: String, cursor: Long = 0): VideoPage =
        authorLikedVideos(accountSecUid, cursor)
    suspend fun authorCollections(authorSecUid: String, cursor: Long = 0): CollectionPage
    suspend fun collectionVideos(collectionId: String, cursor: Long = 0): VideoPage
    suspend fun favorites(cursor: Long = 0): VideoPage
    suspend fun watchLater(cursor: Long = 0): VideoPage
    suspend fun history(cursor: Long = 0): VideoPage
    suspend fun comments(videoId: String, cursor: Long = 0): CommentPage
    suspend fun danmaku(videoId: String, durationMs: Long): List<DanmakuMessage>
    suspend fun liveRooms(): List<LiveRoom>
    /** Offset belongs to this listing; unsupported implementations expose one page only. */
    suspend fun liveRoomsPage(offset: Long = 0): LiveRoomPage =
        if (offset == 0L) LiveRoomPage(liveRooms(), 0, false) else LiveRoomPage(emptyList(), offset, false)
    suspend fun resolveLive(room: LiveRoom): LivePlayback
    suspend fun resolveLiveAfterFailure(room: LiveRoom): LivePlayback = resolveLive(room)
    suspend fun resolveLiveAfterFailure(room: LiveRoom, failedSources: Set<String>): LivePlayback =
        resolveLiveAfterFailure(room)
    suspend fun setFavorite(videoId: String, favorite: Boolean)
    suspend fun setWatchLater(videoId: String, add: Boolean)
    suspend fun setFollow(authorUid: String, authorSecUid: String, follow: Boolean): Boolean
    suspend fun writeHistory(videoId: String, authorId: String, previousVideoId: String = "", previousSeen: Int = 0)
    suspend fun writeProgress(videoId: String, durationMs: Long, positionMs: Long)
    suspend fun localProgress(videoId: String): PlaybackProgress?
    suspend fun saveLocalProgress(videoId: String, positionMs: Long, durationMs: Long)
}
