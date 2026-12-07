package com.hentaipark.hentai_park.comic.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.media.ExifInterface
import android.os.Build
import com.hentaipark.hentai_park.comic.core.ComicException
import com.hentaipark.hentai_park.comic.core.ComicPipeline
import java.io.File
import java.io.RandomAccessFile

/**
 * Decodes a page once into a mutable ARGB_8888 sRGB bitmap, after checking the header: size limit (TOO_LARGE),
 * webtoon proportion, animation and EXIF rotation (UNSUPPORTED). An OutOfMemoryError propagates (the engine maps it
 * to OOM). Worker thread only.
 */
object PageDecoder {
    fun decode(file: File): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) throw ComicException(ComicException.DECODE_FAILED, "decode failed")
        if (w.toLong() * h > ComicPipeline.MAX_PIXELS) throw ComicException(ComicException.TOO_LARGE, "image too large")
        if (h.toFloat() / w > ComicPipeline.MAX_ASPECT) throw ComicException(ComicException.UNSUPPORTED, "aspect ratio")
        if (isAnimated(file)) throw ComicException(ComicException.UNSUPPORTED, "animated image")
        if (rotated(file)) throw ComicException(ComicException.UNSUPPORTED, "exif rotation")

        val opts = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inScaled = false
            if (Build.VERSION.SDK_INT >= 26) inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        val bitmap = BitmapFactory.decodeFile(file.path, opts)
            ?: throw ComicException(ComicException.DECODE_FAILED, "decode failed")
        if (bitmap.width != w || bitmap.height != h) {
            bitmap.recycle()
            throw ComicException(ComicException.DECODE_FAILED, "decode failed")
        }
        if (bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888) return bitmap
        // Rare (e.g. a decoder that ignored the preferred config): one conversion, the original is freed at once.
        val copy = bitmap.copy(Bitmap.Config.ARGB_8888, true)
        bitmap.recycle()
        return copy ?: throw ComicException(ComicException.DECODE_FAILED, "decode failed")
    }

    /** EXIF orientation other than normal / undefined. Unreadable EXIF counts as not rotated. */
    private fun rotated(file: File): Boolean {
        val orientation = runCatching {
            ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        return orientation != ExifInterface.ORIENTATION_NORMAL && orientation != ExifInterface.ORIENTATION_UNDEFINED
    }

    /** Animated GIF (more than one frame), APNG (acTL before IDAT) or animated WebP (VP8X animation flag). */
    internal fun isAnimated(file: File): Boolean = runCatching {
        RandomAccessFile(file, "r").use { f ->
            val head = ByteArray(32)
            val n = f.read(head)
            when {
                n >= 6 && head.ascii(0, 4) == "GIF8" -> gifFrames(f) > 1
                n >= 8 && head.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE) -> pngAnimated(f)
                n >= 21 && head.ascii(0, 4) == "RIFF" && head.ascii(8, 4) == "WEBP" && head.ascii(12, 4) == "VP8X" ->
                    (head[20].toInt() and 0x02) != 0
                else -> false
            }
        }
    }.getOrDefault(false)

    private fun ByteArray.ascii(at: Int, len: Int) = String(this, at, len, Charsets.ISO_8859_1)

    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    private fun pngAnimated(f: RandomAccessFile): Boolean {
        var pos = 8L
        val len = f.length()
        val hdr = ByteArray(8)
        var chunks = 0
        while (pos + 8 <= len && chunks++ < 4096) {
            f.seek(pos)
            f.readFully(hdr)
            val size = ((hdr[0].toLong() and 0xFF) shl 24) or ((hdr[1].toLong() and 0xFF) shl 16) or
                ((hdr[2].toLong() and 0xFF) shl 8) or (hdr[3].toLong() and 0xFF)
            when (hdr.ascii(4, 4)) {
                "acTL" -> return true
                "IDAT", "IEND" -> return false
            }
            pos += 12 + size
        }
        return false
    }

    /** Image descriptors counted up to 2 by walking the GIF blocks. */
    private fun gifFrames(f: RandomAccessFile): Int {
        f.seek(10)
        val packed = f.read()
        if (packed < 0) return 0
        var pos = 13L
        if (packed and 0x80 != 0) pos += 3L * (1 shl ((packed and 0x07) + 1))
        var frames = 0
        var guard = 0
        while (guard++ < 1_000_000) {
            f.seek(pos)
            when (f.read()) {
                0x2C -> {
                    if (++frames > 1) return frames
                    f.seek(pos + 9)
                    val local = f.read()
                    if (local < 0) return frames
                    pos += 10
                    if (local and 0x80 != 0) pos += 3L * (1 shl ((local and 0x07) + 1))
                    pos += 1 // LZW minimum code size
                    pos = skipSubBlocks(f, pos) ?: return frames
                }
                0x21 -> pos = skipSubBlocks(f, pos + 2) ?: return frames
                else -> return frames // 0x3B trailer, or anything unexpected
            }
        }
        return frames
    }

    private fun skipSubBlocks(f: RandomAccessFile, start: Long): Long? {
        var pos = start
        while (true) {
            f.seek(pos)
            val size = f.read()
            if (size < 0) return null
            pos += 1 + size
            if (size == 0) return pos
        }
    }
}
