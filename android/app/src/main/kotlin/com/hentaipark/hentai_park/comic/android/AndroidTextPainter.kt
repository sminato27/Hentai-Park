package com.hentaipark.hentai_park.comic.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import com.hentaipark.hentai_park.comic.core.IntRaster
import com.hentaipark.hentai_park.comic.core.TextFit
import com.hentaipark.hentai_park.comic.core.TextMetricsInfo
import com.hentaipark.hentai_park.comic.core.TextPainter

/**
 * [TextPainter] on StaticLayout with the system `Typeface.SANS_SERIF` (no bundled font). Same contract as the JVM
 * test painter: word wrap (CJK may break anywhere, which ICU line breaking does), centred lines, the block centred in
 * w × h and clipped to it, line spacing [TextFit.LINE_SPACING], non-premultiplied ARGB out. Measure and paint use the
 * same layout, so a size that fits when measured fits when drawn.
 *
 * Worker thread only (one reusable [TextPaint]).
 */
class AndroidTextPainter : TextPainter {
    private val regular = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    private val bold = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)

    private fun configure(sizePx: Float, isBold: Boolean) {
        paint.reset()
        paint.flags = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG
        paint.typeface = if (isBold) bold else regular
        paint.textSize = sizePx.coerceIn(1f, 1000f)
        paint.style = Paint.Style.FILL
    }

    private fun layout(text: String, width: Int, rtl: Boolean): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setTextDirection(if (rtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .setLineSpacing(0f, TextFit.LINE_SPACING)
            .setIncludePad(false)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .build()

    override fun measure(text: String, sizePx: Float, maxW: Int, bold: Boolean, rtl: Boolean): TextMetricsInfo {
        configure(sizePx, bold)
        val l = layout(text, maxW, rtl)
        var w = 0f
        for (i in 0 until l.lineCount) w = maxOf(w, l.getLineMax(i))
        val longest = TextFit.longestRun(text) { s, e -> paint.measureText(text, s, e) }
        return TextMetricsInfo(w, l.height.toFloat(), l.lineCount, longest)
    }

    override fun paint(
        text: String, sizePx: Float, w: Int, h: Int, bold: Boolean, rtl: Boolean, color: Int, stroke: Int?, strokePx: Float,
    ): IntRaster {
        require(w > 0 && h > 0) { "empty patch" }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            configure(sizePx, bold)
            val l = layout(text, w, rtl)
            val canvas = Canvas(bitmap)
            canvas.translate(0f, (h - l.height) / 2f)
            if (stroke != null && strokePx > 0f) {
                // The layout keeps a reference to [paint]: changing style/colour between draws keeps the same lines.
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = strokePx * 2f
                paint.strokeJoin = Paint.Join.ROUND
                paint.strokeCap = Paint.Cap.ROUND
                paint.color = stroke
                l.draw(canvas)
                paint.style = Paint.Style.FILL
                paint.strokeWidth = 0f
            }
            paint.color = color
            l.draw(canvas)
            val out = IntArray(w * h)
            bitmap.getPixels(out, 0, w, 0, 0, w, h)
            return IntRaster(w, h, out)
        } finally {
            bitmap.recycle()
        }
    }
}
