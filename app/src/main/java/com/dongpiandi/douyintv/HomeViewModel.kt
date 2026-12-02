package com.dongpiandi.douyintv

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dongpiandi.douyintv.contract.DouyinContentGateway
import com.dongpiandi.douyintv.data.appendUniqueFeedItems
import com.dongpiandi.douyintv.data.nextLivePageOffset
import com.dongpiandi.douyintv.model.UserProfile
import com.dongpiandi.douyintv.network.DouyinSessionExpiredException
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class HomeSection {
    RECOMMEND, SEARCH, LIVE, FAVORITES, LATER, HISTORY, WORKS, LIKED;

    val continuesInPlayer get() = this == RECOMMEND || this == LIVE

    companion object {
        val accountSections = listOf(HISTORY, WORKS, LIKED, FAVORITES, LATER)
    }
}

internal data class HomePageState(
    val section: HomeSection = HomeSection.RECOMMEND,
    val cards: List<CardItem> = emptyList(),
    val loading: Boolean = false,
    val hasMore: Boolean = true,
    val error: String? = null,
    val loginExpired: Boolean = false,
    val noNewCards: Boolean = false,
)

internal sealed interface HomeProfileState {
    data object Idle : HomeProfileState
    data object Loading : HomeProfileState
    data object SignIn : HomeProfileState
    data object SessionExpired : HomeProfileState
    data object Failed : HomeProfileState
    data class Ready(val profile: UserProfile, val sections: Set<HomeSection>) : HomeProfileState
}

internal class HomeViewModel(
    private val api: DouyinContentGateway,
    private val mappingDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    private companion object {
        val timingLogger: Logger = Logger.getLogger("LanternHttpTiming")
    }
    private class Page(
        val section: HomeSection,
        val keyword: String,
        var accountUid: String,
    ) {
        var state = HomePageState(section)
        var remainingInitialPages = if (section.continuesInPlayer) 3 else 1
        var recommendationPage = 1
        var cursor = 0L
        var searchId = ""
        var searchBacktrace = ""
    }

    private data class Result(
        val cards: List<CardItem>,
        val hasMore: Boolean,
        val cursor: Long = 0,
        val searchId: String = "",
        val searchBacktrace: String = "",
    )

    private val cachedFeeds = mutableMapOf<HomeSection, Page>()
    private val accountPages = mutableMapOf<HomeSection, Page>()
    private val mutableState = MutableStateFlow(HomePageState())
    val state = mutableState.asStateFlow()
    private val mutableProfile = MutableStateFlow<HomeProfileState>(HomeProfileState.Idle)
    val profile = mutableProfile.asStateFlow()
    private val requestMutex = Mutex()
    private var page: Page? = null
    private var loadJob: Job? = null
    private var profileJob: Job? = null
    private var pendingEndIndex: Int? = null

    fun refreshProfile() {
        if (profileJob?.isActive == true) return
        mutableProfile.value = HomeProfileState.Loading
        profileJob = viewModelScope.launch {
            try {
                mutableProfile.value = if (api.hasSession()) {
                    val user = requestMutex.withLock { api.selfProfile() }
                    val available = loadAccountSections(user.secUid)
                    accountPages.clear()
                    available.associateByTo(accountPages) { it.section }
                    HomeProfileState.Ready(user, accountPages.keys.toSet())
                } else HomeProfileState.SignIn
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: DouyinSessionExpiredException) {
                mutableProfile.value = HomeProfileState.SessionExpired
            } catch (_: Exception) {
                mutableProfile.value = HomeProfileState.Failed
            }
        }
    }

    fun clearProfile() {
        profileJob?.cancel()
        accountPages.clear()
        mutableProfile.value = HomeProfileState.Idle
    }

    private suspend fun loadAccountSections(accountUid: String): List<Page> = coroutineScope {
        HomeSection.accountSections.map { section ->
            async {
                val tab = Page(section, keyword = "", accountUid)
                try {
                    val result = fetch(tab)
                    tab.cursor = result.cursor
                    val hasMore = result.hasMore && result.cursor > 0
                    tab.remainingInitialPages = if (result.cards.isEmpty() && hasMore) 1 else 0
                    tab.state = tab.state.copy(cards = result.cards, hasMore = hasMore)
                    tab
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (expired: DouyinSessionExpiredException) {
                    throw expired
                } catch (_: Exception) {
                    null
                }
            }
        }.awaitAll().filterNotNull()
    }

    fun show(section: HomeSection, keyword: String = "", accountUid: String = "") {
        if (section.continuesInPlayer && page?.section == section) {
            retryEmptyFeed()
            return
        }
        val next = when {
            section.continuesInPlayer -> cachedFeeds.getOrPut(section) { Page(section, keyword, accountUid) }
            section in HomeSection.accountSections -> accountPages[section] ?: Page(section, keyword, accountUid)
            else -> Page(section, keyword, accountUid)
        }
        loadJob?.cancel()
        pendingEndIndex = null
        page = next
        update(next, next.state.copy(loading = false))
        if (next.remainingInitialPages > 0 && next.state.hasMore) {
            load(next, next.remainingInitialPages)
        }
    }

    fun pauseList() {
        loadJob?.cancel()
        page?.let { update(it, it.state.copy(loading = false)) }
        page = null
        pendingEndIndex = null
    }

    fun retryEmptyFeed() {
        val active = page ?: return
        if (active.state.cards.isEmpty() && !active.state.loading && active.state.hasMore) {
            load(active, active.remainingInitialPages.coerceAtLeast(1))
        }
    }

    fun requestMore(lastSeenIndex: Int) {
        val active = page ?: return
        if (!active.state.hasMore || lastSeenIndex < 0) return
        if (active.state.loading) {
            if (active.remainingInitialPages > 0) {
                pendingEndIndex = maxOf(pendingEndIndex ?: lastSeenIndex, lastSeenIndex)
            }
            return
        }
        if (nearEnd(active, lastSeenIndex)) load(active, pagesToRequest(active))
    }

    private fun nearEnd(page: Page, lastSeenIndex: Int) =
        lastSeenIndex >= page.state.cards.size - VIDEO_GRID_COLUMNS * 2

    private fun pagesToRequest(page: Page) = when {
        page.remainingInitialPages > 0 -> page.remainingInitialPages
        page.section.continuesInPlayer -> 2
        else -> 1
    }

    private fun load(active: Page, count: Int) {
        update(active, active.state.copy(loading = true, error = null, loginExpired = false, noNewCards = false))
        loadJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                var batchSize = count
                do {
                    for (index in 1..batchSize) {
                        val started = System.nanoTime()
                        val oldCards = active.state.cards
                        val result = requestMutex.withLock { fetch(active) }
                        val cards = withContext(mappingDispatcher) {
                            appendUniqueFeedItems(oldCards, result.cards) { it.id }
                        }
                        coroutineContext.ensureActive()
                        active.cursor = result.cursor
                        active.searchId = result.searchId
                        active.searchBacktrace = result.searchBacktrace
                        if (active.section == HomeSection.RECOMMEND) active.recommendationPage++
                        if (active.remainingInitialPages > 0) active.remainingInitialPages--
                        update(active, active.state.copy(cards = cards, hasMore = result.hasMore,
                            noNewCards = cards.size == oldCards.size))
                        if (active.section.continuesInPlayer) {
                            timingLogger.info("${active.section.name.lowercase()} batch=$index/$batchSize " +
                                "received=${result.cards.size} total=${cards.size} elapsed=${(System.nanoTime() - started) / 1_000_000}")
                        }
                        if (!result.hasMore) break
                    }
                    val endIndex = pendingEndIndex
                    pendingEndIndex = null
                    val continuePaging = endIndex != null && active.state.hasMore && nearEnd(active, endIndex)
                    batchSize = if (continuePaging) pagesToRequest(active) else 0
                } while (batchSize > 0)
                update(active, active.state.copy(loading = false))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                pendingEndIndex = null
                update(active, active.state.copy(loading = false,
                    error = error.message ?: "网络或平台暂不可用",
                    loginExpired = error is DouyinSessionExpiredException))
            }
        }.also { it.start() }
    }

    private fun update(page: Page, state: HomePageState) {
        page.state = state
        if (this.page === page) mutableState.value = state
    }

    private suspend fun fetch(page: Page): Result = when (page.section) {
        HomeSection.RECOMMEND -> {
            val items = api.recommendations(page.recommendationPage)
            Result(items.mapNotNull(::cardForVideo), hasMore = true)
        }
        HomeSection.LIVE -> {
            val response = api.liveRoomsPage(page.cursor)
            val next = nextLivePageOffset(page.cursor, response.nextOffset, response.hasMore, response.rooms.size)
            Result(response.rooms.map { CardItem(it.id, it.title, it.ownerName, it.coverUrl, "", liveRoom = it, live = true) },
                hasMore = next != null, cursor = next ?: page.cursor)
        }
        HomeSection.SEARCH -> {
            val response = api.search(page.keyword, page.cursor, page.searchId, page.searchBacktrace)
            check(!response.verificationRequired) { "搜索需要平台安全验证" }
            Result(response.videos.mapNotNull(::cardForVideo), response.hasMore, response.cursor, response.searchId, response.backtrace)
        }
        else -> {
            check(api.hasSession()) { "请先登录" }
            val response = when (page.section) {
                HomeSection.FAVORITES -> api.favorites(page.cursor)
                HomeSection.LATER -> api.watchLater(page.cursor)
                HomeSection.HISTORY -> api.history(page.cursor)
                HomeSection.WORKS -> api.authorVideos(accountUid(page), page.cursor)
                HomeSection.LIKED -> api.authorLikedVideos(accountUid(page), page.cursor)
                else -> error("页面不可用")
            }
            Result(response.videos.mapNotNull(::cardForVideo), response.hasMore, response.cursor)
        }
    }

    private suspend fun accountUid(page: Page): String {
        if (page.accountUid.isBlank()) page.accountUid = api.selfProfile().secUid
        return page.accountUid
    }
}
