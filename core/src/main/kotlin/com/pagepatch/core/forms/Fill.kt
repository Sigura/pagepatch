package com.pagepatch.core.forms

import com.pagepatch.core.PdfError
import com.pagepatch.core.edit.FontEmbedder
import com.pagepatch.core.edit.deflate
import com.pagepatch.core.edit.num
import com.pagepatch.core.fonts.FontLookup
import com.pagepatch.core.fonts.FontRequest
import com.pagepatch.core.fonts.PdfFont
import com.pagepatch.core.fonts.parseFontName
import com.pagepatch.core.fonts.stripSubsetPrefix
import com.pagepatch.core.json.Json
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.PdfString
import com.pagepatch.core.pdf.streamBytes

/** A field the fill drew with another font than its /DA one, for the missing-glyph badge. */
class FieldFallback(val name: String, val font: String, val substitute: String?, val missing: String)

/**
 * Writes the final value of each filled field (the last fillField op per name wins, as ops are re-applied in
 * order) and its widgets' appearance: check boxes and radio buttons switch /AS between their states; text,
 * combo and list boxes get a new appearance stream in the field's /DA font and size. [xfaInitialize] goes to
 * [com.pagepatch.core.xfa.writeXfaFills].
 */
fun fillFields(doc: PdfDocument, fills: List<Pair<String, Json>>, fonts: FontEmbedder, lookup: FontLookup, warnings: MutableList<String>, xfaInitialize: Boolean = true): List<FieldFallback> {
    if (fills.isEmpty()) return emptyList()
    val info = readFields(doc)
    val byName = info.fields.associateBy { it.name }
    val last = LinkedHashMap<String, Json>()
    for ((name, v) in fills) last[name] = v
    // A dynamic XFA form is filled through its in-memory form, whose field names are XFA paths.
    if (info.xfaOnly) { com.pagepatch.core.xfa.writeXfaFills(doc, last.toList(), warnings, xfaInitialize); return emptyList() }
    val fallbacks = ArrayList<FieldFallback>()
    val form = doc.catalog.lookup("AcroForm") as PdfDict
    val xfa = ArrayList<XfaChange>()
    for ((name, v) in last) {
        val f = byName[name] ?: throw PdfError(PdfError.Code.INVALID_EDIT, "No form field \"$name\"")
        if (f.readOnly) throw PdfError(PdfError.Code.INVALID_EDIT, "Field \"$name\" is read-only")
        when (f.type) {
            FieldType.TEXT -> {
                val text = (v as Json.Str).value.let { if (f.maxLength > 0) it.take(f.maxLength) else it }
                f.dict.set("V", pdfText(text))
                for (w in f.widgets) appearance(doc, form, f, w, listOf(text), emptySet(), fonts, lookup, fallbacks)
                xfa.add(XfaChange(name, text))
            }
            FieldType.CHECKBOX -> {
                val on = (v as Json.Bool).value
                val state = if (on) f.widgets.firstNotNullOfOrNull { it.onState } ?: "Yes" else FormField.OFF
                f.dict.set("V", PdfName.of(state))
                for (w in f.widgets) w.dict.set("AS", PdfName.of(if (on && w.onState != null) w.onState else FormField.OFF))
                xfa.add(XfaChange(name, if (on) state else ""))
            }
            FieldType.RADIO -> {
                val state = (v as Json.Str).value
                if (f.widgets.none { it.onState == state }) throw PdfError(PdfError.Code.INVALID_EDIT, "Field \"$name\" has no option \"$state\"")
                f.dict.set("V", PdfName.of(state))
                for (w in f.widgets) w.dict.set("AS", PdfName.of(if (w.onState == state) state else FormField.OFF))
                xfa.add(XfaChange(name, state))
            }
            FieldType.COMBO -> {
                val text = (v as Json.Str).value
                if (!f.editableChoice && f.items.none { it.exportValue == text }) throw PdfError(PdfError.Code.INVALID_EDIT, "Field \"$name\" has no option \"$text\"")
                f.dict.set("V", pdfText(text))
                val shown = f.items.firstOrNull { it.exportValue == text }?.displayValue ?: text
                for (w in f.widgets) appearance(doc, form, f, w, listOf(shown), emptySet(), fonts, lookup, fallbacks)
                xfa.add(XfaChange(name, text))
            }
            FieldType.LIST -> {
                val chosen = when (v) {
                    is Json.Arr -> v.items.map { it.str }
                    else -> listOf(v.str)
                }
                for (c in chosen) if (f.items.none { it.exportValue == c }) throw PdfError(PdfError.Code.INVALID_EDIT, "Field \"$name\" has no option \"$c\"")
                f.dict.set("V", if (chosen.size == 1) pdfText(chosen[0]) else doc.context.array(*chosen.map { pdfText(it) }.toTypedArray()))
                // /I: the indices of the selection, which viewers read before /V for list boxes.
                f.dict.set("I", doc.context.array(*chosen.map { c -> PdfNumber(f.items.indexOfFirst { it.exportValue == c }.toDouble()) }.toTypedArray()))
                val rows = f.items.map { it.displayValue }
                val selected = f.items.withIndex().filter { it.value.exportValue in chosen }.map { it.index }.toSet()
                for (w in f.widgets) appearance(doc, form, f, w, rows, selected, fonts, lookup, fallbacks)
                xfa.add(XfaChange(name, null, chosen))
            }
        }
    }
    if (info.xfa) writeXfaDatasets(doc, xfa, warnings)
    for (fb in fallbacks) warnings.add("Field \"${fb.name}\": ${fb.font} has no glyph for \"${fb.missing}\"" + (fb.substitute?.let { "; drawn with $it" } ?: "; left out"))
    return fallbacks
}

/** ASCII as a literal string, anything else as UTF-16BE with a BOM, as pdf.js and pdf-lib write field values. */
internal fun pdfText(s: String): PdfObject =
    if (s.all { it.code in 0x20..0x7e }) PdfString(s.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")) else PdfHexString.fromText(s)

private class Da(val font: String?, val size: Double, val color: String)

/** The font name, size and fill color of a /DA string such as "/Helv 0 Tf 0 g". */
private fun parseDa(da: String?): Da {
    val t = da.orEmpty().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    var font: String? = null
    var size = 0.0
    var color = "0 g"
    for ((i, tok) in t.withIndex()) when (tok) {
        "Tf" -> if (i >= 2) { font = t[i - 2].removePrefix("/"); size = t[i - 1].toDoubleOrNull() ?: 0.0 }
        "g" -> if (i >= 1) color = "${t[i - 1]} g"
        "rg" -> if (i >= 3) color = "${t[i - 3]} ${t[i - 2]} ${t[i - 1]} rg"
        "k" -> if (i >= 4) color = "${t[i - 4]} ${t[i - 3]} ${t[i - 2]} ${t[i - 1]} k"
    }
    return Da(font, size, color)
}

/** A font that can show the text: the /DA font when it has every glyph, else an embedded fallback face. */
private class Shaper(val key: String, val fontRef: PdfObject, val encode: (String) -> Pair<String, Double>)

private const val PADDING = 2.0
private val PDF_LIB_SUBSET = Regex("-\\d+$")
private const val LINE = 1.15
private const val AUTO_MAX = 12.0

private fun appearance(
    doc: PdfDocument, form: PdfDict, f: FormField, w: Widget, lines: List<String>, selected: Set<Int>,
    fonts: FontEmbedder, lookup: FontLookup, fallbacks: MutableList<FieldFallback>,
) {
    val ctx = doc.context
    val width = w.rect[2] - w.rect[0]
    val height = w.rect[3] - w.rect[1]
    val parsed = parseDa(w.dict.lookup("DA")?.let { (it as? PdfString)?.decodeText() } ?: f.defaultAppearance)
    val dr = (form.lookup("DR") as? PdfDict)?.lookup("Font") as? PdfDict
    // A /DA without a font (pdf-lib writes "0 0 0 rg"): the font and size of the widget's current appearance.
    val old = (w.dict.lookup("AP") as? PdfDict)?.lookup("N") as? PdfStream
    val oldFonts = (old?.dict?.lookup("Resources") as? PdfDict)?.lookup("Font") as? PdfDict
    val oldTf = if (parsed.font != null || old == null) null else Regex("/(\\S+)\\s+(-?[\\d.]+)\\s+Tf").find(String(streamBytes(old), Charsets.ISO_8859_1))
    val da = if (oldTf == null) parsed else Da(oldTf.groupValues[1], oldTf.groupValues[2].toDoubleOrNull() ?: 0.0, parsed.color)
    val daRef = da.font?.let { dr?.get(it) ?: oldFonts?.get(it) }
    val daFont = (ctx.lookup(daRef) as? PdfDict)?.let { PdfFont(it) }
    // Line breaks are laid out, not drawn.
    val all = lines.joinToString("").filter { it != '\n' && it != '\r' }
    val shaper = shaperFor(daFont, da.font, daRef, all, fonts, lookup)
        ?: run {
            val missing = all.codePoints().toArray().map { String(Character.toChars(it)) }.distinct().firstOrNull { daFont == null || codeOf(daFont, it) == null } ?: ""
            // Subset names: "ABCDEF+Name", or pdf-lib's "Name-1234".
            val name = daFont?.baseName?.let { stripSubsetPrefix(it).replace(PDF_LIB_SUBSET, "") } ?: da.font ?: "?"
            val req = parseFontName(name).let { FontRequest(name, it.bold, it.italic, serif = false, mono = false) }
            // The field's own family first (a subset in the file lacks the new chars), then the closest face with them all.
            val face = lookup.findSubstitute(req)?.first?.let { lookup.loadFace(it) }?.takeIf { lookup.faceCovers(it, all) } ?: lookup.findFallback(req, all)
            fallbacks.add(FieldFallback(f.name, name, face?.face?.postscriptName, missing))
            face?.let { lf ->
                val ef = fonts.embed(lf)
                Shaper("TK1", ef.ref) { s ->
                    val sb = StringBuilder()
                    var adv = 0.0
                    s.codePoints().forEach { cp ->
                        val g = fonts.glyph(ef, String(Character.toChars(cp)))
                        for (b in g.bytes) sb.append(String.format("%02X", b))
                        adv += g.width
                    }
                    sb.toString() to adv
                }
            }
        }
    val size = when {
        da.size > 0 -> da.size
        f.type == FieldType.TEXT && !f.multiline && !f.comb || f.type == FieldType.COMBO -> {
            val fit = (height - 2 * PADDING) / LINE
            val tw = shaper?.encode?.invoke(all)?.second ?: 0.0
            minOf(AUTO_MAX, fit, if (tw > 0) (width - 2 * PADDING) * 1000 / tw else AUTO_MAX).coerceAtLeast(4.0)
        }
        else -> AUTO_MAX
    }
    val out = StringBuilder()
    out.append("/Tx BMC\nq\n")
    out.append("${num(1.0)} ${num(1.0)} ${num(width - 2)} ${num(height - 2)} re W n\n")
    fun text(x: Double, y: Double, s: String) {
        val sh = shaper ?: return
        out.append("BT\n/${sh.key} ${num(size)} Tf\n${da.color}\n${num(x)} ${num(y)} Td\n<${sh.encode(s).first}> Tj\nET\n")
    }
    fun widthOf(s: String) = (shaper?.encode?.invoke(s)?.second ?: 0.0) * size / 1000
    fun aligned(s: String, avail: Double, left: Double) = when (f.quadding) {
        1 -> left + (avail - widthOf(s)) / 2
        2 -> left + avail - widthOf(s)
        else -> left
    }
    val baseline = { top: Double -> top - size * 0.8 }
    when {
        f.type == FieldType.LIST -> {
            val rowH = size * LINE
            var top = height - PADDING
            for ((i, row) in lines.withIndex()) {
                if (i in selected) out.append("0.600006 0.756866 0.854904 rg\n${num(1.0)} ${num(top - rowH)} ${num(width - 2)} ${num(rowH)} re f\n")
                text(PADDING, baseline(top) - (rowH - size) / 2, row)
                top -= rowH
            }
        }
        f.comb -> {
            val cell = width / f.maxLength
            val s = lines[0]
            var i = 0
            s.codePoints().forEach { cp ->
                val ch = String(Character.toChars(cp))
                text(i * cell + (cell - widthOf(ch)) / 2, (height - size) / 2 + size * 0.2, ch)
                i++
            }
        }
        f.multiline -> {
            var top = height - PADDING
            for (line in wrap(lines[0], width - 2 * PADDING, ::widthOf)) {
                text(aligned(line, width - 2 * PADDING, PADDING), baseline(top), line)
                top -= size * LINE
            }
        }
        else -> text(aligned(lines[0], width - 2 * PADDING, PADDING), (height - size) / 2 + size * 0.2, lines[0])
    }
    out.append("Q\nEMC\n")
    val fontRes = ctx.dict()
    if (shaper != null) fontRes.set(shaper.key, shaper.fontRef)
    val dict = ctx.dict(
        "Type" to PdfName.of("XObject"), "Subtype" to PdfName.of("Form"), "Filter" to PdfName.of("FlateDecode"),
        "BBox" to ctx.array(PdfNumber(0.0), PdfNumber(0.0), PdfNumber(width), PdfNumber(height)),
        "Resources" to ctx.dict("Font" to fontRes),
    )
    val ap = ctx.register(PdfRawStream(dict, deflate(out.toString().toByteArray(Charsets.ISO_8859_1))))
    w.dict.set("AP", ctx.dict("N" to ap))
}

/** The /DA font when it can show every char of `text` (a simple font: one byte per char). */
private fun shaperFor(font: PdfFont?, key: String?, ref: PdfObject?, text: String, fonts: FontEmbedder, lookup: FontLookup): Shaper? {
    if (font == null || key == null || ref == null || font.isType0) return null
    val chars = text.codePoints().toArray().map { String(Character.toChars(it)) }
    if (chars.any { codeOf(font, it) == null }) return null
    return Shaper(key, ref) { s ->
        val sb = StringBuilder()
        var adv = 0.0
        s.codePoints().forEach { cp ->
            val code = codeOf(font, String(Character.toChars(cp)))!!
            sb.append(String.format("%02X", code))
            adv += font.widthOf(code)
        }
        sb.toString() to adv
    }
}

private val codeCache = java.util.WeakHashMap<PdfFont, Map<String, Int>>()

/** The one-byte code of a char in a simple font's encoding, through its Unicode mapping. */
private fun codeOf(font: PdfFont, ch: String): Int? = codeCache.getOrPut(font) {
    val m = HashMap<String, Int>()
    for (code in 0..255) font.unicodeOf(code)?.let { u -> if (u.isNotEmpty()) m.putIfAbsent(u, code) }
    m
}[ch]

/** Words onto lines no wider than `max`; a word wider than a line is cut by chars. Line breaks in the text are kept. */
internal fun wrap(text: String, max: Double, width: (String) -> Double): List<String> {
    val out = ArrayList<String>()
    for (para in text.split("\n")) {
        var line = ""
        for (word in para.split(" ")) {
            val tryLine = if (line.isEmpty()) word else "$line $word"
            if (width(tryLine) <= max || line.isEmpty() && width(word) <= max) { line = tryLine; continue }
            if (line.isNotEmpty()) out.add(line)
            line = ""
            var piece = ""
            for (c in word) {
                if (width(piece + c) > max && piece.isNotEmpty()) { out.add(piece); piece = "" }
                piece += c
            }
            line = piece
        }
        out.add(line)
    }
    return out
}

/** The fillField ops of a list, in order: field name and value. */
fun fieldFills(ops: List<com.pagepatch.core.edit.EditOp>): List<Pair<String, Json>> =
    ops.filterIsInstance<com.pagepatch.core.edit.EditOp.FillField>().map { it.name to it.value }


/** A field's value as hybrid XFA keeps it in datasets: text, or one `<value>` per selected option of a list box. */
class XfaChange(val path: String, val text: String?, val values: List<String>? = null)

/**
 * Writes filled values into the XFA datasets of a hybrid form, as pdf.js's writeXFADataForAcroform does: the
 * field's full name is a path into the data (`form1[0].page1[0].name[0]`), found from the top or, failing that,
 * by its last part alone. One change from pdf.js: the datasets are read as UTF-8, where pdf.js reads them as
 * Latin-1 and so garbles non-ASCII data of fields it doesn't fill.
 */
fun writeXfaDatasets(doc: PdfDocument, changes: List<XfaChange>, warnings: MutableList<String>) {
    if (changes.isEmpty()) return
    val form = doc.catalog.lookup("AcroForm") as? PdfDict ?: return
    val xfa = form.lookup("XFA") ?: return
    if (xfa !is PdfArray) { warnings.add("The XFA form is a single stream; only its AcroForm fields were filled"); return }
    var ref: PdfObject? = null
    for (i in 0 until xfa.size() - 1 step 2) if (text(xfa.lookup(i)) == "datasets") ref = xfa.items[i + 1]
    val stream = doc.context.lookup(ref) as? PdfStream
    if (ref !is PdfRef || stream == null) { warnings.add("The XFA form has no datasets; only its AcroForm fields were filled"); return }
    val root = XmlNode.parse(utf8OrLatin1(streamBytes(stream)))
        ?: run { warnings.add("The XFA datasets are not well-formed XML; only the AcroForm fields were filled"); return }
    for (c in changes) {
        val path = parseXfaPath(c.path)
        val node = root.search(path, 0) ?: if (path.size > 1) root.search(listOf(path.last()), 0) else null
        if (node == null) { warnings.add("Field \"${c.path}\" has no node in the XFA data"); continue }
        node.children = c.values?.map { XmlNode("value", it) }?.toMutableList() ?: mutableListOf(XmlNode("#text", c.text))
    }
    val xml = StringBuilder().also { root.dump(it) }.toString()
    val dict = doc.context.dict("Type" to PdfName.of("EmbeddedFile"), "Filter" to PdfName.of("FlateDecode"))
    doc.context.assign(ref, PdfRawStream(dict, deflate(xml.toByteArray(Charsets.ISO_8859_1))))
}

// Bytes that aren't UTF-8 are read as pdf.js reads every datasets stream, one char per byte.
private fun utf8OrLatin1(b: ByteArray): String = try {
    Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b)).toString()
} catch (e: java.nio.charset.CharacterCodingException) {
    String(b, Charsets.ISO_8859_1)
}

private class XfaStep(val name: String, val pos: Int)

private val XFA_POSITION = Regex("(.+)\\[(\\d+)]$")

private fun parseXfaPath(path: String) = path.split(".").map { c ->
    XFA_POSITION.find(c)?.let { XfaStep(it.groupValues[1], it.groupValues[2].toInt()) } ?: XfaStep(c, 0)
}

/** pdf.js's SimpleDOMNode with its parser (SimpleXMLParser over XMLParserBase): whitespace text, PIs and comments are dropped. */
private class XmlNode(val name: String, val value: String? = null) {
    var children: MutableList<XmlNode>? = null
    var attributes: List<Pair<String, String>> = emptyList()

    // The search of SimpleDOMNode.searchNode, kept as it is: depth first for the first step's name, then the next steps below it.
    fun search(paths: List<XfaStep>, pos: Int): XmlNode? {
        if (pos >= paths.size) return this
        val step = paths[pos]
        if (step.name.startsWith("#") && pos < paths.size - 1) return search(paths, pos + 1)
        val stack = ArrayList<Pair<XmlNode, Int>>()
        var node = this
        while (true) {
            if (step.name == node.name) {
                if (step.pos == 0) {
                    node.search(paths, pos + 1)?.let { return it }
                } else if (stack.isEmpty()) {
                    return null
                } else {
                    val (parent) = stack.removeAt(stack.size - 1)
                    var siblingPos = 0
                    for (child in parent.children!!) if (step.name == child.name) {
                        if (siblingPos == step.pos) return child.search(paths, pos + 1)
                        siblingPos++
                    }
                    return node.search(paths, pos + 1)
                }
            }
            val kids = node.children
            if (!kids.isNullOrEmpty()) {
                stack.add(node to 0)
                node = kids[0]
            } else if (stack.isEmpty()) {
                return null
            } else {
                while (stack.isNotEmpty()) {
                    val (parent, at) = stack.removeAt(stack.size - 1)
                    if (at + 1 < parent.children!!.size) {
                        stack.add(parent to at + 1)
                        node = parent.children!![at + 1]
                        break
                    }
                }
                if (stack.isEmpty()) return null
            }
        }
    }

    fun dump(out: StringBuilder) {
        if (name == "#text") { out.append(com.pagepatch.core.xfa.xmlEscape(value.orEmpty())); return }
        out.append('<').append(name)
        for ((n, v) in attributes) out.append(' ').append(n).append("=\"").append(com.pagepatch.core.xfa.xmlEscape(v)).append('"')
        val kids = children
        when {
            !kids.isNullOrEmpty() -> { out.append('>'); for (k in kids) k.dump(out); out.append("</").append(name).append('>') }
            !value.isNullOrEmpty() -> out.append('>').append(com.pagepatch.core.xfa.xmlEscape(value)).append("</").append(name).append('>')
            else -> out.append("/>")
        }
    }

    companion object {
        /** The document element, or null where pdf.js's parser stops with an error. */
        fun parse(s: String): XmlNode? = XmlParser(s).run()
    }
}

private class XmlParser(s: String) : com.pagepatch.core.xfa.XmlTokenizer(s) {
    private var fragment = ArrayList<XmlNode>()
    private val stack = ArrayList<ArrayList<XmlNode>>()

    fun run(): XmlNode? = if (parse()) fragment.firstOrNull() else null

    override fun onText(text: String) {
        if (!text.all { it == ' ' || it == '\n' || it == '\r' || it == '\t' }) fragment.add(XmlNode("#text", text))
    }

    override fun onCdata(text: String) {
        fragment.add(XmlNode("#text", text))
    }

    override fun onBegin(name: String, attributes: List<Pair<String, String>>, empty: Boolean) {
        val node = XmlNode(name)
        node.attributes = attributes
        val kids = ArrayList<XmlNode>()
        node.children = kids
        fragment.add(node)
        if (!empty) { stack.add(fragment); fragment = kids }
    }

    override fun onEnd(name: String) {
        fragment = if (stack.isEmpty()) ArrayList() else stack.removeAt(stack.size - 1)
    }
}
