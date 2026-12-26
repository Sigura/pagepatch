package com.pagepatch.core.edit

import com.pagepatch.core.PdfError
import com.pagepatch.core.fonts.LoadedFace
import com.pagepatch.core.fonts.TtfSubset
import com.pagepatch.core.model.StreamInfo
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.PdfString
import java.security.MessageDigest

/**
 * A face embedded as pdf-lib 1.17.1 embeds a custom font (`embedFont(bytes, { subset })`): a Type0 font with
 * Identity-H, a CIDFontType2 descendant, a FontDescriptor, the FontFile2 program and a ToUnicode CMap. Its ref is
 * reserved when the face is embedded; the other objects are registered when the document is flushed.
 */
class EmbeddedFont(val face: LoadedFace, val ref: PdfRef, private val subset: Boolean) {
    private val font = face.font
    private val scale = 1000.0 / font.unitsPerEm
    val postscriptName: String = font.name("postscriptName")?.takeIf { it.isNotEmpty() } ?: "Font"
    private val ttfSubset = if (subset) TtfSubset(font) else null
    /** Glyphs shown so far, by subset ID - 1: (font glyph ID, code point). */
    private val shown = ArrayList<Pair<Int, Int>>()
    private val idMap = HashMap<Int, Int>()

    init {
        if (!font.has("glyf")) throw PdfError(PdfError.Code.UNSUPPORTED, "Embedding CFF-based OpenType faces is not ported yet (${face.face.key})")
    }

    /** `encodeText` and `widthOfTextAtSize(ch, 1000)` for one code point, without shaping. */
    fun glyph(ch: String): LayerGlyph {
        val cp = ch.codePointAt(0)
        val gid = font.glyphForCodePoint(cp)
        val id = if (ttfSubset != null) {
            val sid = ttfSubset.includeGlyph(gid)
            while (shown.size < sid) shown.add(-1 to 0)
            if (shown[sid - 1].first < 0) shown[sid - 1] = gid to cp
            idMap[gid] = sid
            sid
        } else gid
        return LayerGlyph(intArrayOf((id shr 8) and 0xff, id and 0xff), font.advanceWidth(gid) * scale)
    }

    /** Glyphs listed in W and ToUnicode: those shown (subset), or every glyph of the character set (whole font). */
    private fun listed(): List<Pair<Int, Int>> {
        if (ttfSubset != null) return shown
        val byGid = java.util.TreeMap<Int, Int>()
        for (cp in font.characterSet()) byGid.putIfAbsent(font.glyphForCodePoint(cp), cp)
        return byGid.entries.map { it.key to it.value }
    }

    private fun idOf(gid: Int) = if (ttfSubset != null) idMap.getValue(gid) else gid

    private fun hex4(v: Int) = Integer.toHexString(v).padStart(4, '0').uppercase()

    private fun cmapCodePoint(cp: Int): String = when {
        cp in 0..0xffff -> hex4(cp)
        cp <= 0x10ffff -> { val s = String(Character.toChars(cp)); hex4(s[0].code) + hex4(s[1].code) }
        else -> throw IllegalArgumentException("0x${Integer.toHexString(cp).uppercase()} is not a valid UTF-8 or UTF-16 codepoint.")
    }

    private fun toUnicode(): String {
        val glyphs = listed()
        val chars = glyphs.joinToString("\n") { (gid, cp) -> "<${hex4(idOf(gid))}> <${cmapCodePoint(cp)}>" }
        return "/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n/CIDSystemInfo <<\n  /Registry (Adobe)\n  /Ordering (UCS)\n  /Supplement 0\n>> def\n" +
            "/CMapName /Adobe-Identity-UCS def\n/CMapType 2 def\n1 begincodespacerange\n<0000><ffff>\nendcodespacerange\n${glyphs.size} beginbfchar\n$chars\nendbfchar\nendcmap\n" +
            "CMapName currentdict /CMap defineresource pop\nend\nend"
    }

    private fun widths(doc: PdfDocument): PdfArray {
        val ctx = doc.context
        val out = ctx.array()
        var section = ctx.array()
        val glyphs = listed()
        for ((i, g) in glyphs.withIndex()) {
            val id = idOf(g.first)
            if (i == 0) out.push(PdfNumber(id.toDouble()))
            else if (id - idOf(glyphs[i - 1].first) != 1) {
                out.push(section)
                out.push(PdfNumber(id.toDouble()))
                section = ctx.array()
            }
            section.push(PdfNumber(font.advanceWidth(g.first) * scale))
        }
        out.push(section)
        return out
    }

    private fun flags(): Int {
        val familyClass = font.os2?.sFamilyClass ?: 0
        var flags = 0
        if (font.isFixedPitch != 0L) flags = flags or 1
        if (familyClass in 1..7) flags = flags or 2
        flags = flags or 4
        if (familyClass == 10) flags = flags or 8
        if (font.macStyle and 2 != 0) flags = flags or 64
        return flags
    }

    /** `embedIntoContext`: the program, descriptor, CID font, ToUnicode, then the Type0 dict at the reserved ref. */
    fun flush(doc: PdfDocument, flate: (ByteArray) -> ByteArray) {
        val ctx = doc.context
        val baseFont = PdfName.of("$postscriptName-0")
        val program = ttfSubset?.encode() ?: face.bytes
        val fontStream = ctx.register(PdfRawStream(ctx.dict("Filter" to PdfName.of("FlateDecode")), flate(program)))
        val b = font.bbox
        val descriptor = ctx.register(ctx.dict(
            "Type" to PdfName.of("FontDescriptor"), "FontName" to baseFont, "Flags" to PdfNumber(flags().toDouble()),
            "FontBBox" to ctx.array(*b.map { PdfNumber(it * scale) as PdfObject }.toTypedArray()),
            "ItalicAngle" to PdfNumber(font.italicAngle), "Ascent" to PdfNumber(font.ascent * scale), "Descent" to PdfNumber(font.descent * scale),
            "CapHeight" to PdfNumber((font.capHeight.takeIf { it != 0 } ?: font.ascent) * scale), "XHeight" to PdfNumber(font.xHeight * scale),
            "StemV" to PdfNumber(0.0), "FontFile2" to fontStream,
        ))
        val cidFont = ctx.register(ctx.dict(
            "Type" to PdfName.of("Font"), "Subtype" to PdfName.of("CIDFontType2"), "CIDToGIDMap" to PdfName.of("Identity"), "BaseFont" to baseFont,
            "CIDSystemInfo" to ctx.dict("Registry" to PdfString("Adobe"), "Ordering" to PdfString("Identity"), "Supplement" to PdfNumber(0.0)),
            "FontDescriptor" to descriptor, "W" to widths(doc),
        ))
        val cmap = ctx.register(PdfRawStream(ctx.dict("Filter" to PdfName.of("FlateDecode")), flate(toUnicode().toByteArray(Charsets.ISO_8859_1))))
        ctx.assign(ref, ctx.dict(
            "Type" to PdfName.of("Font"), "Subtype" to PdfName.of("Type0"), "BaseFont" to baseFont, "Encoding" to PdfName.of("Identity-H"),
            "DescendantFonts" to ctx.array(cidFont), "ToUnicode" to cmap,
        ))
    }
}

/** Embeds substitute and text-layer fonts once per document (subset Type0/Identity-H + ToUnicode). */
class FontEmbedder(private val doc: PdfDocument) {
    private val fonts = LinkedHashMap<String, EmbeddedFont>()
    private val used = HashMap<EmbeddedFont, LinkedHashSet<String>>()
    private val keys = HashMap<String, String>()

    fun embed(face: LoadedFace): EmbeddedFont = fonts.getOrPut(face.face.key) { EmbeddedFont(face, doc.context.nextRef(), face.face.subset) }

    fun glyph(font: EmbeddedFont, ch: String): LayerGlyph {
        used.getOrPut(font) { LinkedHashSet() }.add(ch)
        return font.glyph(ch)
    }

    fun flush(flate: (ByteArray) -> ByteArray) { for (f in fonts.values) f.flush(doc, flate) }

    /**
     * pdf-lib names subsets "Name-1234" with a random suffix. They are renamed to the standard "ABCDEF+Name" tag,
     * derived from the glyphs used so the output stays deterministic.
     */
    fun finalize() {
        for (font in fonts.values) {
            val type0 = doc.context.lookup(font.ref) as PdfDict
            val cid = (type0.lookup("DescendantFonts") as PdfArray).lookup(0) as PdfDict
            val desc = cid.lookup("FontDescriptor") as PdfDict
            val ps = font.postscriptName
            val md = MessageDigest.getInstance("SHA-256")
            md.update(ps.toByteArray(Charsets.UTF_8))
            md.update((used[font] ?: emptySet<String>()).sorted().joinToString("").toByteArray(Charsets.UTF_8))
            val digest = md.digest()
            val tag = (0 until 6).joinToString("") { ((65 + (digest[it].toInt() and 0xff) % 26).toChar()).toString() }
            val name = PdfName.of("$tag+$ps")
            type0.set("BaseFont", name)
            cid.set("BaseFont", name)
            desc.set("FontName", name)
        }
    }

    /** Resource name of `font` in the resources of `info`, added under a free /TKn name. */
    fun resourceKey(pageIndex: Int, info: StreamInfo, font: EmbeddedFont): String {
        val id = "${info.id}|${font.ref}"
        keys[id]?.let { return it }
        val ctx = doc.context
        var res = info.resources
        if (res == null) {
            res = ctx.dict()
            val ref = info.ref
            if (ref != null) (ctx.lookup(ref) as PdfStream).dict.set("Resources", res) else doc.page(pageIndex).node.set("Resources", res)
            info.resources = res
        }
        var dict = res.lookup("Font") as? PdfDict
        if (dict == null) {
            dict = ctx.dict()
            res.set("Font", dict)
        }
        var n = 1
        while (dict.has(PdfName.of("TK$n"))) n++
        dict.set("TK$n", font.ref)
        keys[id] = "TK$n"
        return "TK$n"
    }
}
