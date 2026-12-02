package com.dongpiandi.douyintv.data

/** Preserve the order already shown to the user while dropping repeated content IDs. */
internal fun <T> appendUniqueFeedItems(existing: List<T>, batch: List<T>, id: (T) -> String): List<T> {
    val known = existing.mapTo(mutableSetOf(), id)
    return existing + batch.filter { known.add(id(it)) }
}

/** Stop at an empty page or stalled cursor; a duplicate page can still advance the cursor. */
internal fun nextLivePageOffset(
    offset: Long,
    nextOffset: Long,
    hasMore: Boolean,
    roomCount: Int,
): Long? = nextOffset.takeIf { hasMore && roomCount > 0 && it > offset }
