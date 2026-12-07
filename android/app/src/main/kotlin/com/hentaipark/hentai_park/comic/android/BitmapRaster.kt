package com.hentaipark.hentai_park.comic.android

import android.graphics.Bitmap
import com.hentaipark.hentai_park.comic.core.Raster

/**
 * [Raster] over a mutable ARGB_8888 [Bitmap], read and written in blocks: the page is never copied whole.
 * [Bitmap.getPixels] / [Bitmap.setPixels] work in non-premultiplied ARGB, which is what the core expects.
 * Worker thread only (the bitmap belongs to one job).
 */
class BitmapRaster(val bitmap: Bitmap) : Raster {
    init {
        require(bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888) { "bitmap must be mutable ARGB_8888" }
    }

    override val width: Int = bitmap.width
    override val height: Int = bitmap.height

    override fun getPixels(x: Int, y: Int, w: Int, h: Int, out: IntArray) {
        checkBlock(x, y, w, h, out.size)
        if (w == 0 || h == 0) return
        bitmap.getPixels(out, 0, w, x, y, w, h)
    }

    override fun setPixels(x: Int, y: Int, w: Int, h: Int, src: IntArray) {
        checkBlock(x, y, w, h, src.size)
        if (w == 0 || h == 0) return
        bitmap.setPixels(src, 0, w, x, y, w, h)
    }

    private fun checkBlock(x: Int, y: Int, w: Int, h: Int, size: Int) {
        require(x >= 0 && y >= 0 && w >= 0 && h >= 0 && x + w <= width && y + h <= height && size >= w * h) {
            "block out of bounds"
        }
    }
}
