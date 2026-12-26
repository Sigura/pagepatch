package com.pagepatch.core.fonts

import com.pagepatch.core.json.Json
import java.text.Collator
import java.util.Locale

/** Port of fonts/lookup.ts without the file system: faces come from a `FontSource` the app or a test provides. */

/** `id` is an SPDX-like name for free licences, else "proprietary" (licence text that isn't a known free one) or "unknown". */
class FontLicense(val id: String, val free: Boolean, val url: String? = null)

class FontFace(
    /** Where the bytes come from, as the source names it (a path, an asset name); faces are ranked by it. */
    val file: String,
    /** Face number inside a .ttc/.otc collection. */
    val face: Int?,
    val postscriptName: String,
    val family: String,
    /** Typographic family and style (name IDs 16/17), for display. */
    val typoFamily: String,
    val style: String,
    /** local, bundled or system. */
    val source: String,
    val license: FontLicense,
    /** OS/2 fsType: restricted-licence and bitmap-only fonts may not be embedded, no-subsetting ones only whole. */
    val embeddable: Boolean,
    val subset: Boolean,
    val bold: Boolean,
    val italic: Boolean,
    val serif: Boolean,
    val mono: Boolean,
    /** cmap coverage as sorted [first, last] code point pairs, so fallback search needn't load faces. */
    val coverage: IntArray,
) {
    val key: String get() = if (face == null) file else "$file#$face"

    /** For an index cached by the app, so faces needn't be described again on each start. */
    fun toJson(): Json = Json.obj(
        "file" to Json.Str(file), "face" to face?.let { Json.Num(it.toDouble()) }, "postscriptName" to Json.Str(postscriptName),
        "family" to Json.Str(family), "typoFamily" to Json.Str(typoFamily), "style" to Json.Str(style), "source" to Json.Str(source),
        "license" to Json.obj("id" to Json.Str(license.id), "free" to Json.Bool(license.free), "url" to license.url?.let { Json.Str(it) }),
        "embeddable" to Json.Bool(embeddable), "subset" to Json.Bool(subset), "bold" to Json.Bool(bold), "italic" to Json.Bool(italic),
        "serif" to Json.Bool(serif), "mono" to Json.Bool(mono), "coverage" to Json.Arr(coverage.map { Json.Num(it.toDouble()) }),
    )

    companion object {
        fun fromJson(j: Json): FontFace {
            val o = j.obj
            val l = o.getValue("license").obj
            return FontFace(
                o.getValue("file").str, o["face"]?.num?.toInt(), o.getValue("postscriptName").str, o.getValue("family").str,
                o.getValue("typoFamily").str, o.getValue("style").str, o.getValue("source").str,
                FontLicense(l.getValue("id").str, l.getValue("free").bool, l["url"]?.str),
                o.getValue("embeddable").bool, o.getValue("subset").bool, o.getValue("bold").bool, o.getValue("italic").bool,
                o.getValue("serif").bool, o.getValue("mono").bool, o.getValue("coverage").arr.map { it.num.toInt() }.toIntArray(),
            )
        }
    }
}

/** The fonts `core` may use for S2 and S3, in ranking order (local, then bundled, then system). */
interface FontSource {
    fun list(): List<FontFace>
    /** The font file a face was described from; a collection member is extracted by `loadFace`. */
    fun bytes(face: FontFace): ByteArray
}

class FontRequest(val name: String, val bold: Boolean, val italic: Boolean, val serif: Boolean, val mono: Boolean)

/** A face with its parsed program, as `loadFace` returns it. */
class LoadedFace(val face: FontFace, val bytes: ByteArray, val font: SfntFont)

/** Groups of metric-compatible families (same advance widths), keyed by normalized family. */
private val METRIC_GROUPS = listOf(
    listOf("arial", "helvetica", "liberationsans", "arimo", "nimbussans", "nimbussansl", "texgyreheros"),
    listOf("timesnewroman", "times", "timesroman", "liberationserif", "tinos", "nimbusroman", "nimbusromanno9l", "texgyretermes"),
    listOf("couriernew", "courier", "liberationmono", "cousine", "nimbusmono", "nimbusmonops", "texgyrecursor"),
    listOf("arialnarrow", "helveticanarrow", "liberationsansnarrow"),
    listOf("calibri", "carlito"),
    listOf("cambria", "caladea"),
    listOf("georgia", "gelasio"),
)

private val SEPARATORS = Regex("[\\s_-]")
private val PS_SUFFIX = Regex("(psmt|mt|ps)$")

fun normalizeFamily(s: String): String = s.lowercase(Locale.ROOT).replace(SEPARATORS, "").replace(PS_SUFFIX, "")

class ParsedFontName(val family: String, val bold: Boolean, val italic: Boolean)

private val NAME_SPLIT = Regex("^(.*?)[,-]([^,-]*)$")
private val BOLD = Regex("bold|black|heavy|semibold|demi", RegexOption.IGNORE_CASE)
private val ITALIC = Regex("italic|oblique|kursiv", RegexOption.IGNORE_CASE)

/** Splits a PostScript-style font name ("TimesNewRomanPS-BoldItalicMT", "Arial,Bold") into family and style. */
fun parseFontName(name: String): ParsedFontName {
    val m = NAME_SPLIT.find(name)
    val fam = m?.groupValues?.get(1) ?: name
    val style = m?.groupValues?.get(2) ?: ""
    return ParsedFontName(normalizeFamily(fam), BOLD.containsMatchIn(style), ITALIC.containsMatchIn(style))
}

private val FREE_LICENSES: List<Pair<String, Regex>> = listOf(
    "OFL-1.1" to Regex("open font licen[cs]e|scripts\\.sil\\.org/OFL|openfontlicense\\.org|\\bOFL\\b", RegexOption.IGNORE_CASE),
    "Apache-2.0" to Regex("apache licen[cs]e|apache\\.org/licenses", RegexOption.IGNORE_CASE),
    // Bitstream Vera's text is MIT-like, so it is matched first.
    "Bitstream-Vera" to Regex("bitstream vera|dejavu", RegexOption.IGNORE_CASE),
    "MIT" to Regex("\\bMIT licen[cs]e|opensource\\.org/licenses/MIT|permission is hereby granted, free of charge", RegexOption.IGNORE_CASE),
    "UFL-1.0" to Regex("ubuntu font licen[cs]e", RegexOption.IGNORE_CASE),
    "GPL-2.0-with-font-exception" to Regex("liberation ?fonts? ?licen[cs]e|GNU General Public Licen[cs]e|gnu\\.org/licenses/gpl", RegexOption.IGNORE_CASE),
    "GUST" to Regex("GUST font licen[cs]e", RegexOption.IGNORE_CASE),
    "LPPL" to Regex("LaTeX Project Public Licen[cs]e", RegexOption.IGNORE_CASE),
    "public-domain" to Regex("public domain", RegexOption.IGNORE_CASE),
)

/** Name-table licence description and URL (IDs 13/14), else a licence file shipped with the font (`licenseText`), else the copyright notice. */
fun fontLicense(f: SfntFont, licenseText: String?): FontLicense {
    val url = f.name("licenseURL")
    val sources = listOf(listOfNotNull(f.name("license"), url).filter { it.isNotEmpty() }.joinToString(" "), licenseText ?: "", f.name("copyright") ?: "")
    for (text in sources) {
        val hit = if (text.isNotEmpty()) FREE_LICENSES.firstOrNull { (_, re) -> re.containsMatchIn(text) } else null
        if (hit != null) return FontLicense(hit.first, true, url)
    }
    return FontLicense(if (sources[0].isNotEmpty()) "proprietary" else "unknown", false, url)
}

private val MONO_NAME = Regex("mono|courier|code", RegexOption.IGNORE_CASE)
private val SANS = Regex("sans", RegexOption.IGNORE_CASE)
private val SERIF_NAME = Regex("serif|roman|times", RegexOption.IGNORE_CASE)
private val BOLD_STYLE = Regex("bold|black|heavy", RegexOption.IGNORE_CASE)
private val ITALIC_STYLE = Regex("italic|oblique", RegexOption.IGNORE_CASE)

/**
 * lookup.ts's `describe` for one program: `bytes` is a standalone sfnt (a collection member already extracted),
 * `licenseText` the licence file shipped next to the font, if any.
 */
fun describeFace(bytes: ByteArray, file: String, source: String, face: Int? = null, licenseText: String? = null): FontFace {
    val f = SfntFont(bytes)
    val os2 = f.os2
    val sub = f.name("fontSubfamily") ?: ""
    val family = f.name("fontFamily") ?: ""
    val ps = f.name("postscriptName") ?: ""
    val nameText = "${f.name("fontFamily")} ${f.name("postscriptName")}"
    val mono = (if (f.has("post")) f.isFixedPitch != 0L else false) || MONO_NAME.containsMatchIn(nameText)
    val panose = os2?.panose
    var serif: Boolean? = null
    if (panose != null && panose[0] == 2 && panose[1] >= 2) serif = panose[1] < 11
    if (SANS.containsMatchIn(nameText)) serif = false
    else if (SERIF_NAME.containsMatchIn(nameText)) serif = true
    if (serif == null) {
        val cls = (os2?.sFamilyClass ?: 0) shr 8
        serif = cls in 1..7 && cls != 6
    }
    val fsType = os2?.fsType ?: 0
    return FontFace(
        file, face, ps, family, f.name("preferredFamily") ?: family, f.name("preferredSubfamily") ?: sub, source,
        fontLicense(f, licenseText),
        embeddable = fsType and 2 == 0 && fsType and 0x200 == 0,
        subset = fsType and 0x100 == 0,
        bold = (os2?.usWeightClass ?: 400) >= 600 || (os2?.fsSelection ?: 0) and 32 != 0 || BOLD_STYLE.containsMatchIn(sub),
        italic = (os2?.fsSelection ?: 0) and 1 != 0 || f.italicAngle != 0.0 || ITALIC_STYLE.containsMatchIn(sub),
        serif = serif, mono = mono, coverage = f.coverage(),
    )
}

/** Every face of a font file: one, or each member of a collection. */
fun describeFile(bytes: ByteArray, file: String, source: String, licenseText: String? = null): List<FontFace> {
    val members = SfntFont.collectionOffsets(bytes) ?: return listOf(describeFace(bytes, file, source, null, licenseText))
    return members.indices.map { describeFace(SfntFont.extractSfnt(bytes, it), file, source, it, licenseText) }
}

/** A font file the user adds: its faces, or an [UnsupportedFontException] when edits couldn't draw with it. */
fun describeUserFont(bytes: ByteArray, file: String): List<FontFace> {
    val faces = try {
        describeFile(bytes, file, "local")
    } catch (e: RuntimeException) {
        throw UnsupportedFontException(UnsupportedFontException.Reason.UNREADABLE, e)
    }
    val members = SfntFont.collectionOffsets(bytes)?.indices?.map { SfntFont.extractSfnt(bytes, it) } ?: listOf(bytes)
    if (members.any { SfntFont(it).let { f -> !f.has("glyf") && (f.has("CFF ") || f.has("CFF2")) } }) {
        throw UnsupportedFontException(UnsupportedFontException.Reason.CFF_OUTLINES)
    }
    return faces
}

class UnsupportedFontException(val reason: Reason, cause: Throwable? = null) : Exception(reason.name, cause) {
    enum class Reason { UNREADABLE, CFF_OUTLINES }
}

private fun rangesHave(ranges: IntArray, cp: Int): Boolean {
    var lo = 0
    var hi = ranges.size / 2 - 1
    while (lo <= hi) {
        val mid = (lo + hi) shr 1
        if (cp < ranges[2 * mid]) hi = mid - 1
        else if (cp > ranges[2 * mid + 1]) lo = mid + 1
        else return true
    }
    return false
}

/** The faces of a source and the faces loaded from it, for one document's edits. */
class FontLookup(private val source: FontSource) {
    val faces: List<FontFace> by lazy { source.list() }
    private val loaded = HashMap<String, LoadedFace>()
    val loadedFaceCount: Int get() = loaded.size

    fun loadFace(face: FontFace): LoadedFace = loaded.getOrPut(face.key) {
        val raw = source.bytes(face)
        val bytes = if (face.face == null) raw else SfntFont.extractSfnt(raw, face.face)
        LoadedFace(face, bytes, SfntFont(bytes))
    }

    fun faceCovers(face: LoadedFace, text: String): Boolean =
        text.codePoints().allMatch { it == '\n'.code || face.font.hasGlyphForCodePoint(it) }

    enum class How { POSTSCRIPT, FAMILY, ALIAS }

    /**
     * S2 lookup: PostScript name, then family + style, then a metric-compatible family with the same style. Only
     * these count as substitutes; anything looser is an S3 fallback.
     */
    fun findSubstitute(req: FontRequest): Pair<FontFace, How>? {
        val faces = faces.filter { it.embeddable }
        faces.firstOrNull { it.postscriptName.lowercase(Locale.ROOT) == req.name.lowercase(Locale.ROOT) }?.let { return it to How.POSTSCRIPT }
        val family = parseFontName(req.name).family
        fun sameStyle(f: FontFace) = f.bold == req.bold && f.italic == req.italic
        faces.firstOrNull { sameStyle(it) && normalizeFamily(it.family) == family }?.let { return it to How.FAMILY }
        val group = METRIC_GROUPS.firstOrNull { family in it } ?: return null
        for (member in group) faces.firstOrNull { sameStyle(it) && normalizeFamily(it.family) == member }?.let { return it to How.ALIAS }
        return null
    }

    /** S3c: the closest face with glyphs for all of `text` (serif/sans, fixed pitch, weight, slant). */
    fun findFallback(req: FontRequest, text: String): LoadedFace? {
        val family = parseFontName(req.name).family
        val group = METRIC_GROUPS.firstOrNull { family in it }
        fun score(f: FontFace) = (if (f.serif == req.serif) 8 else 0) + (if (f.mono == req.mono) 8 else 0) +
            (if (f.bold == req.bold) 4 else 0) + (if (f.italic == req.italic) 2 else 0) + (if (group?.contains(normalizeFamily(f.family)) == true) 1 else 0)
        // JS localeCompare; Java's collator agrees with ICU's root order on the ASCII paths and asset names faces use.
        val collator = Collator.getInstance(Locale.ROOT)
        val ranked = faces.filter { it.embeddable }.sortedWith { a, b -> (score(b) - score(a)).takeIf { it != 0 } ?: collator.compare(a.file, b.file) }
        val cps = text.codePoints().toArray().filter { it != '\n'.code }.distinct()
        val hit = ranked.firstOrNull { f -> cps.all { rangesHave(f.coverage, it) } } ?: return null
        return loadFace(hit)
    }
}
