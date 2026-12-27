package com.pagepatch.core.fonts

import java.io.ByteArrayOutputStream

/**
 * @pdf-lib/fontkit 1.1.1's TTFSubset: glyph 0 first, then glyphs in the order they are included; composite
 * glyphs pull their components in while encoding. The program keeps head, hhea, loca, maxp, cvt, prep, glyf,
 * hmtx and fpgm, in that order, with zero checksums, as that subsetter writes it. Glyphs are padded to an even length.
 */
class TtfSubset(private val font: SfntFont) {
    val glyphs = ArrayList<Int>()
    private val mapping = HashMap<Int, Int>()

    init { includeGlyph(0) }

    /** The glyph's ID in the subset. */
    fun includeGlyph(gid: Int): Int = mapping.getOrPut(gid) { glyphs.add(gid); glyphs.size - 1 }

    fun encode(): ByteArray {
        val glyf = ArrayList<ByteArray>()
        val offsets = ArrayList<Long>()
        val metrics = ArrayList<Pair<Int, Int>>()
        var offset = 0L
        var i = 0
        while (i < glyphs.size) {
            val gid = glyphs[i++]
            var buffer = font.glyfBytes(gid)
            val components = font.components(gid)
            if (components.isNotEmpty()) {
                buffer = buffer.copyOf()
                for ((componentId, pos) in components) {
                    val id = includeGlyph(componentId)
                    buffer[pos] = (id shr 8).toByte()
                    buffer[pos + 1] = id.toByte()
                }
            }
            // fontkit leaves odd lengths, and a short loca then stores the next glyph's start a byte low. Unlike
            // fontkit, pad to an even length so every viewer finds the glyph.
            if (buffer.size % 2 != 0) buffer = buffer.copyOf(buffer.size + 1)
            glyf.add(buffer)
            offsets.add(offset)
            metrics.add(font.advanceWidth(gid) to font.leftBearing(gid))
            offset += buffer.size
        }
        offsets.add(offset)
        val locaVersion = if (offsets.last() > 0xffff) 1 else 0

        fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
        fun u32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        fun patched(tag: String, length: Int?, at: Int, value: ByteArray): ByteArray? {
            val raw = font.tableBytes(tag) ?: return null
            val t = if (length != null && raw.size > length) raw.copyOf(length) else raw
            System.arraycopy(value, 0, t, at, value.size)
            return t
        }
        val maxpRaw = font.tableBytes("maxp")!!
        val maxpLength = if (maxpRaw.size >= 4 && maxpRaw[1].toInt() == 0 && maxpRaw[0].toInt() == 0 && maxpRaw[2].toInt() == 0x50) 6 else 32
        val loca = ByteArrayOutputStream().also { out -> for (o in offsets) out.write(if (locaVersion == 0) u16((o ushr 1).toInt()) else u32(o)) }.toByteArray()
        val hmtx = ByteArrayOutputStream().also { out -> for ((adv, lsb) in metrics) { out.write(u16(adv)); out.write(u16(lsb)) } }.toByteArray()
        val tables = linkedMapOf(
            "head" to patched("head", 54, 50, u16(locaVersion)),
            "hhea" to patched("hhea", 36, 34, u16(metrics.size)),
            "loca" to loca,
            "maxp" to patched("maxp", maxpLength, 4, u16(glyf.size)),
            "cvt " to font.tableBytes("cvt "),
            "prep" to font.tableBytes("prep"),
            "glyf" to ByteArrayOutputStream().also { out -> glyf.forEach { out.write(it) } }.toByteArray(),
            "hmtx" to hmtx,
            "fpgm" to font.tableBytes("fpgm"),
        ).filterValues { it != null }

        val n = tables.size
        val maxPowerOf2 = Integer.highestOneBit(n)
        val out = ByteArrayOutputStream()
        out.write("true".toByteArray(Charsets.ISO_8859_1))
        out.write(u16(n)); out.write(u16(maxPowerOf2 * 16)); out.write(u16(Integer.numberOfTrailingZeros(maxPowerOf2))); out.write(u16(n * 16 - maxPowerOf2 * 16))
        var pos = 12L + 16 * n
        for ((tag, data) in tables) {
            out.write(tag.toByteArray(Charsets.ISO_8859_1))
            out.write(u32(0)); out.write(u32(pos)); out.write(u32(data!!.size.toLong()))
            pos += data.size
        }
        for (data in tables.values) out.write(data!!)
        return out.toByteArray()
    }
}
