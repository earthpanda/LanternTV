package com.dongpiandi.douyintv.network

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

@Serializable
data class ChannelFeedResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val aweme_list: List<AwemeDto> = emptyList(),
)

@Serializable
data class AwemeDto(
    val aweme_id: String = "",
    val desc: String = "",
    val aweme_type: Int = 0,
    val author: AuthorDto? = null,
    val video: VideoDto? = null,
    val statistics: AwemeStatsDto? = null,
    val images: List<ImageDto>? = null,
    val play_progress: PlayProgressDto? = null,
    val history_info: HistoryInfoDto? = null,
    val history_progress_rate: JsonElement? = null,
)

@Serializable
data class PlayProgressDto(
    val play_progress: Long = 0,
    val watch_times: Long = 0,
)

@Serializable
data class HistoryInfoDto(
    val view_time: Long? = null,
    val watched_duration: Long? = null,
    val play_progress: JsonElement? = null,
)

internal fun parseProgressRate(raw: JsonElement?): Double? {
    val primitive = raw as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    if (!primitive.isString) return primitive.doubleOrNull
    val text = primitive.content.trim()
    val numeric = text
        .removePrefix("已看")
        .removeSuffix("%")
        .trim()
        .toDoubleOrNull()
        ?: return null
    return if (text.endsWith("%")) numeric / 100.0 else numeric
}

@Serializable
data class AuthorDto(
    val nickname: String = "",
    val uid: String = "",
    val sec_uid: String = "",
    val avatar_thumb: UrlListDto? = null,
    val follow_status: Int = 0,
)

@Serializable
data class UserProfileResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val user: UserProfileDto? = null,
)

@Serializable
data class UserProfileDto(
    val nickname: String = "",
    val uid: String = "",
    val unique_id: String = "",
    val sec_uid: String = "",
    val short_id: String = "",
    val avatar_thumb: UrlListDto? = null,
    val follower_count: Long = 0,
    val following_count: Long = 0,
    val total_favorited: Long = 0,
    val favoriting_count: Long = 0,
    val signature: String = "",
    val follow_status: Int = 0,
    val aweme_count: Long? = null,
)

@Serializable
data class VideoDto(
    val play_addr: UrlListDto? = null,
    val play_addr_h264: UrlListDto? = null,
    val cover: UrlListDto? = null,
    val duration: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
)

@Serializable
data class UrlListDto(
    val url_list: List<String> = emptyList(),
    val uri: String = "",
    val width: JsonElement? = null,
    val height: JsonElement? = null,
)

@Serializable
data class FavoriteListResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val aweme_list: List<AwemeDto>? = null,
    val cursor: Long = 0,
    val max_cursor: Long = 0,
    val has_more: Int = 0,
)

@Serializable
data class WatchLaterListResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val aweme_list: List<AwemeDto>? = null,
    val items: List<JsonElement>? = null,
    val offset: Long = 0,
    val cursor: Long = 0,
    val max_cursor: Long = 0,
    val has_more: JsonElement? = null,
    val total: Long = 0,
)

internal val WatchLaterListResponse.hasMore: Boolean
    get() = when (val value = has_more) {
        is JsonPrimitive -> value.booleanOrNull
            ?: value.intOrNull?.let { it != 0 }
            ?: false

        else -> false
    }

internal fun WatchLaterListResponse.videoDtos(json: Json): List<AwemeDto> {
    val wrapped = items.orEmpty().mapNotNull { item ->
        val candidate = (item as? JsonObject)?.let { value ->
            value["aweme"] ?: value["aweme_info"]
        } ?: item
        runCatching { json.decodeFromJsonElement<AwemeDto>(candidate) }.getOrNull()
    }
    return (aweme_list.orEmpty() + wrapped).distinctBy(AwemeDto::aweme_id)
}

internal fun WatchLaterListResponse.nextOffset(
    requestOffset: Long,
    pageSize: Int,
): Long = sequenceOf(offset, cursor, max_cursor)
    .firstOrNull { it > 0 && it != requestOffset }
    ?: (requestOffset + pageSize.coerceAtLeast(1))

@Serializable
data class AuthorPostResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val aweme_list: List<AwemeDto>? = null,
    val cursor: Long = 0,
    val max_cursor: Long = 0,
    val has_more: Int = 0,
)

@Serializable
data class VideoListResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val aweme_list: List<AwemeDto>? = null,
    val cursor: Long = 0,
    val max_cursor: Long = 0,
    val has_more: Int = 0,
    val aweme_date: Map<String, JsonElement>? = null,
    val log_pb: JsonElement? = null,
)

@Serializable
internal data class SelfLikedVideoListResponse(
    val status_code: Int? = null,
    val status_msg: String? = null,
    val aweme_list: List<AwemeDto>? = null,
    val cursor: Long = 0,
    val max_cursor: Long = 0,
    val has_more: JsonElement? = null,
)

@Serializable
data class MixListResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val mix_infos: List<MixInfoDto>? = null,
    val data: MixListDataDto? = null,
    val cursor: Long = 0,
    val max_cursor: Long = 0,
    val has_more: Int = 0,
)

@Serializable
data class MixListDataDto(
    val mix_infos: List<MixInfoDto>? = null,
    val cursor: Long = 0,
    val max_cursor: Long = 0,
    val has_more: Int = 0,
)

@Serializable
data class MixInfoDto(
    val mix_id: String = "",
    val mix_name: String = "",
    val name: String = "",
    val title: String = "",
    val desc: String = "",
    val mix_desc: String = "",
    val cover_url: UrlListDto? = null,
    val cover: UrlListDto? = null,
    val statis: MixStatsDto? = null,
    val stats: MixStatsDto? = null,
    val statistics: MixStatsDto? = null,
    val aweme_count: Int = 0,
    val video_count: Int = 0,
)

@Serializable
data class MixStatsDto(
    val play_vv: Long = 0,
    val play_count: Long = 0,
    val updated_to_episode: Int = 0,
    val total: Int = 0,
)

@Serializable
data class SearchResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val data: List<SearchItemDto>? = null,
    val search_item_list: List<SearchItemDto>? = null,
    val aweme_list: List<AwemeDto>? = null,
    val cursor: Long = 0,
    val has_more: Int = 0,
    val business_config: SearchBusinessConfigDto? = null,
    val search_nil_info: SearchNilInfoDto? = null,
    val log_pb: SearchLogPbDto? = null,
    val extra: SearchExtraDto? = null,
)

@Serializable
data class SearchLogPbDto(val impr_id: String = "")

@Serializable
data class SearchExtraDto(val logid: String = "")

@Serializable
data class SearchBusinessConfigDto(
    val has_more: Int = 0,
    val next_page: SearchNextPageDto? = null,
)

@Serializable
data class SearchNextPageDto(
    val cursor: Long = 0,
    val offset: Long = 0,
    val search_id: String = "",
    val backtrace: String = "",
)

@Serializable
data class SearchNilInfoDto(
    val search_nil_type: String = "",
)

@Serializable
data class SearchItemDto(
    val type: Int = 0,
    val aweme_info: AwemeDto? = null,
)

@Serializable
data class FavoriteActionResponse(
    val status_code: Int? = null,
    val status_msg: String? = null,
    val log_pb: JsonElement? = null,
)

@Serializable
data class HistoryWriteResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val log_pb: JsonElement? = null,
)

@Serializable
data class WatchLaterActionResponse(
    val status_code: Int? = null,
    val status_msg: String? = null,
    val removed_num: Int = 0,
    val log_pb: JsonElement? = null,
)

@Serializable
data class PlaybackProgressWriteResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val log_pb: JsonElement? = null,
)

@Serializable
internal data class WatchLaterUpsertPayload(
    val item_to_playinfo: Map<String, WatchLaterPlayInfoDto>,
    val action_type: Int = 1,
)

@Serializable
internal data class WatchLaterPlayInfoDto(
    val play_duration: Long = 0,
    val loop_status: Int = 0,
)

@Serializable
internal data class WatchLaterRemovePayload(
    val remove_item_ids: List<String>,
    val remove_type: Int = 0,
)

@Serializable
internal data class FavoriteActionPayload(
    val action: Int,
    val aweme_id: String,
    val aweme_type: Int = 0,
)

@Serializable
internal data class FollowUserPayload(
    val user_id: String,
    val type: Int,
)

@Serializable
data class FollowUserResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val follow_status: Int? = null,
    val log_pb: JsonElement? = null,
)

@Serializable
data class AwemeStatsDto(
    val digg_count: Long = 0,
    val comment_count: Long = 0,
    val share_count: Long = 0,
)

@Serializable
data class MobileCommentListResponse(
    val comments: List<CommentDto>? = null,
    val status_code: MobileStatusDto? = null,
)

@Serializable
internal data class WebCommentListResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val comments: List<CommentDto>? = null,
    val cursor: Long = 0,
    val has_more: JsonPrimitive? = null,
    val total: Long = 0,
)

@Serializable
data class MobileStatusDto(
    @SerialName("StatusCode")
    val statusCode: Int = 0,
    @SerialName("StatusMsg")
    val statusMsg: String = "",
)

@Serializable
data class CommentDto(
    val cid: String = "",
    val text: String = "",
    val create_time: Long = 0,
    val digg_count: Long = 0,
    val reply_comment_total: Long = 0,
    val ip_label: String = "",
    val user: CommentUserDto? = null,
)

@Serializable
data class CommentUserDto(
    val nickname: String = "",
    val avatar_thumb: UrlListDto? = null,
)

@Serializable
data class DanmakuListResponse(
    val status_code: Int = 0,
    val status_msg: String? = null,
    val total: Long = 0,
    val has_more: JsonElement? = null,
    val danmaku_list: List<DanmakuDto>? = null,
)

@Serializable
data class DanmakuDto(
    val danmaku_id: String = "",
    val text: String = "",
    val offset_time: Long = 0,
    val digg_count: Long = 0,
)

@Serializable
data class ImageDto(
    val url_list: List<String> = emptyList(),
)

@Serializable
data class LiveFeedResponse(
    val status_code: Int = 0,
    val data: List<LiveFeedCardDto> = emptyList(),
)

@Serializable
data class LiveFeedCardDto(
    val data: LiveRoomDto? = null,
)

@Serializable
data class LiveEnterResponse(
    val status_code: Int = 0,
    val data: LiveEnterDataDto? = null,
)

@Serializable
data class LiveEnterDataDto(
    val status_code: Int = 0,
    val data: List<LiveRoomDto> = emptyList(),
)

@Serializable
data class LiveRoomDto(
    val id_str: String = "",
    val title: String = "",
    val status: Int = 0,
    val cover: UrlListDto? = null,
    val owner: LiveOwnerDto? = null,
    val room_view_stats: LiveViewStatsDto? = null,
    val stats: LiveStatsDto? = null,
    val stream_url: LiveStreamDto? = null,
)

@Serializable
data class LiveOwnerDto(
    val nickname: String = "",
    val web_rid: String = "",
    val avatar: List<String> = emptyList(),
)

@Serializable
data class LiveViewStatsDto(
    val display_short: String = "",
    val display_middle: String = "",
    val display_long: String = "",
    val is_hidden: Boolean = false,
)

@Serializable
data class LiveStatsDto(
    val user_count_str: String = "",
    val total_user_str: String = "",
)

@Serializable
data class LiveStreamDto(
    val hls_pull_url_map: Map<String, String> = emptyMap(),
    val hls_pull_url: String = "",
    val flv_pull_url: Map<String, String> = emptyMap(),
)
