package com.dongpiandi.douyintv

import androidx.leanback.widget.VerticalGridView

/** Size five columns from the available width, leaving PlayTV's 28pt gaps. */
internal fun VerticalGridView.configureContentGrid() {
    val gap = resources.designPoints(28f)
    setNumColumns(VIDEO_GRID_COLUMNS)
    setHorizontalSpacing(gap)
    setVerticalSpacing(gap)
    setPadding(0, resources.designPoints(12f), 0, resources.designPoints(12f))
    clipChildren = false
    clipToPadding = false
    itemAnimator = null
    var columnWidth = 0
    addOnLayoutChangeListener { view, left, _, right, _, _, _, _, _ ->
        val available = right - left - view.paddingLeft - view.paddingRight
        val next = ((available - gap * (VIDEO_GRID_COLUMNS - 1)) / VIDEO_GRID_COLUMNS).coerceAtLeast(1)
        if (available > 0 && next != columnWidth) {
            columnWidth = next
            setColumnWidth(next)
        }
    }
}
