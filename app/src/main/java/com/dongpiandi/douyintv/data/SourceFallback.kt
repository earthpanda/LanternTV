package com.dongpiandi.douyintv.data

import kotlinx.coroutines.CancellationException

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
