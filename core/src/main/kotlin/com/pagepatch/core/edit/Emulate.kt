package com.pagepatch.core.edit

import com.pagepatch.core.fonts.FontLookup
import com.pagepatch.core.fonts.FontRequest
import com.pagepatch.core.fonts.GlyphBox
import com.pagepatch.core.fonts.GlyphProgram
import com.pagepatch.core.fonts.LoadedFace
import com.pagepatch.core.fonts.PathCmd
import com.pagepatch.core.fonts.PdfFont
import com.pagepatch.core.fonts.convertFontkitPath
import com.pagepatch.core.fonts.parseFontName
import java.text.Normalizer

/** Port of edit/emulate.ts. */

private class Mark(val spacing: List<String>, val below: Boolean = false, val right: Boolean = false, val under: Boolean = false)

/** Combining marks → spacing glyphs that can stand in for them. */
private val MARKS = mapOf(
    "\u0300" to Mark(listOf("`", "ˋ")),
    "\u0301" to Mark(listOf("´", "ˊ")),
    "\u0302" to Mark(listOf("ˆ", "^")),
    "\u0303" to Mark(listOf("˜", "~")),
    "\u0304" to Mark(listOf("¯", "ˉ")),
    "\u0306" to Mark(listOf("˘")),
    "\u0307" to Mark(listOf("˙")),
    "\u0308" to Mark(listOf("¨")),
    "\u030a" to Mark(listOf("˚")),
    "\u030b" to Mark(listOf("˝")),
    "\u030c" to Mark(listOf("ˇ")),
    "\u0327" to Mark(listOf("¸"), below = true),
    "\u0328" to Mark(listOf("˛"), below = true, right = true),
    "\u0326" to Mark(listOf(","), below = true, under = true),
    "\u0323" to Mark(listOf("."), below = true, under = true),
)

/** A glyph of the original font: an outline from its program, or a code to show (no program). */
private class Own(val width: Double, val box: GlyphBox?, val part: GlyphPart)

fun fontRequest(font: PdfFont): FontRequest {
    val parsed = parseFontName(font.cleanName)
    return FontRequest(font.cleanName, parsed.bold || font.fontWeight >= 600, parsed.italic || font.isItalic, font.isSerif, font.isFixedPitch)
}

private fun identity(path: List<PathCmd>) = GlyphPart.Path(path, 0.0, 0.0, 1.0, 1.0, 0.0)

private val TALL = Regex("[\\p{Lu}\\p{N}bdfhklt]")
private val LOWER = Regex("\\p{Ll}")

/**
 * S3 glyph sources for characters the original font has no code for, in order: (a) outline in the embedded
 * program, (b) NFD composition from the font's own glyphs, (c) a scaled fallback font outline. Returns null for
 * (d), so the caller reports NO_GLYPH_SOURCE.
 */
class Emulator(private val font: PdfFont, private val fonts: FontLookup) {
    val fallbackFaces = LinkedHashSet<String>()
    val request: FontRequest = fontRequest(font)
    private val ownCache = HashMap<String, Own?>()
    private val ratios = HashMap<String, Double>()

    private fun program(): GlyphProgram? = if (font.std14 != null || font.isType3) null else font.program().program

    private fun own(ch: String): Own? {
        if (ownCache.containsKey(ch)) return ownCache[ch]
        val prog = program()
        var res: Own? = null
        val r = encodeForFont(font, ch)
        val it = if (r.items.size == 1) r.items[0] as? EncodedItem.Glyph else null
        if (it != null) {
            val gid = if (prog != null) programGid(font, prog, it.code) else null
            res = if (prog != null && glyphUsable(prog, gid, ch)) Own(it.width, prog.bbox(gid!!), identity(prog.path(gid)))
            else if (!font.isType3) Own(it.width, null, GlyphPart.Text(0, it.bytes, 0.0, 0.0)) else null
        } else if (prog != null) {
            val gid = prog.gidForUnicode(ch)
            if (glyphUsable(prog, gid, ch)) res = Own(prog.advance(gid!!), prog.bbox(gid), identity(prog.path(gid)))
        }
        ownCache[ch] = res
        return res
    }

    fun emulate(ch: String): EncodedItem? {
        val a = own(ch)
        if (a?.part is GlyphPart.Path) return EncodedItem.Emulated(ch, a.width, listOf(a.part), "original")
        return compose(ch) ?: fallback(ch)
    }

    private fun jsOr(vararg vs: Double?): Double { for (v in vs) if (v != null && v != 0.0 && !v.isNaN()) return v; return 0.0 }

    private fun xHeight(): Double = jsOr(font.xHeight, own("x")?.box?.y1, font.capHeight * 0.7)

    /** Box of an original glyph; fonts without outlines (standard 14) get one from the font metrics. */
    private fun boxOf(ch: String, own: Own, mark: Mark? = null): GlyphBox {
        own.box?.let { return it }
        val xh = xHeight()
        if (mark != null) return if (mark.below) GlyphBox(0.0, -200.0, own.width, 0.0) else GlyphBox(0.0, xh + 40, own.width, xh + 220)
        return GlyphBox(0.0, 0.0, own.width, if (TALL.containsMatchIn(ch)) font.capHeight else xh)
    }

    private fun compose(ch: String): EncodedItem? {
        if (font.isType3) return null
        val nfd = codePoints(Normalizer.normalize(ch, Normalizer.Form.NFD))
        if (nfd.size < 2) return null
        val marks = nfd.drop(1).map { MARKS[it] }
        if (marks.any { it == null }) return null
        var baseCh = nfd[0]
        if (marks.any { !it!!.below } && (baseCh == "i" || baseCh == "j")) {
            val dotless = if (baseCh == "i") "ı" else "ȷ"
            if (own(dotless) != null) baseCh = dotless
        }
        val base = own(baseCh) ?: return null
        val bb = boxOf(baseCh, base)
        val parts = arrayListOf(base.part)
        val slant = -Math.tan((font.italicAngle * Math.PI) / 180)
        var top: Double? = null
        for (m in marks.map { it!! }) {
            var src: Own? = null
            var srcCh = ""
            for (s in m.spacing) {
                src = own(s)
                srcCh = s
                if (src != null) break
            }
            if (src == null) return null
            val mb = boxOf(srcCh, src, m)
            var dx = if (m.right) bb.x1 - mb.x1 else (bb.x0 + bb.x1) / 2 - (mb.x0 + mb.x1) / 2
            var dy = 0.0
            if (!m.below) {
                // Spacing accents are drawn for lowercase: raise them by how far the base exceeds the x-height.
                dy = top?.let { it + 40 - mb.y0 } ?: maxOf(0.0, bb.y1 - xHeight())
                top = mb.y1 + dy
            } else if (m.under) dy = minOf(0.0, bb.y0) - 40 - mb.y1
            dx += slant * dy
            parts.add(when (val p = src.part) {
                is GlyphPart.Path -> GlyphPart.Path(p.path, dx, dy, p.sx, p.sy, p.stroke)
                is GlyphPart.Text -> GlyphPart.Text(p.font, p.bytes, dx, dy)
            })
        }
        return EncodedItem.Emulated(ch, base.width, parts, "composed")
    }

    /** Average-width ratio original/fallback over Latin letters both fonts have (1 when unknown). */
    private fun widthRatio(face: LoadedFace, sy: Double): Double {
        ratios[face.face.file]?.let { return it }
        val fk = face.font
        val k = 1000.0 / fk.unitsPerEm
        var so = 0.0
        var sf = 0.0
        var n = 0
        for (c in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ") {
            val r = encodeForFont(font, c.toString())
            val it = r.items.firstOrNull()
            if (r.items.size != 1 || it !is EncodedItem.Glyph || !fk.hasGlyphForCodePoint(c.code)) continue
            so += it.width
            sf += fk.advanceWidth(fk.glyphForCodePoint(c.code)) * k * sy
            n++
        }
        val ratio = if (n >= 5 && sf > 0) minOf(1.25, maxOf(0.8, so / sf)) else 1.0
        ratios[face.face.file] = ratio
        return ratio
    }

    private fun fallback(ch: String): EncodedItem? {
        val face = fonts.findFallback(request, ch) ?: return null
        val fk = face.font
        val k = 1000.0 / fk.unitsPerEm
        val gid = fk.glyphForCodePoint(ch.codePointAt(0))
        val path = convertFontkitPath(fk.path(gid), k)
        val fx = fk.xHeight * k
        val fc = fk.capHeight * k
        val ox = xHeight()
        val oc = font.capHeight
        val sy = if (LOWER.containsMatchIn(ch) && fx > 0 && ox > 0) ox / fx else if (fc > 0 && oc > 0) oc / fc else 1.0
        // When the original font knows this character's advance, fit the glyph to that cell so it keeps its side
        // bearings at the original positions; otherwise use the average width ratio.
        val own = encodeForFont(font, ch).items
        val ow = if (own.size == 1 && own[0] is EncodedItem.Glyph) own[0].width else 0.0
        val fw = fk.advanceWidth(gid) * k
        val sx = if (ow > 0 && fw > 0) minOf(1.3 * sy, maxOf(0.7 * sy, ow / fw)) else sy * widthRatio(face, sy)
        // A stroke of width w thickens stems by w; regular stems are ~85 units.
        val stroke = if (request.bold && !face.face.bold) minOf(80.0, maxOf(20.0, if (font.stemV != 0.0 && !font.stemV.isNaN()) font.stemV - 85 else 50.0)) else 0.0
        fallbackFaces.add(face.face.postscriptName.ifEmpty { face.face.family })
        return EncodedItem.Emulated(ch, fw * sx, listOf(GlyphPart.Path(path, 0.0, 0.0, sx, sy, stroke / sx)), "fallback")
    }
}
