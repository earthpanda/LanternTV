package com.dongpiandi.douyintv

import androidx.lifecycle.ViewModel
import com.dongpiandi.douyintv.contract.DouyinContentGateway
import com.dongpiandi.douyintv.model.LiveRoom
import com.dongpiandi.douyintv.model.ShortVideo

internal class PlaybackDataViewModel(
    private val api: DouyinContentGateway,
    val homeFeed: HomeViewModel?,
    initialItems: List<CardItem>,
    initialIndex: Int,
) : ViewModel() {
    val homeSection = homeFeed?.state?.value?.section
    var items = initialItems
    var index = initialIndex

    suspend fun resumePosition(video: ShortVideo): Long =
        maxOf(api.localProgress(video.id)?.positionMs ?: 0L, video.remoteProgressMs)

    suspend fun resolveLive(room: LiveRoom) = api.resolveLive(room)
    suspend fun comments(videoId: String) = api.comments(videoId)
    suspend fun danmaku(videoId: String, durationMs: Long) = api.danmaku(videoId, durationMs)
    suspend fun saveProgress(videoId: String, positionMs: Long, durationMs: Long) =
        api.saveLocalProgress(videoId, positionMs, durationMs)
}
