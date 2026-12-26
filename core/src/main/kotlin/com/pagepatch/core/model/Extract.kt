package com.pagepatch.core.model

import com.pagepatch.core.Rect
import com.pagepatch.core.mul
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfPage
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.streamBytes
import java.io.ByteArrayOutputStream

/** Port of model/extract.ts. */
class PageAnalysis(
    val pageIndex: Int,
    val interp: InterpretResult,
    val boxes: List<BoxInternal>,
    val tables: List<TableInternal>,
    /** Table models read from the page's /PieceInfo. */
    val stored: List<StoredTable>,
    val model: PageModel,
)

fun pageContentBytes(page: PdfPage): ByteArray {
    val contents = page.node.contents() ?: return ByteArray(0)
    val out = ByteArrayOutputStream()
    if (contents is PdfArray) {
        for (i in 0 until contents.size()) {
            val s = contents.lookup(i)
            if (s is PdfStream) {
                out.write(streamBytes(s))
                out.write(0x0a)
            }
        }
    } else if (contents is PdfStream) {
        out.write(streamBytes(contents))
    }
    return out.toByteArray()
}

fun toTextRun(r: RunInternal, pageIndex: Int) = TextRun(
    id = r.id,
    pageIndex = pageIndex,
    text = r.text,
    bbox = r.bbox,
    fontRef = r.font.ref?.let { "${it.objectNumber} ${it.generationNumber} R" } ?: "/${r.state.fontKey}",
    fontName = r.font.cleanName,
    fontSize = r.state.size,
    color = plainColor(r.fill),
    matrix = mul(r.tm, r.ctm),
    charSpacing = r.state.charSpacing,
    wordSpacing = r.state.wordSpacing,
    horizontalScale = r.state.hScale * 100,
    decodable = r.decodable,
    contentStreamRef = ContentRef(r.streamId, r.opIndex, r.opIndex + 1),
)

fun toTextBox(b: BoxInternal, pageIndex: Int) = TextBox(b.id, b.runs.map { toTextRun(it, pageIndex) }, b.bbox, b.lineHeight, b.align, b.text)

private const val MAX_BACKGROUNDS = 2000

/** Filled paths and images big enough to sit behind text, in paint order. Thin fills are rules, not backgrounds. */
fun pageBackgrounds(interp: InterpretResult): List<Background> {
    class Item(val seq: Int, val bg: Background)
    val items = ArrayList<Item>()
    fun big(r: Rect) = r.x1 - r.x0 > 3 && r.y1 - r.y0 > 3
    for (p in interp.paths) {
        if (p.paint != "fill" && p.paint != "fillStroke") continue
        val xs = p.rects.flatMap { listOf(it.x0, it.x1) } + p.segments.flatMap { listOf(it.x0, it.x1) }
        val ys = p.rects.flatMap { listOf(it.y0, it.y1) } + p.segments.flatMap { listOf(it.y0, it.y1) }
        if (xs.isEmpty()) continue
        val bbox = Rect(
            xs.fold(Double.POSITIVE_INFINITY, Math::min), ys.fold(Double.POSITIVE_INFINITY, Math::min),
            xs.fold(Double.NEGATIVE_INFINITY, Math::max), ys.fold(Double.NEGATIVE_INFINITY, Math::max),
        )
        if (!big(bbox)) continue
        items.add(Item(p.seq, Background(bbox, if (p.fill.space == "other") null else plainColor(p.fill))))
    }
    for (im in interp.images) if (big(im.bbox)) items.add(Item(im.seq, Background(im.bbox, null)))
    return items.sortedBy { it.seq }.takeLast(MAX_BACKGROUNDS).map { it.bg }
}

fun analyzePage(doc: PdfDocument, pageIndex: Int, fonts: FontCache, defs: List<TableDefinition> = emptyList(), checkCancel: () -> Unit = {}): PageAnalysis {
    val page = doc.page(pageIndex)
    val interp = interpretPage(doc.context, pageIndex, pageContentBytes(page), page.node.resources(), fonts, checkCancel)
    val stored = readStoredTables(page)
    val tables = detectTables(pageIndex, interp.paths, interp.runs, defs, stored.tables, interp.images)
    val rulings = pageRulings(interp.paths)
    val inTables = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<RunInternal, Boolean>())
    tables.forEach { inTables.addAll(it.runs) }
    val boxes = groupBoxes(groupLines(interp.runs.filter { it !in inTables }))
    val mb = page.mediaBox()
    val cb = page.cropBox()
    val width = mb[2]
    val height = mb[3]
    val view = Rect(cb[0], cb[1], cb[0] + cb[2], cb[1] + cb[3])
    val warnings = ArrayList(interp.warnings)
    stored.warning?.let { warnings.add(it) }
    for (s in interp.streams.values) {
        if (s.uses > 1) warnings.add("Form XObject ${s.id} is painted ${s.uses} times; editing its text changes every copy")
    }
    val fontWarnings = LinkedHashSet<String>()
    for (r in interp.runs) for (w in r.font.warnings) fontWarnings.add("${r.font.cleanName}: $w")
    warnings.addAll(fontWarnings)
    val undecodable = interp.runs.filter { !it.decodable && it.codes.isNotEmpty() }
    if (undecodable.isNotEmpty()) {
        val names = LinkedHashSet(undecodable.map { it.font.cleanName }).joinToString(", ")
        warnings.add("${undecodable.size} text runs can't be decoded to Unicode (fonts: $names); they can be moved or deleted but not edited")
    }
    var editable = true
    if (interp.runs.isEmpty()) {
        val pageArea = width * height
        val imageArea = interp.images.fold(0.0) { s, i -> s + Math.max(0.0, i.bbox.x1 - i.bbox.x0) * Math.max(0.0, i.bbox.y1 - i.bbox.y0) }
        if (imageArea > 0.4 * pageArea) {
            editable = false
            warnings.add("Scanned page: it has no text layer, only images. Text editing needs OCR, which this toolkit does not do.")
        }
    }
    return PageAnalysis(
        pageIndex, interp, boxes, tables, stored.tables,
        PageModel(
            pageIndex = pageIndex,
            width = width,
            height = height,
            rotate = page.rotation(),
            view = view,
            textBoxes = boxes.map { toTextBox(it, pageIndex) },
            tables = tables.map { it.table },
            backgrounds = pageBackgrounds(interp),
            rulings = rulings,
            junctions = pageJunctions(rulings),
            editable = editable,
            warnings = warnings,
        ),
    )
}

/** `defs` are defineTable setups, keyed by page index. */
fun analyzeDocument(doc: PdfDocument, defs: Map<Int, List<TableDefinition>> = emptyMap(), checkCancel: () -> Unit = {}): List<PageAnalysis> {
    val fonts = FontCache()
    return doc.pages().indices.map { analyzePage(doc, it, fonts, defs[it] ?: emptyList(), checkCancel) }
}
