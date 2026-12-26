package com.pagepatch.core.xfa

import com.pagepatch.core.fonts.JS_S
import com.pagepatch.core.fonts.PdfFont
import com.pagepatch.core.fonts.SfntFont
import com.pagepatch.core.pdf.JsNumber
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfString
import java.util.Locale

private val MEASUREMENT = Regex("^([+-]?\\d+\\.?\\d*)(.*)$")

/** utils.js getMeasurement: a length in points; px and unknown units count as points. */
internal fun measurement(str: String?, def: String = "0"): Double {
    val d = def.ifEmpty { "0" }
    if (str.isNullOrEmpty()) return measurement(d)
    val m = MEASUREMENT.find(str.trim()) ?: return measurement(d)
    val value = m.groupValues[1].toDoubleOrNull() ?: return measurement(d)
    if (value == 0.0) return 0.0
    return when (m.groupValues[2]) {
        "cm" -> value / 2.54 * 72
        "mm" -> value / (10 * 2.54) * 72
        "in" -> value * 72
        else -> value
    }
}

/** html_utils.js measureToString; null stands for a "" dimension. */
internal fun measureToString(m: Double?): String {
    if (m == null) return "0px"
    return if (m == Math.floor(m) && !m.isInfinite()) "${JsNumber.toJsString(m)}px" else String.format(Locale.ROOT, "%.2fpx", m)
}

internal fun stripQuotes(s: String) = if (s.startsWith("'") || s.startsWith("\"")) s.substring(1, s.length - 1) else s

/** utils.js getStringOption: the trimmed value if it is one of the options, else the first option. */
internal fun option(data: String?, vararg options: String): String {
    val t = data?.trim()
    return if (!t.isNullOrEmpty() && t in options) t else options[0]
}

/** A font of the AcroForm's /DR as pdf.js loads it for XFA: its CSS family, weight and angle, widths and line metrics. */
class XfaPdfFont internal constructor(internal val font: PdfFont, val family: String, val weight: Double, val italicAngle: Double) {
    val name: String = font.cleanName
    /** Font.lineHeight and lineGap in em, from the program's hhea table; null where the program can't be read. */
    internal val lineHeight: Double?
    internal val lineGap: Double?
    /** The program's hhea ascent in em; null where the program can't be read. */
    internal val ascent: Double?
    private val codes = HashMap<String, Int>()

    init {
        var lh: Double? = null
        var lg: Double? = null
        var asc: Double? = null
        try {
            font.programBytes()?.let { SfntFont(it) }?.let { s ->
                val upm = s.unitsPerEm.toDouble()
                lg = s.lineGap / upm
                asc = s.ascent / upm
                lh = s.ascent / upm - s.descent / upm + s.lineGap / upm
            }
        } catch (e: RuntimeException) {
            lh = null
        }
        lineHeight = lh
        lineGap = lg
        ascent = asc
        for (c in 0..255) font.unicodeOf(c)?.let { u -> if (u !in codes) codes[u] = c }
    }

    /** encodeString then charsToGlyphs: the width (glyph space) and text of each character the font encodes. */
    internal fun glyphs(s: String): List<Pair<Double, String>> {
        val out = ArrayList<Pair<Double, String>>()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val ch = String(Character.toChars(cp))
            i += ch.length
            val code = codes[ch] ?: continue
            out.add(font.widthOf(code) to ch)
        }
        return out
    }

    /** The code a character is shown with, as `glyphs` encodes it. */
    internal fun codeOf(ch: String): Int? = codes[ch]

    internal val fallbackWidth: Double by lazy { glyphs(" ").firstOrNull()?.first ?: 0.0 }
}

class XfaTypeface {
    var regular: XfaPdfFont? = null
    var bold: XfaPdfFont? = null
    var italic: XfaPdfFont? = null
    var bolditalic: XfaPdfFont? = null
}

private val FONT_PATTERN = Regex(",|-|_| |bolditalic|bold|italic|regular|it", RegexOption.IGNORE_CASE)

/** fonts.js FontFinder over the XFA fonts of the AcroForm's /DR, in their dictionary order. */
class XfaFontFinder(fonts: List<XfaPdfFont>) {
    private val fonts = LinkedHashMap<String, XfaTypeface>()
    private val cache = HashMap<String, XfaTypeface>()
    val warnings = LinkedHashSet<String>()
    private var default: XfaTypeface? = null

    init {
        for (f in fonts) add(f)
        for (t in this.fonts.values) if (t.regular == null) t.regular = t.italic ?: t.bold ?: t.bolditalic
    }

    private fun add(f: XfaPdfFont) {
        val t = fonts.getOrPut(f.family) { XfaTypeface().also { if (default == null) default = it } }
        var property = when {
            f.italicAngle != 0.0 -> if (f.weight >= 700) "bolditalic" else "italic"
            f.weight >= 700 -> "bold"
            else -> ""
        }
        if (property.isEmpty()) {
            if ("Bold" in f.name) property = "bold"
            if ("Italic" in f.name || f.name.endsWith("It")) property += "italic"
        }
        when (property.ifEmpty { "regular" }) {
            "bold" -> t.bold = f
            "italic" -> t.italic = f
            "bolditalic" -> t.bolditalic = f
            else -> t.regular = f
        }
    }

    fun getDefault() = default

    fun find(fontName: String, mustWarn: Boolean = true): XfaTypeface? {
        (fonts[fontName] ?: cache[fontName])?.let { return it }
        var name = fontName.replace(FONT_PATTERN, "")
        fonts[name]?.let { cache[fontName] = it; return it }
        name = name.lowercase()
        val maybe = ArrayList<XfaTypeface>()
        fun byFamily(n: String) { for ((family, t) in fonts) if (family.replace(FONT_PATTERN, "").lowercase().startsWith(n)) maybe.add(t) }
        fun byName(n: String) { for (t in fonts.values) if (t.regular?.name?.replace(FONT_PATTERN, "")?.lowercase()?.startsWith(n) == true) maybe.add(t) }
        byFamily(name)
        if (maybe.isEmpty()) byName(name)
        if (maybe.isEmpty()) { name = name.replace(Regex("psmt|mt", RegexOption.IGNORE_CASE), ""); byFamily(name) }
        if (maybe.isEmpty()) byName(name)
        if (maybe.isNotEmpty()) {
            if (maybe.size != 1 && mustWarn) warnings.add("XFA - Too many choices to guess the correct font: $fontName")
            cache[fontName] = maybe[0]
            return maybe[0]
        }
        if (mustWarn) warnings.add("XFA - Cannot find the font: $fontName")
        return null
    }
}

/**
 * The fonts pdf.js's #loadXfaFonts takes from the AcroForm's /DR: every font with a descriptor whose /FontFamily
 * (spaces before digits removed), /FontWeight and /ItalicAngle make a valid CSS font. Composite fonts are left out.
 */
fun xfaFonts(doc: PdfDocument): XfaFontFinder {
    val list = ArrayList<XfaPdfFont>()
    val dr = (doc.catalog.lookup("AcroForm") as? PdfDict)?.lookup("DR") as? PdfDict
    val fonts = dr?.lookup("Font") as? PdfDict
    if (fonts != null) for (key in fonts.keys()) {
        val dict = fonts.lookup(key) as? PdfDict ?: continue
        val desc = dict.lookup("FontDescriptor") as? PdfDict ?: continue
        val family = when (val f = desc.lookup("FontFamily")) { is PdfString -> f.decodeText(); is PdfHexString -> f.decodeText(); else -> null }
            ?.replace(Regex("[ ]+(\\d)"), "$1") ?: continue
        val weight = (desc.lookup("FontWeight") as? PdfNumber)?.value ?: 400.0
        val angle = -((desc.lookup("ItalicAngle") as? PdfNumber)?.value ?: 0.0)
        if (weight !in CSS_WEIGHTS || angle < -90 || angle > 90) continue
        val font = PdfFont(dict)
        if (font.isType0) continue
        list.add(XfaPdfFont(font, family, weight, angle))
    }
    return XfaFontFinder(list)
}

private val CSS_WEIGHTS = (1..9).map { it * 100.0 }.toSet()

/** An XFA font's properties as text.js keeps them (xfaFont); null and 0 inherit from the enclosing font. */
internal class FontSpec(var typeface: String?, var posture: String?, var weight: String?, var size: Double?, var letterSpacing: Double?)

/** The Font element's attributes with their template defaults. */
internal fun fontSpec(font: XfaNode) = FontSpec(
    font.attr("typeface").takeUnless { it.isNullOrEmpty() } ?: "Courier",
    option(font.attr("posture"), "normal", "italic"),
    option(font.attr("weight"), "normal", "bold"),
    measurement(font.attr("size"), "10pt"),
    measurement(font.attr("letterSpacing"), "0"),
)

internal fun selectFont(spec: FontSpec, t: XfaTypeface): XfaPdfFont? = when {
    spec.posture == "italic" -> if (spec.weight == "bold") t.bolditalic else t.italic
    spec.weight == "bold" -> t.bold
    else -> t.regular
}

internal class Metrics(val lineHeight: Double, val lineGap: Double, val lineNoGap: Double)

/** fonts.js getMetrics for a Font element. */
internal fun metrics(font: XfaNode?, finder: XfaFontFinder, real: Boolean = false): Metrics {
    val spec = font?.let { fontSpec(it) }
    val typeface = spec?.let { finder.find(stripQuotes(it.typeface!!)) }
    val pdfFont = if (spec != null && typeface != null) selectFont(spec, typeface) else null
    if (spec == null || pdfFont == null) return Metrics(12.0, 2.0, 10.0)
    val size = spec.size.takeUnless { it == null || it == 0.0 } ?: 10.0
    val lineHeight = pdfFont.lineHeight?.takeIf { it != 0.0 }?.let { maxOf(if (real) 0.0 else 1.2, it) } ?: 1.2
    val lineGap = pdfFont.lineGap ?: 0.2
    return Metrics(lineHeight * size, lineGap * size, maxOf(1.0, lineHeight - lineGap) * size)
}

internal class ParaMargin(var top: Double, var bottom: Double, var left: Double, var right: Double)

private class FontInfo(spec: FontSpec?, margin: ParaMargin?, val lineHeight: Double?, finder: XfaFontFinder) {
    val paraMargin = margin ?: ParaMargin(0.0, 0.0, 0.0, 0.0)
    var pdfFont: XfaPdfFont?
    val spec: FontSpec

    init {
        var font: XfaPdfFont? = null
        var s: FontSpec? = null
        if (spec != null) {
            val typeface = finder.find(spec.typeface.orEmpty())
            if (typeface != null) {
                font = selectFont(spec, typeface)
                if (font != null) s = FontSpec(spec.typeface, spec.posture, spec.weight, spec.size, spec.letterSpacing)
            }
        }
        if (s == null) {
            val def = finder.find("Helvetica", false) ?: finder.find("Myriad Pro", false) ?: finder.find("Arial", false) ?: finder.getDefault()
            val regular = def?.regular
            font = regular
            s = FontSpec(regular?.family ?: "Courier", "normal", "normal", 10.0, 0.0)
        }
        pdfFont = font
        this.spec = s
    }
}

internal class TextResult(val width: Double, val height: Double, val isBroken: Boolean)

/** A measured character; `font` and `size` are what it is drawn with (no font: it can't be drawn). */
internal class Glyph(val width: Double, val lineHeight: Double, val firstLineHeight: Double, val char: String, val eol: Boolean, val font: XfaPdfFont? = null, val size: Double = 0.0)

/** A line of `compute`'s wrapping: its characters (line ends left out) and height. */
internal class TextLine(val glyphs: List<Glyph>, val height: Double)

private const val WIDTH_FACTOR = 1.02

/** text.js TextMeasure: the size of a text laid out in lines no wider than a width, from the fonts' metrics. */
internal class TextMeasure(spec: FontSpec?, margin: ParaMargin?, lineHeight: Double?, private val finder: XfaFontFinder) {
    private val glyphs = ArrayList<Glyph>()
    private val stack = arrayListOf(FontInfo(spec, margin, lineHeight, finder))
    private var extraHeight = 0.0

    fun pushData(spec: FontSpec, margin: ParaMargin, lineHeight: Double?) {
        val last = stack.last()
        if (spec.typeface.isNullOrEmpty()) spec.typeface = last.spec.typeface
        if (spec.posture.isNullOrEmpty()) spec.posture = last.spec.posture
        if (spec.weight.isNullOrEmpty()) spec.weight = last.spec.weight
        if (spec.size == null || spec.size == 0.0 || spec.size!!.isNaN()) spec.size = last.spec.size
        if (spec.letterSpacing == null || spec.letterSpacing == 0.0 || spec.letterSpacing!!.isNaN()) spec.letterSpacing = last.spec.letterSpacing
        if (margin.top.isNaN()) margin.top = last.paraMargin.top
        if (margin.bottom.isNaN()) margin.bottom = last.paraMargin.bottom
        if (margin.left.isNaN()) margin.left = last.paraMargin.left
        if (margin.right.isNaN()) margin.right = last.paraMargin.right
        val info = FontInfo(spec, margin, lineHeight?.takeIf { it != 0.0 } ?: last.lineHeight, finder)
        if (info.pdfFont == null) info.pdfFont = last.pdfFont
        stack.add(info)
    }

    fun popFont() { stack.removeAt(stack.size - 1) }

    fun addPara() {
        val last = stack.last()
        extraHeight += last.paraMargin.top + last.paraMargin.bottom
    }

    fun addString(str: String?) {
        if (str.isNullOrEmpty()) return
        val last = stack.last()
        val fontSize = last.spec.size ?: 10.0
        val font = last.pdfFont
        val lines = str.split('\u2029', '\n')
        if (font != null) {
            val letterSpacing = last.spec.letterSpacing ?: 0.0
            val fontLineHeight = font.lineHeight?.takeIf { it != 0.0 } ?: 1.2
            val lineHeight = last.lineHeight?.takeIf { it != 0.0 } ?: (maxOf(1.2, fontLineHeight) * fontSize)
            val lineGap = font.lineGap ?: 0.2
            val firstLineHeight = maxOf(1.0, fontLineHeight - lineGap) * fontSize
            val scale = fontSize / 1000
            val fallback = font.fallbackWidth
            for (line in lines) {
                for ((w, u) in font.glyphs(line)) glyphs.add(Glyph((if (w == 0.0) fallback else w) * scale + letterSpacing, lineHeight, firstLineHeight, u, false, font, fontSize))
                glyphs.add(Glyph(0.0, 0.0, 0.0, "\n", true))
            }
        } else {
            for (line in lines) {
                for (c in line) glyphs.add(Glyph(fontSize, 1.2 * fontSize, fontSize, c.toString(), false))
                glyphs.add(Glyph(0.0, 0.0, 0.0, "\n", true))
            }
        }
        glyphs.removeAt(glyphs.size - 1)
    }

    /** The wrapped size; `lines`, when given, gets each line's characters as the wrapping cuts them. */
    fun compute(maxWidth: Double, lines: MutableList<TextLine>? = null): TextResult {
        var lineStart = 0
        fun cut(end: Int, h: Double, next: Int) {
            lines?.add(TextLine(glyphs.subList(lineStart, end).toList(), h))
            lineStart = next
        }
        var lastSpacePos = -1
        var lastSpaceWidth = 0.0
        var width = 0.0
        var height = 0.0
        var currentLineWidth = 0.0
        var currentLineHeight = 0.0
        var isBroken = false
        var isFirstLine = true
        var i = 0
        while (i < glyphs.size) {
            val g = glyphs[i]
            val glyphHeight = if (isFirstLine) g.firstLineHeight else g.lineHeight
            if (g.eol) {
                cut(i, currentLineHeight, i + 1)
                width = maxOf(width, currentLineWidth)
                currentLineWidth = 0.0
                height += currentLineHeight
                currentLineHeight = glyphHeight
                lastSpacePos = -1
                lastSpaceWidth = 0.0
                isFirstLine = false
            } else if (g.char == " ") {
                if (currentLineWidth + g.width > maxWidth) {
                    cut(i, currentLineHeight, i + 1)
                    width = maxOf(width, currentLineWidth)
                    currentLineWidth = 0.0
                    height += currentLineHeight
                    currentLineHeight = glyphHeight
                    lastSpacePos = -1
                    lastSpaceWidth = 0.0
                    isBroken = true
                    isFirstLine = false
                } else {
                    currentLineHeight = maxOf(glyphHeight, currentLineHeight)
                    lastSpaceWidth = currentLineWidth
                    currentLineWidth += g.width
                    lastSpacePos = i
                }
            } else if (currentLineWidth + g.width > maxWidth) {
                if (lastSpacePos != -1) cut(lastSpacePos, currentLineHeight, lastSpacePos + 1) else cut(i, currentLineHeight, i)
                height += currentLineHeight
                currentLineHeight = glyphHeight
                if (lastSpacePos != -1) {
                    i = lastSpacePos
                    width = maxOf(width, lastSpaceWidth)
                    currentLineWidth = 0.0
                    lastSpacePos = -1
                    lastSpaceWidth = 0.0
                } else {
                    width = maxOf(width, currentLineWidth)
                    currentLineWidth = g.width
                }
                isBroken = true
                isFirstLine = false
            } else {
                currentLineWidth += g.width
                currentLineHeight = maxOf(glyphHeight, currentLineHeight)
            }
            i++
        }
        cut(glyphs.size, currentLineHeight, glyphs.size)
        width = maxOf(width, currentLineWidth)
        height += currentLineHeight + extraHeight
        return TextResult(WIDTH_FACTOR * width, height, isBroken)
    }
}

private val VALID_STYLES = setOf(
    "color", "font", "font-family", "font-size", "font-stretch", "font-style", "font-weight", "margin", "margin-bottom", "margin-left",
    "margin-right", "margin-top", "letter-spacing", "line-height", "orphans", "page-break-after", "page-break-before", "page-break-inside",
    "tab-interval", "tab-stop", "text-align", "text-decoration", "text-indent", "vertical-align", "widows", "kerning-mode",
    "xfa-font-horizontal-scale", "xfa-font-vertical-scale", "xfa-spacerun", "xfa-tab-stops",
)

/** JS's split(sep, 2): at most two parts, the rest dropped. */
private fun split2(s: String, sep: String): List<String> = s.split(sep).take(2)

/** xhtml.js checkStyle: the allowed declarations of a style attribute, trimmed. */
internal fun xhtmlStyle(n: XfaNode): String = n.attr("style").orEmpty().split(";").filter { it.isNotBlank() }
    .map { split2(it, ":").map { t -> t.trim() } }.filter { it[0] in VALID_STYLES }.joinToString(";") { it.joinToString(":") }

private val JS_SPACES = Regex("[$JS_S]+")
private val CRLF = Regex("[\r\n]+")

/** XhtmlObject.$onText: line breaks dropped and spaces collapsed, unless the style asks for xfa-spacerun. */
private fun xhtmlText(s: String, style: String): String {
    val t = s.replace(CRLF, "")
    return if ("xfa-spacerun:yes" in style) t else t.replace(JS_SPACES, " ")
}

/** XhtmlObject.$pushGlyphs (and P's and Br's) for an XHTML element of rich text. */
internal fun pushGlyphs(n: XfaNode, measure: TextMeasure) {
    if (n.name == "br") { measure.addString("\n"); return }
    val style = xhtmlStyle(n)
    val spec = FontSpec(null, null, null, null, null)
    val margin = ParaMargin(Double.NaN, Double.NaN, Double.NaN, Double.NaN)
    var lineHeight: Double? = null
    for (decl in style.split(";")) {
        val kv = split2(decl, ":")
        val value = kv.getOrNull(1)
        when (kv[0]) {
            "font-family" -> spec.typeface = value?.let { stripQuotes(it) }
            "font-size" -> spec.size = measurement(value)
            "font-weight" -> spec.weight = value
            "font-style" -> spec.posture = value
            "letter-spacing" -> spec.letterSpacing = measurement(value)
            "margin" -> {
                // pdf.js splits on " \t" (the two characters), so a margin always has one value.
                val v = value.orEmpty().split(" \t").map { measurement(it) }
                when (v.size) {
                    1 -> { margin.top = v[0]; margin.bottom = v[0]; margin.left = v[0]; margin.right = v[0] }
                    2 -> { margin.top = v[0]; margin.bottom = v[0]; margin.left = v[1]; margin.right = v[1] }
                    3 -> { margin.top = v[0]; margin.bottom = v[2]; margin.left = v[1]; margin.right = v[1] }
                    4 -> { margin.top = v[0]; margin.left = v[1]; margin.bottom = v[2]; margin.right = v[3] }
                }
            }
            "margin-top" -> margin.top = measurement(value)
            "margin-bottom" -> margin.bottom = measurement(value)
            "margin-left" -> margin.left = measurement(value)
            "margin-right" -> margin.right = measurement(value)
            "line-height" -> lineHeight = measurement(value)
        }
    }
    measure.pushData(spec, margin, lineHeight)
    val content = n.content.orEmpty()
    if (n.children.isEmpty() && content.isNotEmpty()) {
        measure.addString(xhtmlText(content, style))
    } else {
        for (c in n.children) {
            if (c.name == "#text") measure.addString(xhtmlText(c.content.orEmpty(), style)) else pushGlyphs(c, measure)
        }
    }
    if (n.name == "p") {
        measure.addString("\n")
        measure.addPara()
    }
    measure.popFont()
}
