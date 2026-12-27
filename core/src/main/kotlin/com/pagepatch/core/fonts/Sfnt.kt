package com.pagepatch.core.fonts

/**
 * The parts of fontkit 2.0.4's TTFFont that the reference's FontkitProgram reads from a TrueType program:
 * maxp, head, hhea/hmtx, loca/glyf outlines (TTFGlyph), cmap lookup (CmapProcessor) and post names. Tables
 * are read when first used, as fontkit does, so a broken table fails only the call that needs it.
 */
class SfntFont(private val b: ByteArray) {
    private class Table(val offset: Int, val length: Int)
    private val tables = HashMap<String, Table>()

    init {
        val tag = String(b, 0, minOf(4, b.size), Charsets.ISO_8859_1)
        if (tag != "true" && tag != "OTTO" && tag != "\u0000\u0001\u0000\u0000") throw IllegalArgumentException("Unknown font format")
        val n = u16(4)
        for (i in 0 until n) {
            val at = 12 + 16 * i
            tables[String(b, at, 4, Charsets.ISO_8859_1)] = Table(u32(at + 8).toInt(), u32(at + 12).toInt())
        }
    }

    fun has(tag: String) = tables.containsKey(tag)

    private fun check(at: Int, n: Int) { if (at < 0 || at + n > b.size) throw IndexOutOfBoundsException("Offset is outside the bounds of the DataView") }
    private fun u8(at: Int): Int { check(at, 1); return b[at].toInt() and 0xff }
    private fun i8(at: Int): Int { check(at, 1); return b[at].toInt() }
    private fun u16(at: Int): Int { check(at, 2); return ((b[at].toInt() and 0xff) shl 8) or (b[at + 1].toInt() and 0xff) }
    private fun i16(at: Int): Int = u16(at).toShort().toInt()
    private fun u32(at: Int): Long { check(at, 4); return (u16(at).toLong() shl 16) or u16(at + 2).toLong() }
    private fun table(tag: String): Table = tables[tag] ?: throw IllegalStateException("The font has no $tag table")

    val numGlyphs: Int by lazy { u16(table("maxp").offset + 4) }
    val unitsPerEm: Int by lazy { u16(table("head").offset + 18) }
    private val indexToLocFormat: Int by lazy { i16(table("head").offset + 50) }
    private val numberOfMetrics: Int by lazy { u16(table("hhea").offset + 34) }

    /** loca offsets: the whole table, as restructure reads an array without a length. */
    private val loca: LongArray? by lazy {
        val t = tables["loca"] ?: return@lazy null
        when (indexToLocFormat) {
            0 -> LongArray(t.length / 2) { u16(t.offset + 2 * it).toLong() shl 1 }
            1 -> LongArray(t.length / 4) { u32(t.offset + 4 * it) }
            else -> throw IllegalArgumentException("Unknown version $indexToLocFormat")
        }
    }

    /** hmtx advance as Glyph._getTableMetrics reads it: past the metrics, the last advance. */
    fun advanceWidth(gid: Int): Int {
        val t = table("hmtx")
        val n = numberOfMetrics
        if (gid < n) return u16(t.offset + 4 * gid)
        return if (n > 0) u16(t.offset + 4 * (n - 1)) else 0
    }

    class Point(val onCurve: Boolean, val endContour: Boolean, val x: Double, val y: Double)

    private class Component(val glyphID: Int, val dx: Int, val dy: Int, val scaleX: Double, val scaleY: Double, val scale01: Double, val scale10: Double)

    private fun f2dot14(at: Int): Double = ((u8(at) shl 24) or (u8(at + 1) shl 16)) / 1073741824.0

    /** TTFGlyph._getContours: a composite glyph's components are transformed into its own points. */
    private fun contours(gid: Int, depth: Int = 0): List<List<Point>> {
        val offsets = loca ?: return emptyList()
        val glyfPos = offsets.getOrNull(gid)
        val nextPos = offsets.getOrNull(gid + 1)
        if (glyfPos == nextPos) return emptyList()
        val glyf = table("glyf")
        var p = glyf.offset + (glyfPos ?: 0).toInt()
        // fontkit's subsetter (and pdf-lib's, which uses it) writes a short loca without padding glyphs, so an
        // odd start is rounded down a byte. Unlike fontkit, read such a glyph from the next byte.
        if (indexToLocFormat == 0 && !plausibleGlyph(p) && plausibleGlyph(p + 1)) p++
        val numberOfContours = i16(p)
        p += 10
        val points = ArrayList<Point>()
        if (numberOfContours > 0) {
            val ends = IntArray(numberOfContours) { u16(p + 2 * it) }
            p += 2 * numberOfContours
            val instructions = u16(p)
            p += 2 + instructions
            check(p - instructions, instructions)
            val numCoords = ends[ends.size - 1] + 1
            val flags = ArrayList<Int>()
            while (flags.size < numCoords) {
                val flag = u8(p++)
                flags.add(flag)
                if (flag and 8 != 0) {
                    val count = u8(p++)
                    repeat(count) { flags.add(flag) }
                }
            }
            val xs = IntArray(flags.size)
            var px = 0
            for (i in flags.indices) {
                px = coord(p, px, flags[i] and 2 != 0, flags[i] and 16 != 0).also { p = it.second }.first
                xs[i] = px
            }
            var py = 0
            for (i in flags.indices) {
                py = coord(p, py, flags[i] and 4 != 0, flags[i] and 32 != 0).also { p = it.second }.first
                points.add(Point(flags[i] and 1 != 0, ends.contains(i), xs[i].toDouble(), py.toDouble()))
            }
        } else if (numberOfContours < 0) {
            val components = ArrayList<Component>()
            var flags = 32
            while (flags and 32 != 0) {
                flags = u16(p)
                val glyphID = u16(p + 2)
                p += 4
                val dx: Int
                val dy: Int
                if (flags and 1 != 0) { dx = i16(p); dy = i16(p + 2); p += 4 } else { dx = i8(p); dy = i8(p + 1); p += 2 }
                var sx = 1.0; var sy = 1.0; var s01 = 0.0; var s10 = 0.0
                if (flags and 8 != 0) { sx = f2dot14(p); sy = sx; p += 2 }
                else if (flags and 64 != 0) { sx = f2dot14(p); sy = f2dot14(p + 2); p += 4 }
                else if (flags and 128 != 0) { sx = f2dot14(p); s01 = f2dot14(p + 2); s10 = f2dot14(p + 4); sy = f2dot14(p + 6); p += 8 }
                components.add(Component(glyphID, dx, dy, sx, sy, s01, s10))
            }
            // fontkit recurses without a limit; a cycle would overflow its stack, as it does here.
            if (depth > 64) throw IllegalStateException("Maximum call stack size exceeded")
            for (c in components) {
                for (contour in contours(c.glyphID, depth + 1)) for (pt in contour) {
                    points.add(Point(pt.onCurve, pt.endContour, pt.x * c.scaleX + pt.y * c.scale01 + c.dx, pt.y * c.scaleY + pt.x * c.scale10 + c.dy))
                }
            }
        }
        val out = ArrayList<List<Point>>()
        var cur = ArrayList<Point>()
        for (pt in points) {
            cur.add(pt)
            if (pt.endContour) {
                out.add(cur)
                cur = ArrayList()
            }
        }
        return out
    }

    private val maxContours: Int? by lazy { tables["maxp"]?.takeIf { it.length >= 10 && u32(it.offset) == 0x10000L }?.let { u16(it.offset + 8) } }

    /** A glyph header at [at]: a contour count maxp allows and an ordered bounding box. */
    private fun plausibleGlyph(at: Int): Boolean {
        if (at < 0 || at + 10 > b.size) return false
        val n = i16(at)
        if (n < -1 || n > (maxContours ?: Short.MAX_VALUE.toInt())) return false
        return i16(at + 2) <= i16(at + 6) && i16(at + 4) <= i16(at + 8)
    }

    /** TTFGlyph._parseGlyphCoord: the new value and the next read position. */
    private fun coord(at: Int, prev: Int, short: Boolean, same: Boolean): Pair<Int, Int> = when {
        short -> { val v = u8(at); (if (same) v else -v) + prev to at + 1 }
        same -> prev to at
        else -> prev + i16(at) to at + 2
    }

    /** TTFGlyph._getPath in font units, as fontkit path commands (quadratic curves kept). */
    fun path(gid: Int): List<Pair<String, DoubleArray>> {
        val out = ArrayList<Pair<String, DoubleArray>>()
        for (contour in contours(gid)) {
            var firstPt = contour[0]
            val lastPt = contour[contour.size - 1]
            var start = 0
            var curvePt: Point?
            if (firstPt.onCurve) {
                curvePt = null
                start = 1
            } else {
                firstPt = if (lastPt.onCurve) lastPt else Point(false, false, (firstPt.x + lastPt.x) / 2, (firstPt.y + lastPt.y) / 2)
                curvePt = firstPt
            }
            out.add("moveTo" to doubleArrayOf(firstPt.x, firstPt.y))
            for (j in start until contour.size) {
                val pt = contour[j]
                val prevPt = if (j == 0) firstPt else contour[j - 1]
                if (prevPt.onCurve && pt.onCurve) out.add("lineTo" to doubleArrayOf(pt.x, pt.y))
                else if (prevPt.onCurve && !pt.onCurve) curvePt = pt
                else if (!prevPt.onCurve && !pt.onCurve) {
                    out.add("quadraticCurveTo" to doubleArrayOf(prevPt.x, prevPt.y, (prevPt.x + pt.x) / 2, (prevPt.y + pt.y) / 2))
                    curvePt = pt
                } else {
                    val c = curvePt!!
                    out.add("quadraticCurveTo" to doubleArrayOf(c.x, c.y, pt.x, pt.y))
                    curvePt = null
                }
            }
            curvePt?.let { out.add("quadraticCurveTo" to doubleArrayOf(it.x, it.y, firstPt.x, firstPt.y)) }
            out.add("closePath" to DoubleArray(0))
        }
        return out
    }

    private val postNames: (Int) -> String? by lazy {
        val t = tables["post"] ?: return@lazy { _: Int -> null }
        val version = u32(t.offset)
        when (version) {
            0x00010000L -> { gid: Int -> SfntData.STANDARD_NAMES.getOrNull(gid) }
            0x00020000L -> {
                val n = u16(t.offset + 32)
                val index = IntArray(n) { u16(t.offset + 34 + 2 * it) }
                val names = ArrayList<String>()
                var p = t.offset + 34 + 2 * n
                val end = t.offset + t.length
                while (p < end) {
                    val len = u8(p)
                    check(p + 1, len)
                    names.add(String(b, p + 1, len, Charsets.ISO_8859_1))
                    p += 1 + len
                }
                val lookup = { gid: Int ->
                    val id = index.getOrNull(gid)
                    when {
                        id == null -> null
                        id < SfntData.STANDARD_NAMES.size -> SfntData.STANDARD_NAMES[id]
                        else -> names.getOrNull(id - SfntData.STANDARD_NAMES.size)
                    }
                }
                lookup
            }
            0x00025000L -> {
                val n = u16(t.offset + 32)
                val offs = IntArray(n) { i8(t.offset + 34 + it) }
                val lookup = { gid: Int -> offs.getOrNull(gid)?.let { SfntData.STANDARD_NAMES.getOrNull(gid + it) } }
                lookup
            }
            0x00040000L -> {
                val map = LongArray(numGlyphs) { u32(t.offset + 32 + 4 * it) }
                val lookup = { gid: Int -> map.getOrNull(gid)?.let { (it.toInt() and 0xffff).toChar().toString() } }
                lookup
            }
            else -> { _: Int -> null }
        }
    }

    /** Glyph._getName, or null. */
    fun glyphName(gid: Int): String? = postNames(gid)

    private fun fixed32(at: Int): Double = u32(at).toInt() / 65536.0

    /** hhea ascent and descent, head's bbox and macStyle, post's italic angle and fixed pitch, as fontkit's getters read them. */
    val ascent: Int by lazy { i16(table("hhea").offset + 4) }
    val descent: Int by lazy { i16(table("hhea").offset + 6) }
    val lineGap: Int by lazy { i16(table("hhea").offset + 8) }
    val bbox: IntArray by lazy { val h = table("head").offset; intArrayOf(i16(h + 36), i16(h + 38), i16(h + 40), i16(h + 42)) }
    val macStyle: Int by lazy { u16(table("head").offset + 44) }
    val italicAngle: Double by lazy { fixed32(table("post").offset + 4) }
    val isFixedPitch: Long by lazy { u32(table("post").offset + 12) }

    /** The OS/2 fields the reference reads; null without an OS/2 table. */
    class Os2(
        val version: Int, val usWeightClass: Int, val fsType: Int, val sFamilyClass: Int, val panose: IntArray, val fsSelection: Int,
        val xHeight: Int, val capHeight: Int,
    )

    val os2: Os2? by lazy {
        val t = tables["OS/2"] ?: return@lazy null
        val o = t.offset
        val version = u16(o)
        // Version 0 has no xHeight/capHeight; fontkit then reads them as undefined, which the getters pass on.
        Os2(version, u16(o + 4), u16(o + 8), i16(o + 30), IntArray(10) { u8(o + 32 + it) }, u16(o + 62),
            if (version >= 2) i16(o + 86) else 0, if (version >= 2) i16(o + 88) else 0)
    }

    /** fontkit's xHeight and capHeight getters. */
    val xHeight: Int get() = os2?.xHeight ?: 0
    val capHeight: Int get() = os2?.capHeight ?: ascent

    /** Name records by key and language, in fontkit's NameTable.process order. */
    private val names: Map<String, LinkedHashMap<String, String>> by lazy {
        val t = tables["name"] ?: return@lazy emptyMap()
        val o = t.offset
        val version = u16(o)
        val count = u16(o + 2)
        val stringOffset = o + u16(o + 4)
        val langTags = if (version == 1) {
            val n = u16(o + 6 + 12 * count)
            List(n) { i -> val at = o + 8 + 12 * count + 4 * i; decodeUtf16(stringOffset + u16(at + 2), u16(at)) }
        } else null
        val out = LinkedHashMap<String, LinkedHashMap<String, String>>()
        for (i in 0 until count) {
            val r = o + 6 + 12 * i
            val platformID = u16(r); val encodingID = u16(r + 2); val languageID = u16(r + 4); val nameID = u16(r + 6)
            val length = u16(r + 8); val offset = u16(r + 10)
            val langs = when (platformID) { 1 -> SfntData.LANG1; 3 -> SfntData.LANG3; 0, 2 -> emptyMap(); else -> throw IllegalStateException("Cannot read properties of undefined (reading '$languageID')") }
            var language = langs[languageID]
            if (language == null && langTags != null && languageID >= 0x8000) language = langTags.getOrNull(languageID - 0x8000)
            if (language == null) language = "$platformID-$languageID"
            if (nameID >= 256) continue
            val key = NAME_KEYS.getOrNull(nameID) ?: nameID.toString()
            val text = decodeName(stringOffset + offset, length, encodingName(platformID, encodingID, languageID))
            out.getOrPut(key) { LinkedHashMap() }[language] = text
        }
        out
    }

    private fun decodeUtf16(at: Int, length: Int): String {
        check(at, length)
        return String(b, at, length - length % 2, Charsets.UTF_16BE)
    }

    /** restructure's String decoding: UTF-16BE, the Mac single-byte maps, otherwise Latin-1 (other legacy encodings are not ported). */
    private fun decodeName(at: Int, length: Int, encoding: String?): String {
        check(at, length)
        if (encoding == "utf-16be") return decodeUtf16(at, length)
        val high = encoding?.let { SfntData.HIGH_CHARS[it] }
        return buildString {
            for (k in 0 until length) {
                val c = b[at + k].toInt() and 0xff
                append(if (c >= 0x80 && high != null && c - 0x80 < high.length) high[c - 0x80] else c.toChar())
            }
        }
    }

    /** TTFFont.getName: English first, then any language. */
    fun name(key: String): String? {
        val r = names[key] ?: return null
        return r["en"]?.takeIf { it.isNotEmpty() } ?: r.values.firstOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** CmapProcessor.getCharacterSet. */
    fun characterSet(): IntArray {
        val c = cmap
        val at = c.offset
        val out = ArrayList<Int>()
        when (c.format) {
            0 -> for (i in 0 until 256) out.add(i)
            4 -> {
                val segCount = u16(at + 6) shr 1
                for (i in 0 until segCount) {
                    val end = u16(at + 14 + 2 * i)
                    val start = u16(at + 16 + 2 * segCount + 2 * i)
                    for (cp in start..end) out.add(cp)
                }
            }
            6 -> { val first = u16(at + 6); for (i in 0 until u16(at + 8)) out.add(first + i) }
            12, 13 -> {
                val n = u32(at + 12).toInt()
                for (i in 0 until n) { val g = at + 16 + 12 * i; for (cp in u32(g)..u32(g + 4)) out.add(cp.toInt()) }
            }
            8 -> throw UnsupportedOperationException("TODO: cmap format 8")
            14 -> throw UnsupportedOperationException("TODO: cmap format 14")
            else -> throw IllegalStateException("Unknown cmap format ${c.format}")
        }
        return out.toIntArray()
    }

    /** cmap coverage as sorted [first, last] pairs, as lookup.ts's `coverage` builds it. */
    fun coverage(): IntArray {
        val c = cmap
        if (c.format == 12 || c.format == 13) {
            val n = u32(c.offset + 12).toInt()
            val groups = (0 until n).map { val g = c.offset + 16 + 12 * it; u32(g) to u32(g + 4) }.sortedBy { it.first }
            val out = ArrayList<Long>()
            for ((start, end) in groups) {
                if (out.isNotEmpty() && out.last() >= start - 1) out[out.size - 1] = maxOf(out.last(), end) else { out.add(start); out.add(end) }
            }
            return IntArray(out.size) { out[it].toInt() }
        }
        val cps = characterSet().distinct().sorted()
        val out = ArrayList<Int>()
        for (cp in cps) if (out.isNotEmpty() && out.last() == cp - 1) out[out.size - 1] = cp else { out.add(cp); out.add(cp) }
        return out.toIntArray()
    }

    fun hasGlyphForCodePoint(cp: Int) = glyphForCodePoint(cp) != 0

    /** Raw table bytes, for the subsetter. */
    fun tableBytes(tag: String): ByteArray? = tables[tag]?.let { t -> check(t.offset, t.length); b.copyOfRange(t.offset, t.offset + t.length) }

    /** A glyph's glyf data, as TTFSubset copies it; empty for a glyph without outline. */
    fun glyfBytes(gid: Int): ByteArray {
        val offsets = loca ?: return ByteArray(0)
        val cur = offsets.getOrNull(gid) ?: return ByteArray(0)
        val next = offsets.getOrNull(gid + 1) ?: return ByteArray(0)
        val at = table("glyf").offset + cur.toInt()
        val n = (next - cur).toInt()
        if (n <= 0) return ByteArray(0)
        check(at, n)
        return b.copyOfRange(at, at + n)
    }

    /** Components of a composite glyph: (glyph ID, offset of that ID inside the glyph's data). */
    fun components(gid: Int): List<Pair<Int, Int>> {
        val data = glyfBytes(gid)
        if (data.size < 10 || ((data[0].toInt() shl 8) or (data[1].toInt() and 0xff)).toShort() >= 0) return emptyList()
        val out = ArrayList<Pair<Int, Int>>()
        var p = 10
        var flags = 32
        while (flags and 32 != 0) {
            flags = ((data[p].toInt() and 0xff) shl 8) or (data[p + 1].toInt() and 0xff)
            out.add((((data[p + 2].toInt() and 0xff) shl 8) or (data[p + 3].toInt() and 0xff)) to p + 2)
            p += 4 + (if (flags and 1 != 0) 4 else 2) + when { flags and 8 != 0 -> 2; flags and 64 != 0 -> 4; flags and 128 != 0 -> 8; else -> 0 }
        }
        return out
    }

    /** hmtx left side bearing of a glyph. */
    fun leftBearing(gid: Int): Int {
        val t = table("hmtx")
        val n = numberOfMetrics
        return if (gid < n) i16(t.offset + 4 * gid + 2) else { val at = t.offset + 4 * n + 2 * (gid - n); if (at + 2 <= t.offset + t.length) i16(at) else 0 }
    }

    val locaVersion: Int get() = indexToLocFormat

    companion object {
        private val NAME_KEYS = listOf(
            "copyright", "fontFamily", "fontSubfamily", "uniqueSubfamily", "fullName", "version", "postscriptName", "trademark",
            "manufacturer", "designer", "description", "vendorURL", "designerURL", "license", "licenseURL", null, "preferredFamily",
            "preferredSubfamily", "compatibleFull", "sampleText", "postscriptCIDFontName", "wwsFamilyName", "wwsSubfamilyName",
        )

        /** Offsets of the faces of a .ttc/.otc collection; null for a single font. */
        fun collectionOffsets(b: ByteArray): IntArray? {
            if (b.size < 12 || String(b, 0, 4, Charsets.ISO_8859_1) != "ttcf") return null
            fun u32(at: Int) = ((b[at].toLong() and 0xff) shl 24) or ((b[at + 1].toLong() and 0xff) shl 16) or ((b[at + 2].toLong() and 0xff) shl 8) or (b[at + 3].toLong() and 0xff)
            return IntArray(u32(8).toInt()) { u32(12 + 4 * it).toInt() }
        }

        /** One face of a collection as a standalone sfnt (table directory plus its tables), as lookup.ts's extractSfnt. */
        fun extractSfnt(buf: ByteArray, face: Int): ByteArray {
            fun u16(at: Int) = ((buf[at].toInt() and 0xff) shl 8) or (buf[at + 1].toInt() and 0xff)
            fun u32(at: Int) = ((buf[at].toLong() and 0xff) shl 24) or ((buf[at + 1].toLong() and 0xff) shl 16) or ((buf[at + 2].toLong() and 0xff) shl 8) or (buf[at + 3].toLong() and 0xff)
            val at = u32(12 + 4 * face).toInt()
            val n = u16(at + 4)
            val head = 12 + 16 * n
            val tables = List(n) { i -> u32(at + 12 + 16 * i + 8).toInt() to u32(at + 12 + 16 * i + 12).toInt() }
            val out = ByteArray(tables.fold(head) { sum, t -> sum + ((t.second + 3) and 3.inv()) })
            System.arraycopy(buf, at, out, 0, head)
            var pos = head
            tables.forEachIndexed { i, (off, len) ->
                System.arraycopy(buf, off, out, pos, len)
                val o = 12 + 16 * i + 8
                out[o] = (pos ushr 24).toByte(); out[o + 1] = (pos ushr 16).toByte(); out[o + 2] = (pos ushr 8).toByte(); out[o + 3] = pos.toByte()
                pos += (len + 3) and 3.inv()
            }
            return out
        }
    }

    private class Cmap(val offset: Int, val format: Int, val encoding: Map<Int, Int>?)

    /** CmapProcessor's choice: a Unicode subtable, otherwise the last one with a code map. */
    private val cmap: Cmap by lazy {
        val t = table("cmap")
        val n = u16(t.offset + 2)
        val entries = (0 until n).map { i -> Triple(u16(t.offset + 4 + 8 * i), u16(t.offset + 6 + 8 * i), t.offset + u32(t.offset + 8 + 8 * i).toInt()) }
        val order = listOf(3 to 10, 0 to 6, 0 to 4, 3 to 1, 0 to 3, 0 to 2, 0 to 1, 0 to 0)
        for ((pid, eid) in order) entries.firstOrNull { it.first == pid && it.second == eid }?.let { return@lazy Cmap(it.third, u16(it.third), null) }
        var found: Cmap? = null
        for ((pid, eid, at) in entries) {
            val format = u16(at)
            val language = when (format) { 8, 10, 12, 13 -> u32(at + 8).toInt(); 14 -> 0; else -> u16(at + 4) }
            val enc = encodingName(pid, eid, language - 1)
            val mapping = enc?.let { encodingMapping(it) }
            if (mapping != null) found = Cmap(at, format, mapping)
        }
        found ?: throw IllegalStateException("Could not find a supported cmap table")
    }

    private fun encodingName(platformID: Int, encodingID: Int, languageID: Int): String? {
        if (platformID == 1) SfntData.MAC_LANGUAGE_ENCODINGS[languageID]?.let { return it }
        val row = SfntData.ENCODINGS.getOrNull(platformID) ?: throw IllegalStateException("Cannot read properties of undefined (reading '$encodingID')")
        return row.getOrNull(encodingID)
    }

    private fun encodingMapping(name: String): Map<Int, Int>? {
        val chars = SfntData.HIGH_CHARS[name] ?: return null
        val res = HashMap<Int, Int>()
        for (i in chars.indices) res[chars[i].code] = 0x80 + i
        return res
    }

    /** CmapProcessor.lookup: the glyph for a code point, 0 when there is none. */
    fun glyphForCodePoint(codePoint: Int): Int {
        val c = cmap
        val cp = c.encoding?.let { it[codePoint]?.takeIf { v -> v != 0 } ?: codePoint } ?: codePoint
        val at = c.offset
        when (c.format) {
            0 -> return if (cp in 0 until 256) u8(at + 6 + cp) else 0
            4 -> {
                val length = u16(at + 2)
                val segCount = u16(at + 6) shr 1
                val endCode = at + 14
                val startCode = endCode + 2 * segCount + 2
                val idDelta = startCode + 2 * segCount
                val idRangeOffset = idDelta + 2 * segCount
                val glyphIndexArray = idRangeOffset + 2 * segCount
                val glyphCount = (length - (glyphIndexArray - at)) / 2
                var min = 0
                var max = segCount - 1
                while (min <= max) {
                    val mid = (min + max) shr 1
                    if (cp < u16(startCode + 2 * mid)) max = mid - 1
                    else if (cp > u16(endCode + 2 * mid)) min = mid + 1
                    else {
                        val rangeOffset = u16(idRangeOffset + 2 * mid)
                        var gid: Int
                        if (rangeOffset == 0) gid = cp + i16(idDelta + 2 * mid)
                        else {
                            val index = rangeOffset / 2 + (cp - u16(startCode + 2 * mid)) - (segCount - mid)
                            gid = if (index in 0 until glyphCount) u16(glyphIndexArray + 2 * index) else 0
                            if (gid != 0) gid += i16(idDelta + 2 * mid)
                        }
                        return gid and 0xffff
                    }
                }
                return 0
            }
            6 -> {
                val first = u16(at + 6)
                val count = u16(at + 8)
                val i = cp - first
                return if (i in 0 until count) u16(at + 10 + 2 * i) else 0
            }
            10 -> {
                // fontkit sizes this array by a field that does not exist ('numChars'); restructure then reads any
                // index from 0 up, bounded only by the font data.
                val i = cp - u32(at + 12).toInt()
                return if (i < 0) 0 else u16(at + 20 + 2 * i)
            }
            12, 13 -> {
                val nGroups = u32(at + 12).toInt()
                var min = 0
                var max = nGroups - 1
                while (min <= max) {
                    val mid = (min + max) shr 1
                    val g = at + 16 + 12 * mid
                    val start = u32(g)
                    val end = u32(g + 4)
                    if (cp < start) max = mid - 1
                    else if (cp > end) min = mid + 1
                    else return if (c.format == 12) (u32(g + 8) + (cp - start)).toInt() else u32(g + 8).toInt()
                }
                return 0
            }
            8 -> throw UnsupportedOperationException("TODO: cmap format 8")
            14 -> throw UnsupportedOperationException("TODO: cmap format 14")
            else -> throw IllegalStateException("Unknown cmap format ${c.format}")
        }
    }
}
