package com.pagepatch.core.edit

import com.pagepatch.core.fonts.GlyphProgram
import com.pagepatch.core.fonts.PathCmd
import com.pagepatch.core.fonts.PdfFont
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.getDict
import java.util.WeakHashMap

/** Port of edit/coverage.ts. */

/** Piece of an emulated glyph; offsets in glyph space (1/1000 em) from the glyph origin. */
sealed class GlyphPart {
    class Text(val font: Int, val bytes: IntArray, val dx: Double, val dy: Double) : GlyphPart()
    class Path(val path: List<PathCmd>, val dx: Double, val dy: Double, val sx: Double, val sy: Double, val stroke: Double) : GlyphPart()
}

sealed class EncodedItem {
    abstract val ch: String
    abstract val width: Double

    /**
     * A glyph shown with font slot `font` (0 = the run's own font). `isWordSpace`: the viewer applies Tw to it;
     * `wordSpace` overrides whether the layout should add Tw (substitute fonts).
     */
    class Glyph(
        override val ch: String,
        val code: Int,
        val bytes: IntArray,
        override val width: Double,
        val isWordSpace: Boolean,
        val font: Int,
        val wordSpace: Boolean? = null,
    ) : EncodedItem()

    /** A space the font has no glyph for, drawn as a TJ displacement instead. */
    class Gap(override val ch: String, override val width: Double) : EncodedItem()

    /** S3: a glyph drawn from parts (outline paths or positioned original glyphs); `source` is original, composed or fallback. */
    class Emulated(override val ch: String, override val width: Double, val parts: List<GlyphPart>, val source: String) : EncodedItem()
}

class EncodeResult(val items: List<EncodedItem>, val missing: List<String>, val reason: String? = null)

private class FontInfo(
    val inverse: Map<String, List<Int>>,
    /** Longest key, in UTF-16 units as JS `length` counts. */
    val maxKeyLen: Int,
    val program: GlyphProgram?,
    /** Why glyph presence can't be checked (no S1 then). */
    val uninspectable: String?,
)

private val infoCache = WeakHashMap<PdfFont, FontInfo>()

/** Code points of a string, each as a string, like JS `[...s]`. */
internal fun codePoints(s: String): List<String> {
    val out = ArrayList<String>()
    var i = 0
    while (i < s.length) {
        val n = Character.charCount(s.codePointAt(i))
        out.add(s.substring(i, i + n))
        i += n
    }
    return out
}

private fun loadProgram(font: PdfFont): Pair<GlyphProgram?, String?> {
    if (font.isType3 || font.std14 != null) return null to null
    val loaded = font.program()
    val program = loaded.program
        ?: return null to if (font.programKind() == "none") "font ${font.cleanName} is not embedded and not a standard-14 font" else loaded.error
    return program to null
}

/** Glyph index of a code in the font's embedded program. */
fun programGid(font: PdfFont, program: GlyphProgram, code: Int): Int? {
    if (font.isType0) {
        val cid = font.encodingCMap!!.cid(code).toInt()
        return if (program.kind == "TrueType") font.cidToGid(cid) else program.gidForCid(cid)
    }
    if (program.kind == "Type1" || program.kind == "CFF") {
        val name = font.glyphNames.getOrNull(code)
        return (if (!name.isNullOrEmpty()) program.gidForName(name) else null) ?: program.builtinEncoding?.get(code)
    }
    // Simple TrueType/OpenType: symbolic fonts map codes through the (3,0) cmap, which fontkit exposes as code
    // points U+F0xx; non-symbolic ones map the glyph's Unicode value.
    val candidates = if (font.isSymbolic) listOf(code, 0xf000 + code).map { (it and 0xffff).toChar().toString() } else codePoints(font.unicodeOf(code) ?: "")
    for (ch in candidates) program.gidForUnicode(ch)?.let { return it }
    val name = font.glyphNames.getOrNull(code)
    return if (!name.isNullOrEmpty()) program.gidForName(name) else null
}

private val SINGLE_JS_SPACE = Regex("^[\\s\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]$")

fun glyphUsable(program: GlyphProgram, gid: Int?, ch: String): Boolean {
    if (gid == null || gid <= 0 || gid >= program.numGlyphs) return false
    if (SINGLE_JS_SPACE.matches(ch)) return true
    return program.hasOutline(gid)
}

private fun fontInfo(font: PdfFont): FontInfo {
    infoCache[font]?.let { return it }
    val inverse = LinkedHashMap<String, MutableList<Int>>()
    fun add(u: String, code: Int) { inverse.getOrPut(u) { ArrayList() }.add(code) }
    if (font.isType0) {
        font.toUnicode?.toUnicode?.forEach { (code, u) -> add(u, code.toInt()) }
    } else {
        for (c in 0 until 256) font.unicodeOf(c)?.let { add(it, c) }
    }
    val maxKeyLen = maxOf(1, inverse.keys.maxOfOrNull { it.length } ?: 1)
    val (program, uninspectable) = loadProgram(font)
    return FontInfo(inverse, maxKeyLen, program, uninspectable).also { infoCache[font] = it }
}

/** S1 check for one code: the glyph exists in the font the viewer will use, and the code has a width. */
private fun hasGlyph(font: PdfFont, info: FontInfo, code: Int, ch: String): Boolean {
    if (!font.hasWidth(code)) return false
    if (font.isType3) {
        val name = font.glyphNames.getOrNull(code)
        val procs = getDict(font.dict, "CharProcs")
        return !name.isNullOrEmpty() && procs != null && procs.has(PdfName.of(name))
    }
    if (font.std14 != null) return font.glyphNames.getOrNull(code) != null
    val p = info.program ?: return false
    return glyphUsable(p, programGid(font, p, code), ch)
}

/**
 * Maps text to codes of `font` for strategy S1, or lists the characters it can't draw. `onMissing` may supply an
 * item for a character the font has no code for (S3).
 */
fun encodeForFont(font: PdfFont, text: String, onMissing: ((String) -> EncodedItem?)? = null): EncodeResult {
    val info = fontInfo(font)
    if (font.vertical) return EncodeResult(emptyList(), codePoints(text).distinct(), "vertical writing is not editable")
    if (info.uninspectable != null && onMissing == null) return EncodeResult(emptyList(), codePoints(text).distinct(), info.uninspectable)
    val items = ArrayList<EncodedItem>()
    val missing = LinkedHashSet<String>()
    val chars = codePoints(text)
    var i = 0
    while (i < chars.size) {
        var done = false
        var len = if (info.uninspectable != null) 0 else minOf(info.maxKeyLen, chars.size - i)
        while (len >= 1 && !done) {
            val key = chars.subList(i, i + len).joinToString("")
            val code = info.inverse[key]?.firstOrNull { hasGlyph(font, info, it, key) }
            if (code != null) {
                val bytes = font.codeBytes(code)
                items.add(EncodedItem.Glyph(key, code, bytes, font.widthOf(code), bytes.size == 1 && code == 32, 0))
                i += len
                done = true
            }
            len--
        }
        if (done) continue
        val ch = chars[i]
        val alt = if (ch == " ") null else onMissing?.invoke(ch)
        when {
            ch == " " -> items.add(EncodedItem.Gap(ch, if (font.hasWidth(32) && !font.isType0) font.widthOf(32).let { if (it == 0.0 || it.isNaN()) 250.0 else it } else 250.0))
            alt != null -> items.add(alt)
            else -> missing.add(ch)
        }
        i++
    }
    return EncodeResult(items, missing.toList())
}
