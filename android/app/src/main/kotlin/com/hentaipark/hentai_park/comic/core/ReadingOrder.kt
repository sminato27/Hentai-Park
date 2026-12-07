/*
 * Derived from Panelglass (https://github.com/smnexstudio/Panelglass), commit cb915b9eb80dd1fb94a92ca731b3526a30859001,
 * ReadingOrder in core/ocr/src/main/kotlin/com/smnexstudio/panelglass/core/ocr/RegionClusterer.kt.
 * Copyright 2026 smnexstudio. Licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0). See the Panelglass NOTICE.
 *
 * Modified by the HentaiPark authors (2026): generic over the item type (a box accessor). Panel segmentation
 * (PanelCutter) is not ported, so order is by rows only. Distributed as part of HentaiPark.
 */
package com.hentaipark.hentai_park.comic.core

/** Rows top-to-bottom, then right-to-left ([rtl], Japanese) or left-to-right within a row. */
object ReadingOrder {
    fun <T> sort(items: List<T>, rtl: Boolean, box: (T) -> Box): List<T> {
        if (items.size <= 1) return items
        val sorted = items.sortedBy { box(it).t }
        val medianH = sorted.map { box(it).height }.sorted()[sorted.size / 2].coerceAtLeast(1)
        val rows = ArrayList<MutableList<T>>()
        for (r in sorted) {
            val row = rows.lastOrNull()
            if (row != null && box(r).t - box(row.first()).t <= medianH * 0.75f) row += r else rows += mutableListOf(r)
        }
        return rows.flatMap { row -> if (rtl) row.sortedByDescending { box(it).r } else row.sortedBy { box(it).l } }
    }
}
