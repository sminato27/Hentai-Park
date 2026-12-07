package com.hentaipark.hentai_park.comic.core

/** Alpha composition of painted text onto page pixels, and the flat mask used when a region cannot be erased. */
object Compose {
    /**
     * [patch] (non-premultiplied ARGB) source-over onto [page] with its top-left at ([x], [y]) in page pixels; the part
     * outside the page is dropped. Pixels outside [clip] (a polygon in page pixels, x0,y0,x1,y1…) are left untouched.
     */
    fun drawPatch(page: Raster, patch: IntRaster, x: Int, y: Int, clip: FloatArray? = null) {
        val area = Box(x, y, x + patch.width, y + patch.height).clamp(page.width, page.height)
        if (area.isEmpty) return
        val dst = page.crop(area)
        val poly = clip?.takeIf { it.size >= 6 }
        for (yy in 0 until area.height) for (xx in 0 until area.width) {
            val px = area.l + xx; val py = area.t + yy
            val s = patch[px - x, py - y]
            val a = (s ushr 24) and 0xFF
            if (a == 0) continue
            if (poly != null && !inside(poly, px + 0.5f, py + 0.5f)) continue
            dst[xx, yy] = if (a == 255) s else over(s, dst[xx, yy], a)
        }
        page.put(area.l, area.t, dst)
    }

    /** Fills [box] (clamped) with the opaque [color]. */
    fun fill(page: Raster, box: Box, color: Int) {
        val r = box.clamp(page.width, page.height)
        if (r.isEmpty) return
        page.setPixels(r.l, r.t, r.width, r.height, IntArray(r.width * r.height) { color or Colors.BLACK })
    }

    private fun over(s: Int, d: Int, a: Int): Int {
        val ia = 255 - a
        val r = (((s shr 16) and 0xFF) * a + ((d shr 16) and 0xFF) * ia + 127) / 255
        val g = (((s shr 8) and 0xFF) * a + ((d shr 8) and 0xFF) * ia + 127) / 255
        val b = ((s and 0xFF) * a + (d and 0xFF) * ia + 127) / 255
        return Colors.rgb(r, g, b)
    }

    /** Even-odd point-in-polygon. */
    fun inside(poly: FloatArray, x: Float, y: Float): Boolean {
        var c = false
        val n = poly.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = poly[2 * i]; val yi = poly[2 * i + 1]; val xj = poly[2 * j]; val yj = poly[2 * j + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) c = !c
            j = i
        }
        return c
    }
}
