package com.dongpiandi.douyintv.data

import com.dongpiandi.douyintv.model.ShortVideo
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RecommendationFallbackTest {
    private fun video(id: String) = ShortVideo(id, "", "", "", null, listOf("https://example.test/$id"), null, durationMs = 0, likeCount = 0, commentCount = 0)

    @Test fun switchingSourceRestartsItsPageAndSkipsPreviouslySeenVideos() = runTest {
        val calls = mutableListOf<String>()
        val fallback = RecommendationFallback()
        val sources = listOf(
            RecommendationFallback.Source { page ->
                calls += "primary:$page"
                if (page == 1) listOf(video("1")) else throw IOException("offline")
            },
            RecommendationFallback.Source { page ->
                calls += "backup:$page"
                if (page == 1) listOf(video("1"), video("2")) else listOf(video("3"))
            },
        )
        assertEquals(listOf("1"), fallback.page(1, sources).map { it.id })
        assertEquals(listOf("2"), fallback.page(2, sources).map { it.id })
        assertEquals(listOf("3"), fallback.page(3, sources).map { it.id })
        assertEquals(listOf("primary:1", "primary:2", "backup:1", "backup:2"), calls)
    }
}
