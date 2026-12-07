package com.hentaipark.hentai_park.comic.core

/** A region map that does not satisfy the contract. Message is generic: it never echoes the input. */
class RegionFormatException(message: String) : IllegalArgumentException(message)

/**
 * Region <-> StandardMessageCodec map (SPEC §5). [fromMap] treats its input as hostile (it also reads regions from
 * the Dart cache files): every field is type- and range-checked, sizes are capped before anything is allocated, and
 * the only exception it throws is [RegionFormatException].
 */
object RegionCodec {
    const val MAX_COORD = 1 shl 16
    const val MAX_LINES = 64
    const val MAX_POLYGON = 512
    const val MAX_TEXT = ComicPipeline.MAX_TEXT
    const val MAX_REGIONS = ComicPipeline.MAX_REGIONS
    const val MAX_ID = 1_000_000

    fun toMap(r: Region): Map<String, Any?> = linkedMapOf(
        "id" to r.id,
        "kind" to r.kind.wire,
        "box" to boxList(r.box),
        "bubble" to r.bubble?.let(::boxList),
        "lines" to r.lines.map(::boxList),
        "polygon" to r.polygon?.map { it.toDouble() },
        "vertical" to r.vertical,
        "angle" to r.angle.toDouble(),
        "text" to r.text,
        "conf" to r.conf.toDouble(),
        "paper" to r.paper,
        "ink" to r.ink,
        "read" to r.read.wire,
    )

    fun toMapList(regions: List<Region>): List<Map<String, Any?>> = regions.map(::toMap)

    /** Validated region; coordinates must lie in 0..[MAX_COORD]. */
    fun fromMap(m: Map<*, *>): Region = fromMap(m, MAX_COORD, MAX_COORD)

    /** Validated region whose boxes are clamped to a [width] × [height] page (a box left empty is rejected). */
    fun fromMap(m: Map<*, *>, width: Int, height: Int): Region = guard {
        if (m.size > 32) fail("too many fields")
        val w = width.coerceIn(1, MAX_COORD); val h = height.coerceIn(1, MAX_COORD)
        val id = int(m["id"], "id", 0, MAX_ID)
        val kind = RegionKind.fromWire(m["kind"] as? String) ?: fail("kind")
        val box = box(m["box"], "box", w, h) ?: fail("box")
        val bubble = m["bubble"]?.let { box(it, "bubble", w, h) }
        val linesRaw = m["lines"]
        val lines = when (linesRaw) {
            null -> emptyList()
            is List<*> -> {
                if (linesRaw.size > MAX_LINES) fail("lines")
                linesRaw.mapNotNull { box(it, "lines", w, h) }
            }
            else -> fail("lines")
        }
        val polygon = when (val p = m["polygon"]) {
            null -> null
            is List<*> -> {
                if (p.size > MAX_POLYGON || p.size % 2 != 0) fail("polygon")
                FloatArray(p.size) { i -> num(p[i], "polygon").toFloat().coerceIn(0f, MAX_COORD.toFloat()) }
            }
            is DoubleArray -> {
                if (p.size > MAX_POLYGON || p.size % 2 != 0) fail("polygon")
                FloatArray(p.size) { i -> num(p[i], "polygon").toFloat().coerceIn(0f, MAX_COORD.toFloat()) }
            }
            else -> fail("polygon")
        }
        val vertical = (m["vertical"] ?: false) as? Boolean ?: fail("vertical")
        val angle = num(m["angle"] ?: 0.0, "angle")
        if (angle < -180.0 || angle > 180.0) fail("angle")
        val text = (m["text"] ?: "") as? String ?: fail("text")
        if (text.length > MAX_TEXT) fail("text")
        val conf = num(m["conf"] ?: 0.0, "conf")
        if (conf < 0.0 || conf > 1.0) fail("conf")
        val paper = color(m["paper"], "paper")
        val ink = color(m["ink"], "ink")
        val read = ReadState.fromWire(m["read"] as? String) ?: fail("read")
        Region(id, kind, box, bubble, lines, vertical, angle.toFloat(), text, conf.toFloat(), paper, ink, read, polygon)
    }

    /**
     * A list of region maps (from the channel or a cache file): at most [MAX_REGIONS], ids unique. Invalid entries throw
     * [RegionFormatException] for the whole list.
     */
    fun fromList(raw: Any?, width: Int, height: Int): List<Region> = guard {
        val list = raw as? List<*> ?: fail("regions")
        if (list.size > MAX_REGIONS) fail("too many regions")
        val ids = HashSet<Int>()
        list.map { e ->
            val r = fromMap(e as? Map<*, *> ?: fail("region"), width, height)
            if (!ids.add(r.id)) fail("duplicate id")
            r
        }
    }

    /** The `translation` field of a render region map: null when absent, capped at [MAX_TEXT]. */
    fun translationOf(m: Map<*, *>): String? = guard {
        when (val t = m["translation"]) {
            null -> null
            is String -> if (t.length > MAX_TEXT) fail("translation") else t
            else -> fail("translation")
        }
    }

    private fun boxList(b: Box) = listOf(b.l, b.t, b.r, b.b)

    private fun fail(what: String): Nothing = throw RegionFormatException("invalid region: $what")

    /** Anything unexpected inside the decoder (never expected) is reported as a format error, not leaked. */
    private inline fun <T> guard(block: () -> T): T = try {
        block()
    } catch (e: RegionFormatException) {
        throw e
    } catch (e: RuntimeException) {
        throw RegionFormatException("invalid region")
    } catch (e: StackOverflowError) {
        throw RegionFormatException("invalid region")
    }

    private fun num(v: Any?, what: String): Double {
        val d = when (v) {
            is Int -> v.toDouble()
            is Long -> v.toDouble()
            is Double -> v
            is Float -> v.toDouble()
            else -> fail(what)
        }
        if (!d.isFinite()) fail(what)
        return d
    }

    private fun int(v: Any?, what: String, min: Int, max: Int): Int {
        val l = when (v) {
            is Int -> v.toLong()
            is Long -> v
            else -> fail(what)
        }
        if (l < min || l > max) fail(what)
        return l.toInt()
    }

    /** ARGB as a signed Int (Kotlin side) or an unsigned 32-bit value (Dart int > 2^31). */
    private fun color(v: Any?, what: String): Int? = when (v) {
        null -> null
        is Int -> v
        is Long -> if (v in Int.MIN_VALUE.toLong()..0xFFFFFFFFL) v.toInt() else fail(what)
        else -> fail(what)
    }

    /** [l, t, r, b] of numbers; clamped to the page; null when it is empty after the clamp. */
    private fun box(v: Any?, what: String, w: Int, h: Int): Box? {
        val list = v as? List<*> ?: fail(what)
        if (list.size != 4) fail(what)
        val c = IntArray(4)
        for (i in 0 until 4) {
            val d = num(list[i], what)
            if (d < -MAX_COORD || d > 2.0 * MAX_COORD) fail(what)
            c[i] = d.toInt()
        }
        if (c[2] < c[0] || c[3] < c[1]) fail(what)
        val b = Box(c[0], c[1], c[2], c[3]).clamp(w, h)
        return if (b.isEmpty) null else b
    }
}
