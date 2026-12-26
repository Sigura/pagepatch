package com.pagepatch.core.fonts

import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.getArray
import com.pagepatch.core.pdf.getDict
import com.pagepatch.core.pdf.getName
import com.pagepatch.core.pdf.getNum
import com.pagepatch.core.pdf.getStream
import com.pagepatch.core.pdf.numbers
import com.pagepatch.core.pdf.streamBytes

class DecodedGlyph(
    val code: Int,
    /** Number of bytes of the code in the string. */
    val len: Int,
    val unicode: String,
    /** Horizontal advance in text space units × 1000 (i.e. glyph space for non-Type3 fonts). */
    val width: Double,
    /** Word spacing applies (single-byte code 32). */
    val isWordSpace: Boolean,
)

private val STD14_ALIASES = mapOf(
    "Arial" to "Helvetica", "ArialMT" to "Helvetica", "Arial-BoldMT" to "Helvetica-Bold", "Arial-ItalicMT" to "Helvetica-Oblique",
    "Arial-BoldItalicMT" to "Helvetica-BoldOblique", "TimesNewRoman" to "Times-Roman", "TimesNewRomanPSMT" to "Times-Roman",
    "TimesNewRomanPS-BoldMT" to "Times-Bold", "TimesNewRomanPS-ItalicMT" to "Times-Italic", "TimesNewRomanPS-BoldItalicMT" to "Times-BoldItalic",
    "CourierNew" to "Courier", "CourierNewPSMT" to "Courier", "CourierNewPS-BoldMT" to "Courier-Bold", "Symbol" to "Symbol",
    "ZapfDingbats" to "ZapfDingbats",
)

private val SUBSET_PREFIX = Regex("^[A-Z]{6}\\+")

fun stripSubsetPrefix(name: String): String = if (SUBSET_PREFIX.containsMatchIn(name)) name.substring(7) else name

private fun has(re: String, s: String) = Regex(re, RegexOption.IGNORE_CASE).containsMatchIn(s)

/** Maps a base font name to a standard-14 name, if it is one (or a common alias). */
fun standard14Name(baseName: String): String? {
    val clean = stripSubsetPrefix(baseName)
    if (clean in StdFontMetrics.NAMES) return clean
    val parts = clean.split(',')
    val family = parts[0]
    val style = parts.getOrNull(1)
    val alias = STD14_ALIASES[clean] ?: (if (family.isNotEmpty()) STD14_ALIASES[family] else null) ?: return null
    if (style.isNullOrEmpty() || alias == "Symbol" || alias == "ZapfDingbats") return alias
    val bold = has("bold", style)
    val italic = has("italic|oblique", style)
    val base = alias.split('-')[0]
    val suffix = if (base == "Times-Roman" || base == "Times") {
        if (bold && italic) "BoldItalic" else if (bold) "Bold" else if (italic) "Italic" else "Roman"
    } else if (bold && italic) "BoldOblique" else if (bold) "Bold" else if (italic) "Oblique" else ""
    val famBase = if (base == "Times" || base == "Times-Roman") "Times" else base
    return if (suffix.isNotEmpty()) "$famBase-$suffix" else famBase
}

class LoadedProgram(val program: GlyphProgram?, val error: String? = null)

/** Port of fonts/pdfFont.ts: a font resource as the interpreter and the editor see it. */
class PdfFont(val dict: PdfDict, val ref: PdfRef? = null) {
    val subtype: String = getName(dict, "Subtype") ?: "Type1"
    val baseName: String = getName(dict, "BaseFont") ?: if (subtype == "Type3") "Type3" else "Unknown"
    val isType0 = subtype == "Type0"
    val isType3 = subtype == "Type3"
    val cidFont: PdfDict? = getArray(dict, "DescendantFonts")?.let { if (it.size() > 0) it.lookup(0) as? PdfDict else null }
    val descriptor: PdfDict? = getDict(cidFont ?: dict, "FontDescriptor")
    val fontMatrix: DoubleArray
    val warnings = ArrayList<String>()
    val toUnicode: CMap?
    val encodingCMap: CMap?
    /** code → glyph name for simple fonts (after Differences). */
    val glyphNames = arrayOfNulls<String>(256)
    val hasExplicitEncoding: Boolean
    val std14: String?
    val vertical: Boolean
    // Width keys are JavaScript numbers; +0.0 folds -0.0 into the same key, as a JS Map does.
    private val widths = HashMap<Double, Double>()
    private val defaultWidth: Double
    private var stdMetrics: StdFontMetrics? = null
    private var gidMapLoaded = false
    private var gidMap: ByteArray? = null
    private var loaded: LoadedProgram? = null

    init {
        val fm = if (isType3) numbers(getArray(dict, "FontMatrix")) else doubleArrayOf(0.001, 0.0, 0.0, 0.001, 0.0, 0.0)
        fontMatrix = if (fm.size != 6) doubleArrayOf(0.001, 0.0, 0.0, 0.001, 0.0, 0.0) else fm
        val tu = getStream(dict, "ToUnicode")
        toUnicode = tu?.let { safeCMap(it, warnings, "ToUnicode") }
        if (isType0) {
            val enc = dict.lookup("Encoding")
            encodingCMap = when (enc) {
                is PdfName -> {
                    val n = enc.decodeText()
                    if (n == "Identity-H" || n == "Identity-V") CMap.identity(n == "Identity-V")
                    else CMap.identity(n.endsWith("-V")).apply { name = n; identity = false }
                }
                is PdfStream -> safeCMap(enc, warnings, "Encoding") ?: CMap.identity(false)
                else -> CMap.identity(false)
            }
            vertical = encodingCMap.vertical
            defaultWidth = getNum(cidFont, "DW", 1000.0)
            readCidWidths()
            hasExplicitEncoding = true
            std14 = null
        } else {
            encodingCMap = null
            vertical = false
            std14 = if (descriptor != null && hasEmbeddedProgram(descriptor)) null else standard14Name(baseName)
            hasExplicitEncoding = dict.has(PdfName.of("Encoding"))
            buildSimpleEncoding()
            val first = getNum(dict, "FirstChar", 0.0)
            getArray(dict, "Widths")?.let { w -> numbers(w).forEachIndexed { i, v -> widths[first + i + 0.0] = v } }
            defaultWidth = getNum(descriptor, "MissingWidth", 0.0)
            std14?.let { stdMetrics = StdFontMetrics.load(it) }
        }
    }

    val cleanName: String get() = stripSubsetPrefix(baseName)
    val isSubset: Boolean get() = SUBSET_PREFIX.containsMatchIn(baseName)
    val flags: Int get() = getNum(descriptor, "Flags", 0.0).let { jsToInt32(it) }
    val isSymbolic: Boolean get() = (flags and 4) != 0 && (flags and 32) == 0

    /** Ascent / descent in glyph space units (1/1000 em). */
    val ascent: Double get() {
        if (isType3) return type3Box()[3]
        val a = getNum(descriptor, "Ascent", 0.0)
        if (a > 0) return a
        return stdMetrics?.ascender ?: 800.0
    }

    val descent: Double get() {
        if (isType3) return type3Box()[1]
        val d = getNum(descriptor, "Descent", 0.0)
        if (d < 0) return d
        return stdMetrics?.descender ?: -200.0
    }

    val capHeight: Double get() = orJs(getNum(descriptor, "CapHeight", 0.0), stdMetrics?.capHeight) ?: 700.0
    val xHeight: Double get() = orJs(getNum(descriptor, "XHeight", 0.0), stdMetrics?.xHeight) ?: 0.0
    val italicAngle: Double get() = orJs(getNum(descriptor, "ItalicAngle", 0.0), stdMetrics?.italicAngle) ?: 0.0
    val stemV: Double get() = orJs(getNum(descriptor, "StemV", 0.0), stdMetrics?.stdVW) ?: 0.0

    val fontWeight: Double get() {
        val fw = getNum(descriptor, "FontWeight", 0.0)
        if (truthy(fw)) return fw
        return if (has("bold|black|heavy|semibold|demi", cleanName)) 700.0 else 400.0
    }

    val isItalic: Boolean get() = (flags and 64) != 0 || italicAngle != 0.0 || has("italic|oblique", cleanName)
    val isSerif: Boolean get() {
        if (flags and 2 != 0) return true
        return has("times|serif|georgia|garamond|roman|cambria|book|minion", cleanName) && !has("sans", cleanName)
    }
    val isFixedPitch: Boolean get() = (flags and 1) != 0 || has("courier|mono|consol", cleanName)

    fun programKind(): String {
        val d = descriptor ?: return "none"
        if (d.has(PdfName.of("FontFile2"))) return "TrueType"
        if (d.has(PdfName.of("FontFile"))) return "Type1"
        val ff3 = getStream(d, "FontFile3")
        if (ff3 != null) return if (getName(ff3.dict, "Subtype") == "OpenType") "OpenType" else "CFF"
        return "none"
    }

    fun programBytes(): ByteArray? {
        val d = descriptor
        val s = getStream(d, "FontFile2") ?: getStream(d, "FontFile3") ?: getStream(d, "FontFile")
        return s?.let { streamBytes(it) }
    }

    /** Type1 FontFile needs Length1/Length2 to split clear and encrypted parts. */
    fun type1Lengths(): Pair<Double, Double>? {
        val s = getStream(descriptor, "FontFile") ?: return null
        return getNum(s.dict, "Length1", 0.0) to getNum(s.dict, "Length2", 0.0)
    }

    /** The embedded program, or null with the reason when there is none or it can't be parsed. */
    fun program(): LoadedProgram {
        loaded?.let { return it }
        val kind = programKind()
        val bytes = if (kind == "none") null else programBytes()
        val result = if (kind == "none" || bytes == null || bytes.isEmpty()) {
            LoadedProgram(null, if (kind == "none") "not embedded" else "embedded font program is empty")
        } else {
            try {
                LoadedProgram(loadGlyphProgram(kind, bytes, type1Lengths()?.first?.toInt()))
            } catch (e: UnsupportedOperationException) {
                throw e
            } catch (e: Exception) {
                val err = "embedded $kind program could not be parsed: ${e.message}"
                warnings.add(err)
                LoadedProgram(null, err)
            }
        }
        loaded = result
        return result
    }

    private fun type3Box(): DoubleArray {
        val bbox = numbers(getArray(dict, "FontBBox"))
        val m = fontMatrix
        if (bbox.size != 4) return doubleArrayOf(0.0, -200.0, 1000.0, 800.0)
        return doubleArrayOf(bbox[0] * m[0] * 1000, bbox[1] * m[3] * 1000, bbox[2] * m[0] * 1000, bbox[3] * m[3] * 1000)
    }

    private fun readCidWidths() {
        val w = getArray(cidFont, "W") ?: return
        var i = 0
        while (i < w.size()) {
            val first = w.lookup(i) as? PdfNumber ?: break
            val next = if (i + 1 < w.size()) w.lookup(i + 1) else null
            if (next is PdfArray) {
                numbers(next).forEachIndexed { k, v -> widths[first.value + k + 0.0] = v }
                i += 2
            } else {
                val last = (next as? PdfNumber)?.value ?: first.value
                val wv = if (i + 2 < w.size()) w.lookup(i + 2) else null
                val width = (wv as? PdfNumber)?.value ?: defaultWidth
                var c = first.value
                while (c <= last && c - first.value < 65536) { widths[c + 0.0] = width; c += 1.0 }
                i += 3
            }
        }
    }

    private fun buildSimpleEncoding() {
        val enc = dict.lookup("Encoding")
        var base: String? = null
        var diffs: PdfArray? = null
        if (enc is PdfName) base = enc.decodeText()
        else if (enc is PdfDict) {
            getName(enc, "BaseEncoding")?.let { if (it.isNotEmpty()) base = it }
            diffs = getArray(enc, "Differences")
        }
        var table: Array<String?>? = base?.let { Encodings.baseEncoding(it) }
        val kind = programKind()
        if (table == null && (kind == "Type1" || kind == "CFF")) {
            // Embedded Type1/CFF without a base encoding: the program's built-in encoding applies.
            val prog = program().program
            val be = prog?.builtinEncoding
            if (be != null && be.isNotEmpty()) {
                val names = arrayOfNulls<String>(256)
                for ((code, gid) in be) if (code < 256) names[code] = prog.nameOf(gid)
                table = names
            }
        }
        if (table == null) {
            table = when {
                std14 == "Symbol" -> Encodings.baseEncoding("SymbolEncoding")
                std14 == "ZapfDingbats" -> Encodings.baseEncoding("ZapfDingbatsEncoding")
                isType3 || subtype == "TrueType" && isSymbolic -> null
                else -> Encodings.standard
            }
        }
        for (c in 0 until 256) glyphNames[c] = table?.get(c)
        if (diffs != null) {
            var code = 0.0
            for (i in 0 until diffs.size()) {
                when (val v = diffs.lookup(i)) {
                    is PdfNumber -> code = v.value
                    is PdfName -> {
                        // Writes outside 0..255 extend the JavaScript array but no 1-byte code ever reads them.
                        if (code >= 0 && code < 256 && code == Math.floor(code)) glyphNames[code.toInt()] = v.decodeText()
                        code += 1
                    }
                    else -> {}
                }
            }
        }
    }

    /** Width (glyph space, 1/1000) by code. */
    fun widthOf(code: Int): Double {
        if (isType0) {
            val cid = encodingCMap!!.cid(code)
            return widths[cid + 0.0] ?: defaultWidth
        }
        val w = widths[code.toDouble()]
        if (w != null) return if (isType3) w * fontMatrix[0] * 1000 else w
        stdMetrics?.let { m ->
            val name = glyphNames.getOrNull(code)
            if (!name.isNullOrEmpty()) return m.widthOfGlyph(name) ?: defaultWidth
        }
        return defaultWidth
    }

    /** True when the code has an explicit width (Widths/W/DW for embedded fonts, AFM metrics for standard-14). */
    fun hasWidth(code: Int): Boolean {
        if (isType0) return true
        if (widths.containsKey(code.toDouble())) return true
        val name = glyphNames.getOrNull(code)
        return stdMetrics != null && !name.isNullOrEmpty() && stdMetrics!!.widthOfGlyph(name) != null
    }

    /** CID → glyph index of the embedded CIDFontType2 program (CIDToGIDMap). */
    fun cidToGid(cid: Int): Int {
        if (!gidMapLoaded) {
            val map = cidFont?.lookup("CIDToGIDMap")
            gidMap = if (map is PdfStream) streamBytes(map) else null
            gidMapLoaded = true
        }
        val b = gidMap ?: return cid
        return if (2 * cid + 1 < b.size) ((b[2 * cid].toInt() and 0xff) shl 8) or (b[2 * cid + 1].toInt() and 0xff) else 0
    }

    fun unicodeOf(code: Int): String? {
        toUnicode?.toUnicode?.get(code.toDouble())?.let { return it }
        if (isType0) {
            val n = encodingCMap?.name ?: ""
            if (Regex("^Uni.*(UCS2|UTF16)").containsMatchIn(n)) return (code and 0xffff).toChar().toString()
            return null
        }
        val name = glyphNames.getOrNull(code)
        if (!name.isNullOrEmpty()) Encodings.glyphNameToUnicode(name)?.let { if (it.isNotEmpty()) return it }
        if (subtype == "TrueType" && isSymbolic && !hasExplicitEncoding) {
            // Symbolic TrueType without encoding: codes are often Unicode or F0xx-shifted Latin-1.
            return if (code >= 32) (code and 0xffff).toChar().toString() else null
        }
        return null
    }

    fun decode(bytes: ByteArray): List<DecodedGlyph> {
        val codes = if (isType0) encodingCMap!!.split(bytes) else bytes.map { CodeLen(it.toInt() and 0xff, 1) }
        return codes.map { DecodedGlyph(it.code, it.len, unicodeOf(it.code) ?: "\uFFFD", widthOf(it.code), it.len == 1 && it.code == 32) }
    }

    /** Encodes a code as the bytes of a PDF string for this font. */
    fun codeBytes(code: Int): IntArray {
        if (!isType0) return intArrayOf(code and 0xff)
        val len = encodingCMap!!.codeLength(code)
        return IntArray(len) { k -> (code shr (8 * (len - 1 - k))) and 0xff }
    }

    private fun safeCMap(s: PdfStream, warnings: MutableList<String>, what: String): CMap? = try {
        parseCMap(streamBytes(s))
    } catch (e: Exception) {
        // A broken ToUnicode/encoding CMap is treated like a missing one and recorded in font.warnings;
        // runs then decode as U+FFFD and are flagged non-editable instead of failing the whole page.
        warnings.add("$what CMap could not be parsed: ${e.message}")
        null
    }
}

private fun hasEmbeddedProgram(desc: PdfDict) = listOf("FontFile", "FontFile2", "FontFile3").any { desc.has(PdfName.of(it)) }

private fun truthy(v: Double) = v != 0.0 && !v.isNaN()

/** `a || b` for numbers: b when a is 0 or NaN. */
private fun orJs(a: Double, b: Double?): Double? = if (truthy(a)) a else b?.takeIf { truthy(it) }

/** ToInt32, as JavaScript bit operators convert a number. */
internal fun jsToInt32(v: Double): Int {
    if (v.isNaN() || v.isInfinite()) return 0
    val t = if (v < 0) Math.ceil(v) else Math.floor(v)
    return (t.rem(4294967296.0)).toLong().toInt()
}
