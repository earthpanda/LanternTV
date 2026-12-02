package com.dongpiandi.douyintv.network

import com.dongpiandi.douyintv.model.SearchPage
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class SearchRequests(private val nowMs: () -> Long) {
    data class Query(
        val keyword: String,
        val offset: Long,
        val count: Int,
        val searchId: String,
        val backtrace: String,
        val session: String,
    )

    private data class CachedPage(val page: SearchPage, val expiresAt: Long)

    private val mutex = Mutex()
    private val cache = LinkedHashMap<Query, CachedPage>(16, 0.75f, true)
    private var nextRequestAt = 0L
    private var blockedUntil = 0L

    suspend fun prepare(prepare: suspend () -> Unit) {
        mutex.withLock {
            if (nowMs() >= blockedUntil) prepare()
        }
    }

    suspend fun load(
        query: Query,
        prepare: suspend () -> Unit = {},
        request: suspend (fallback: Boolean) -> SearchPage,
    ): SearchPage =
        mutex.withLock {
            if (nowMs() < blockedUntil) return@withLock verificationRequired(query.offset)
            cache[query]?.takeIf { nowMs() < it.expiresAt }?.let { return@withLock it.page }

            prepare()
            awaitRequestSlot()
            var page = request(false)
            if (query.offset == 0L && page.videos.isEmpty() && !page.verificationRequired && page.fallbackAllowed) {
                awaitRequestSlot()
                page = request(true)
            }
            if (page.verificationRequired) {
                blockedUntil = nowMs() + COOLDOWN_MS
                cache.clear()
            } else if (page.videos.isNotEmpty()) {
                cache[query] = CachedPage(page, nowMs() + CACHE_MS)
                if (cache.size > MAX_CACHE_PAGES) cache.remove(cache.keys.first())
            }
            page
        }

    private suspend fun awaitRequestSlot() {
        val waitMs = nextRequestAt - nowMs()
        if (waitMs > 0) delay(waitMs)
        nextRequestAt = nowMs() + MIN_REQUEST_GAP_MS
    }

    companion object {
        private const val MIN_REQUEST_GAP_MS = 2_500L
        private const val COOLDOWN_MS = 90_000L
        private const val CACHE_MS = 120_000L
        private const val MAX_CACHE_PAGES = 12

        fun verificationRequired(offset: Long) =
            SearchPage(emptyList(), offset, false, "", "", verificationRequired = true)
    }
}
