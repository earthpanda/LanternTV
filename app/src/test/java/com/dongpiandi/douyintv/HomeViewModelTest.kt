package com.dongpiandi.douyintv

import com.dongpiandi.douyintv.contract.DouyinContentGateway
import com.dongpiandi.douyintv.model.LiveRoomPage
import com.dongpiandi.douyintv.model.ShortVideo
import com.dongpiandi.douyintv.model.UserProfile
import com.dongpiandi.douyintv.model.VideoPage
import java.lang.reflect.Proxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    @Test
    fun continuationWaitsForTheThreeInitialPagesAndRepeatedDemandCoalesces() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val api = FakeGateway(itemsPerPage = 2)
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            advanceTimeBy(10)
            runCurrent()
            assertEquals(listOf(1, 2), api.pages)
            assertEquals(2, viewModel.state.value.cards.size)

            repeat(8) { viewModel.requestMore(1) }
            advanceTimeBy(10)
            runCurrent()
            assertEquals(listOf(1, 2, 3), api.pages)
            assertEquals(4, viewModel.state.value.cards.size)
            advanceUntilIdle()

            assertEquals(listOf(1, 2, 3, 4, 5), api.pages)
            assertEquals(1, api.peakConcurrentRequests)
            assertEquals(10, viewModel.state.value.cards.size)
            assertFalse(viewModel.state.value.loading)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun prefetchedContentCanSatisfyTheQueuedDemand() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val api = FakeGateway(itemsPerPage = 20)
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            advanceTimeBy(10)
            runCurrent()
            viewModel.requestMore(19)
            advanceUntilIdle()
            assertEquals(listOf(1, 2, 3), api.pages)
            assertEquals(60, viewModel.state.value.cards.size)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun switchingTabsCancelsTheRequestAndResumesFromTheLastCompletedPage() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val api = FakeGateway(itemsPerPage = 2)
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.show(HomeSection.RECOMMEND)
            advanceTimeBy(10)
            runCurrent()
            viewModel.show(HomeSection.LIVE)
            advanceUntilIdle()
            assertEquals(HomeSection.LIVE, viewModel.state.value.section)
            assertFalse(viewModel.state.value.hasMore)
            viewModel.show(HomeSection.RECOMMEND)
            advanceUntilIdle()
            assertEquals(listOf(1, 2, 2, 3), api.pages)
            assertEquals(6, viewModel.state.value.cards.size)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun accountTabsKeepSuccessfulEmptyPagesAndReuseLoadedContent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val empty = VideoPage(emptyList(), cursor = 0, hasMore = false)
            val historyVideo = ShortVideo(
                id = "history", description = "", authorName = "", authorSecUid = "",
                authorAvatarUrl = null, playUrls = listOf("https://example.invalid/video"),
                coverUrl = null, durationMs = 0, likeCount = 0, commentCount = 0,
            )
            var historyCalls = 0
            val api = object : DouyinContentGateway by unsupportedGateway() {
                override fun hasSession() = true
                override suspend fun selfProfile() =
                    UserProfile("User", "", "account", null, 0, 0, 0, 0, "")

                override suspend fun authorVideos(authorSecUid: String, cursor: Long) = empty
                override suspend fun authorLikedVideos(authorSecUid: String, cursor: Long) = empty
                override suspend fun favorites(cursor: Long): VideoPage = throw java.io.IOException()
                override suspend fun watchLater(cursor: Long) = empty
                override suspend fun history(cursor: Long): VideoPage {
                    historyCalls++
                    return empty.copy(videos = listOf(historyVideo))
                }
            }
            val viewModel = HomeViewModel(api, dispatcher)
            viewModel.refreshProfile()
            advanceUntilIdle()
            val profile = viewModel.profile.value as HomeProfileState.Ready
            assertEquals(
                setOf(HomeSection.HISTORY, HomeSection.WORKS, HomeSection.LIKED, HomeSection.LATER),
                profile.sections,
            )
            viewModel.show(HomeSection.LATER)
            assertEquals(emptyList<CardItem>(), viewModel.state.value.cards)
            assertFalse(viewModel.state.value.loading)
            assertFalse(viewModel.state.value.hasMore)
            viewModel.show(HomeSection.HISTORY)
            advanceUntilIdle()
            assertEquals(listOf("history"), viewModel.state.value.cards.map { it.id })
            assertEquals(1, historyCalls)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class FakeGateway(private val itemsPerPage: Int) : DouyinContentGateway by unsupportedGateway() {
        val pages = mutableListOf<Int>()
        var peakConcurrentRequests = 0
        private var concurrentRequests = 0

        override suspend fun recommendations(page: Int): List<ShortVideo> {
            pages += page
            concurrentRequests++
            peakConcurrentRequests = maxOf(peakConcurrentRequests, concurrentRequests)
            try {
                delay(10)
                return List(itemsPerPage) { index ->
                    ShortVideo(
                        id = "$page-$index", description = "", authorName = "", authorSecUid = "",
                        authorAvatarUrl = null, playUrls = listOf("https://example.invalid/video"),
                        coverUrl = null, durationMs = 0, likeCount = 0, commentCount = 0,
                    )
                }
            } finally {
                concurrentRequests--
            }
        }

        override suspend fun liveRoomsPage(offset: Long) = LiveRoomPage(emptyList(), offset, false)
    }
}

private fun unsupportedGateway(): DouyinContentGateway = DouyinContentGateway::class.java.let { type ->
    type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
        error("Unexpected gateway call: ${method.name}")
    })!!
}
