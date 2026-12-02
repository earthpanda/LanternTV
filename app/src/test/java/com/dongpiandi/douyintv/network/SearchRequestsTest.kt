package com.dongpiandi.douyintv.network

import com.dongpiandi.douyintv.model.SearchPage
import com.dongpiandi.douyintv.model.ShortVideo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchRequestsTest {
    private val query = SearchRequests.Query("测试", 0, 20, "", "", "session")
    private val empty = SearchPage(emptyList(), 0, false, "", "")
    private val result = empty.copy(
        videos = listOf(
            ShortVideo("1", "", "", "", null, emptyList(), null,
                durationMs = 0, likeCount = 0, commentCount = 0),
        ),
    )

    @Test
    fun verificationStopsFallbackAndRequestsAcrossKeywordsAndSessions() = runTest {
        val searches = SearchRequests { currentTime }
        val blocked = SearchRequests.verificationRequired(0)
        searches.load(query) { result }
        val first = searches.load(query.copy(keyword = "验证")) { fallback ->
            assertFalse(fallback)
            blocked
        }
        assertTrue(first.verificationRequired)
        assertEquals(2_500L, currentTime)

        val duringCooldown = searches.load(
            query.copy(session = "new-session", offset = 20),
            prepare = { error("Must not prepare during cooldown") },
        ) { error("Must not request during cooldown") }
        assertTrue(duringCooldown.verificationRequired)
        assertEquals(20L, duringCooldown.cursor)

        advanceTimeBy(90_000)
        var fetched = false
        assertEquals(result, searches.load(query) {
            fetched = true
            result
        })
        assertTrue(fetched)
    }

    @Test
    fun concurrentDuplicateQueriesShareTheResultUntilItExpires() = runTest {
        val searches = SearchRequests { currentTime }
        var requests = 0
        val fetch: suspend (Boolean) -> SearchPage = {
            requests++
            result
        }
        val first = async { searches.load(query, request = fetch) }
        val second = async { searches.load(query, request = fetch) }
        assertEquals(result, first.await())
        assertEquals(result, second.await())
        assertEquals(1, requests)
        assertEquals(0L, currentTime)

        advanceTimeBy(120_000)
        searches.load(query, request = fetch)
        assertEquals(2, requests)
        searches.load(query.copy(session = "new-session"), request = fetch)
        assertEquals(3, requests)
        assertEquals(122_500L, currentTime)
    }

    @Test
    fun onlyAnUnrestrictedEmptyFirstPageCanUseTheFallback() = runTest {
        val searches = SearchRequests { currentTime }
        val calls = mutableListOf<Pair<Boolean, Long>>()
        val page = searches.load(query) { fallback ->
            calls += fallback to currentTime
            if (fallback) result else empty
        }
        assertEquals(result, page)
        assertEquals(listOf(false to 0L, true to 2_500L), calls)

        searches.load(query.copy(offset = 20)) { fallback ->
            assertFalse(fallback)
            empty
        }
        searches.load(query.copy(keyword = "受限")) { fallback ->
            assertFalse(fallback)
            empty.copy(fallbackAllowed = false)
        }
    }
}
