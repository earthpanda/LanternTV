package com.dongpiandi.douyintv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dongpiandi.douyintv.contract.DouyinContentGateway
import com.dongpiandi.douyintv.model.UserProfile
import com.dongpiandi.douyintv.model.VideoCollection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class AuthorSection { WORKS, COLLECTIONS, COLLECTION }

internal data class AuthorState(
    val section: AuthorSection = AuthorSection.WORKS,
    val videos: List<CardItem> = emptyList(),
    val collections: List<VideoCollection> = emptyList(),
    val loading: Boolean = false,
    val hasMore: Boolean = true,
    val error: String? = null,
)

internal class AuthorViewModel(private val api: DouyinContentGateway, private val authorId: String) : ViewModel() {
    private val mutableState = MutableStateFlow(AuthorState())
    val state = mutableState.asStateFlow()
    private val mutableProfile = MutableStateFlow<UserProfile?>(null)
    val profile = mutableProfile.asStateFlow()
    private var cursor = 0L
    private var collectionId = ""
    private var loadJob: Job? = null

    init {
        viewModelScope.launch {
            try {
                mutableProfile.value = api.authorProfile(authorId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The list can still be browsed when the profile header is unavailable.
            }
        }
        loadMore()
    }

    fun show(section: AuthorSection, collectionId: String = "") {
        loadJob?.cancel()
        loadJob = null
        cursor = 0
        this.collectionId = collectionId
        mutableState.value = AuthorState(section)
        loadMore()
    }

    fun loadMore() {
        val page = mutableState.value
        if (page.loading || !page.hasMore) return
        val offset = cursor
        val selectedCollection = collectionId
        mutableState.value = page.copy(loading = true, error = null)
        loadJob = viewModelScope.launch {
            try {
                if (page.section == AuthorSection.COLLECTIONS) {
                    val result = api.authorCollections(authorId, offset)
                    coroutineContext.ensureActive()
                    cursor = result.cursor
                    mutableState.value = page.copy(
                        collections = (page.collections + result.collections).distinctBy { it.id },
                        hasMore = result.hasMore,
                        error = null,
                    )
                } else {
                    val result = if (page.section == AuthorSection.WORKS) api.authorVideos(authorId, offset)
                        else api.collectionVideos(selectedCollection, offset)
                    coroutineContext.ensureActive()
                    cursor = result.cursor
                    mutableState.value = page.copy(
                        videos = (page.videos + result.videos.mapNotNull(::cardForVideo)).distinctBy { it.id },
                        hasMore = result.hasMore,
                        error = null,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.value = page.copy(error = error.message ?: "请重试")
            }
        }
    }
}
