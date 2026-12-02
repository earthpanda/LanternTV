package com.dongpiandi.douyintv

import android.media.MediaCodecList
import android.media.MediaFormat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dongpiandi.douyintv.contract.DouyinContentGateway
import com.dongpiandi.douyintv.data.appendUniqueFeedItems
import com.dongpiandi.douyintv.model.LiveRoom
import com.dongpiandi.douyintv.model.ShortComment
import com.dongpiandi.douyintv.model.ShortVideo
import com.dongpiandi.douyintv.model.VideoRendition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class VideoQuality(val shortEdge: Int?, val urls: List<String>)

internal data class PlaybackCommentsState(
    val videoId: String? = null,
    val items: List<ShortComment> = emptyList(),
    val cursor: Long = 0,
    val total: Long = 0,
    val hasMore: Boolean = false,
    val loading: Boolean = false,
    val failed: Boolean = false,
)

internal class PlaybackDataViewModel(
    private val api: DouyinContentGateway,
    val homeFeed: HomeViewModel?,
    initialItems: List<CardItem>,
    initialIndex: Int,
) : ViewModel() {
    val homeSection = homeFeed?.state?.value?.section
    var items = initialItems
    var index = initialIndex
    private val mutableComments = MutableStateFlow(PlaybackCommentsState())
    val comments = mutableComments.asStateFlow()
    private var commentJob: Job? = null
    private var renditionCache: Pair<String, List<VideoQuality>>? = null

    suspend fun videoQualities(video: ShortVideo): List<VideoQuality> {
        renditionCache?.takeIf { it.first == video.id }?.let { return it.second }
        val listed = supportedQualities(video.renditions)
        if (listed.size >= 2) return listed
        val extra = try {
            api.videoRenditions(video.id)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (listed.isNotEmpty()) return listed
            throw error
        }
        val qualities = supportedQualities(extra + video.renditions)
        if (extra.isNotEmpty()) renditionCache = video.id to qualities
        return qualities
    }

    private suspend fun supportedQualities(renditions: List<VideoRendition>): List<VideoQuality> =
        withContext(Dispatchers.Default) {
            if (renditions.isEmpty()) return@withContext emptyList()
            val codecs = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos }
                .getOrDefault(emptyArray())
            renditions.filter { rendition ->
                val mime = if (rendition.hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
                codecs.any { codec ->
                    !codec.isEncoder && mime in codec.supportedTypes && runCatching {
                        codec.getCapabilitiesForType(mime).videoCapabilities.isSizeSupported(rendition.width, rendition.height)
                    }.getOrDefault(false)
                }
            }.groupBy(VideoRendition::shortEdge).toSortedMap(reverseOrder()).mapNotNull { (height, sameQuality) ->
                val urls = sameQuality.flatMap(VideoRendition::urls).distinct()
                    .filter { it.toHttpUrlOrNull()?.let(::safeUpstream) == true }
                if (urls.isEmpty()) null else VideoQuality(height, urls)
            }
        }

    suspend fun resumePosition(video: ShortVideo): Long =
        maxOf(api.localProgress(video.id)?.positionMs ?: 0L, video.remoteProgressMs)

    suspend fun resolveLive(room: LiveRoom) = api.resolveLive(room)

    fun openComments(videoId: String) {
        closeComments()
        mutableComments.value = PlaybackCommentsState(videoId = videoId, hasMore = true)
        loadComments()
    }

    fun loadComments() {
        val current = mutableComments.value
        val videoId = current.videoId ?: return
        if (current.loading || !current.hasMore) return
        mutableComments.value = current.copy(loading = true, failed = false)
        commentJob = viewModelScope.launch {
            try {
                val next = api.comments(videoId, current.cursor)
                ensureActive()
                val merged = appendUniqueFeedItems(current.items, next.comments, ShortComment::id)
                mutableComments.value = current.copy(
                    items = merged,
                    cursor = next.cursor,
                    hasMore = next.hasMore && next.cursor > current.cursor && merged.size > current.items.size,
                    total = maxOf(current.total, next.total),
                    failed = false,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ensureActive()
                mutableComments.value = current.copy(failed = true)
            }
        }
    }

    fun closeComments() {
        commentJob?.cancel()
        commentJob = null
        mutableComments.value = PlaybackCommentsState()
    }
    suspend fun danmaku(videoId: String, durationMs: Long) = api.danmaku(videoId, durationMs)
    suspend fun saveProgress(videoId: String, positionMs: Long, durationMs: Long) =
        api.saveLocalProgress(videoId, positionMs, durationMs)
}
