package com.dongpiandi.douyintv

import androidx.leanback.widget.VerticalGridView

/** Five fixed design-point columns between 68pt page margins, with 28pt gaps. */
internal fun VerticalGridView.configureContentGrid() {
    val gap = resources.designPoints(28f)
    setNumColumns(VIDEO_GRID_COLUMNS)
    setColumnWidth(resources.designPoints(334.4f))
    setHorizontalSpacing(gap)
    setVerticalSpacing(gap)
    setPadding(0, resources.designPoints(12f), 0, resources.designPoints(12f))
    clipChildren = false
    clipToPadding = false
    itemAnimator = null
}
