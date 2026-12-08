package com.dongpiandi.douyintv.data

import com.dongpiandi.douyintv.model.ShortVideo
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Tracks a separate page for each source while preserving the logical feed. */
internal class RecommendationFallback {
    internal data class Source(val load: suspend (Int) -> List<ShortVideo>)
    private val mutex = Mutex()
    private var sourceIndex = 0
    private var nextSourcePage = 1
    private var lastLogicalPage = 0
    private val seen = mutableSetOf<String>()
    private val pages = mutableMapOf<Int, List<ShortVideo>>()

    suspend fun page(logicalPage: Int, sources: List<Source>): List<ShortVideo> = mutex.withLock {
        require(logicalPage > 0 && sources.isNotEmpty())
        if (logicalPage == 1) {
            sourceIndex = 0
            nextSourcePage = 1
            lastLogicalPage = 0
            seen.clear()
            pages.clear()
        } else {
            pages[logicalPage]?.let { return@withLock it }
            if (logicalPage != lastLogicalPage + 1) throw IOException("推荐列表已过期，请刷新")
        }
        var firstFailure: Exception? = null
        for (index in sourceIndex until sources.size) {
            var sourcePage = if (index == sourceIndex) nextSourcePage else 1
            try {
                repeat(3) {
                    val result = sources[index].load(sourcePage++)
                    if (result.isEmpty()) {
                        if (logicalPage == 1 || index != sourceIndex) throw IOException("推荐列表为空")
                        pages[logicalPage] = emptyList()
                        lastLogicalPage = logicalPage
                        return@withLock emptyList()
                    }
                    val fresh = result.distinctBy(ShortVideo::id).filterNot { it.id in seen }
                    if (fresh.isNotEmpty()) {
                        sourceIndex = index
                        nextSourcePage = sourcePage
                        lastLogicalPage = logicalPage
                        seen.addAll(fresh.map(ShortVideo::id))
                        pages[logicalPage] = fresh
                        return@withLock fresh
                    }
                }
                throw IOException("推荐内容重复过多")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (firstFailure == null) firstFailure = error
            }
        }
        throw firstFailure ?: IOException("推荐列表不可用")
    }
}
