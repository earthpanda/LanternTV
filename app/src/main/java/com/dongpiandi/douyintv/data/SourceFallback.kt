package com.dongpiandi.douyintv.data

import kotlinx.coroutines.CancellationException
import com.dongpiandi.douyintv.model.LivePlayback
import com.dongpiandi.douyintv.network.ApiException

/** Try candidates in the order supplied, retaining the first error if none succeeds. */
internal suspend fun <T> firstUsableSource(
    candidates: List<suspend () -> T>,
    usable: (T) -> Boolean,
): T {
    require(candidates.isNotEmpty())
    var firstFailure: Exception? = null
    var lastEmpty: T? = null
    for (candidate in candidates) {
        try {
            val result = candidate()
            if (usable(result)) return result
            lastEmpty = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (firstFailure == null) firstFailure = error
        }
    }
    firstFailure?.let { throw it }
    @Suppress("UNCHECKED_CAST")
    return lastEmpty as T
}

internal suspend fun firstLiveSource(
    roomId: String,
    failedSources: Set<String>,
    sources: List<Pair<String, suspend () -> LivePlayback>>,
): LivePlayback {
    val candidates = sources.filterNot { it.first in failedSources }.map { (_, resolve) ->
        suspend {
            resolve().also {
                if (it.roomId != roomId || it.streamUrl.isBlank()) throw ApiException("直播地址不可用")
            }
        }
    }
    if (candidates.isEmpty()) throw ApiException("直播地址均不可用")
    return firstUsableSource(candidates) { true }
}
