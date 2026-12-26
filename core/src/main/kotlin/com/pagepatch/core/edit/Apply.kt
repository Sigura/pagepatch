package com.pagepatch.core.edit

import com.pagepatch.core.Rect
import com.pagepatch.core.jsHypot
import com.pagepatch.core.content.Operand
import com.pagepatch.core.content.StreamPatch
import com.pagepatch.core.content.applyPatch
import com.pagepatch.core.content.serializeOp
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.BoxInternal
import com.pagepatch.core.model.PageAnalysis
import com.pagepatch.core.model.PageModel
import com.pagepatch.core.model.RunInternal
import com.pagepatch.core.model.StreamInfo
import com.pagepatch.core.model.TextBox
import com.pagepatch.core.model.FontCache
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.core.model.analyzePage
import com.pagepatch.core.model.headerRowsOf
import com.pagepatch.core.model.ImageItem
import com.pagepatch.core.model.PathItem
import com.pagepatch.core.model.StoredTable
import com.pagepatch.core.model.pdfDate
import com.pagepatch.core.model.toJson
import com.pagepatch.core.model.writeStoredTables
import com.pagepatch.core.model.num as jnum
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.saveClassic
import com.pagepatch.core.save.snapshotObjects
import com.pagepatch.core.save.writeIncremental
import com.pagepatch.core.fonts.FontLookup
import com.pagepatch.core.fonts.FontRequest
import com.pagepatch.core.fonts.FontSource
import com.pagepatch.core.fonts.JS_S
import com.pagepatch.core.fonts.parseFontName
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.Normalizer

/**
 * Port of edit/apply.ts: text boxes (replace, restyle, move, delete, new text) with the original font (S1), a
 * substitute (S2) or emulated glyphs (S3), tables, arranged pages, deskew and the page flow.
 */

class StrategyReport(
    val elementId: String,
    val pageIndex: Int,
    var strategy: String,
    val fontName: String,
    var substituteFont: String? = null,
    val glyphs: GlyphCounts,
    val warnings: MutableList<String>,
    /** New text sets `substituteFont` on a report that already exists, so the key comes last, as in the reference's object. */
    private val substituteLast: Boolean = false,
) {
    fun toJson(): Json {
        val sub = substituteFont?.let { Json.Str(it) }
        return Json.obj(
            "elementId" to Json.Str(elementId), "pageIndex" to jnum(pageIndex), "strategy" to Json.Str(strategy), "fontName" to Json.Str(fontName),
            "substituteFont" to if (substituteLast) null else sub,
            "glyphs" to Json.obj("original" to jnum(glyphs.original), "composed" to jnum(glyphs.composed), "fallback" to jnum(glyphs.fallback), "substitute" to jnum(glyphs.substitute)),
            "warnings" to Json.Arr(warnings.map { Json.Str(it) }),
            "substituteFont" to if (substituteLast) sub else null,
        )
    }
}

class ApplyResult(
    val bytes: ByteArray,
    val reports: List<StrategyReport>,
    val warnings: List<String>,
    /** Page models of the original with the edits applied (element IDs stay those of the original). */
    val pages: List<PageModel>,
    /** Pages whose content was pushed past the bottom of the body area. */
    val overflows: List<PageOverflow> = emptyList(),
    val continuations: List<Continuation> = emptyList(),
    /** Filled form fields drawn with a fallback font, for the missing-glyph badge. */
    val fieldFallbacks: List<com.pagepatch.core.forms.FieldFallback> = emptyList(),
)

/**
 * Content past the bottom of the body area. `needsPage`: it runs past the last page and no setPageFlow op says how to
 * add pages. `needsLayout`: scanned pages the flow reaches that have no scanLayout op yet. `pageNumber`: text of the
 * last page's header/footer that looks like a page number, which a copy page would repeat.
 */
class PageOverflow(val pageIndex: Int, val by: Double, val needsLayout: List<Int>? = null, val pageNumber: String? = null, val needsPage: Boolean? = null) {
    fun toJson() = Json.obj(
        "pageIndex" to jnum(pageIndex), "by" to jnum(by), "needsLayout" to needsLayout?.let { l -> Json.Arr(l.map { jnum(it) }) },
        "pageNumber" to pageNumber?.let { Json.Str(it) }, "needsPage" to needsPage?.let { Json.Bool(it) },
    )
}

/** A table the flow cuts whose header rows no tableContinuation op decides about; `pageIndex`: where the continued part starts. */
class Continuation(val tableId: String, val pageIndex: Int) {
    fun toJson() = Json.obj("tableId" to Json.Str(tableId), "pageIndex" to jnum(pageIndex))
}

private val PAGE_NUMBER = Regex(
    "^(?:(?:page|p\\.|pg\\.?|seite|página|pagina|стр\\.?|страница)[$JS_S]*)?[-–—]?[$JS_S]*\\d{1,4}[$JS_S]*[-–—]?(?:[$JS_S]*(?:of|von|de|из|/)[$JS_S]*\\d{1,4})?$",
    setOf(RegexOption.IGNORE_CASE),
)

/**
 * Replaces a show operator with one that has the same text-space advance and draws nothing, so later text on
 * the line keeps its position and the old glyphs are gone from the stream.
 */
fun removalOp(run: RunInternal): String {
    val k = run.state.size * run.state.hScale
    val n = if (k == 0.0) 0.0 else (-run.advance * 1000) / k
    val tj = serializeOp("TJ", listOf(Operand.Arr(listOf(Operand.Num(jsRoundTo3(n))))))
    val a = run.op.operands
    if (run.op.op == "'") return "T* $tj"
    if (run.op.op == "\"") return "${serializeOp("Tw", a.take(1))} ${serializeOp("Tc", a.drop(1).take(1))} T* $tj"
    return tj
}

/** `Math.round(n * 1000) / 1000`. */
private fun jsRoundTo3(n: Double) = Math.floor(n * 1000 + 0.5) / 1000

private fun writeStream(doc: PdfDocument, pageIndex: Int, info: StreamInfo, bytes: ByteArray) {
    val ctx = doc.context
    val dict = ctx.dict("Filter" to PdfName.of("FlateDecode"))
    val stream = PdfRawStream(dict, deflate(bytes))
    val ref = info.ref
    if (ref != null) {
        val orig = ctx.lookup(ref) as PdfStream
        for ((k, v) in orig.dict.entries()) if (k.decodeText() !in listOf("Length", "Filter", "DecodeParms")) dict.set(k, v)
        ctx.assign(ref, stream)
    } else {
        doc.page(pageIndex).node.set("Contents", ctx.register(stream))
    }
}

private class Chosen(val layout: BoxLayout, val strategy: String, val substituteFont: String?, val warnings: List<String>)

private val NEWLINES = Regex("\n")

private fun nfc(s: String) = Normalizer.normalize(s, Normalizer.Form.NFC)

/** S1 → S2 → S3 for one box (ARCHITECTURE.md, font-strategy decision flow). */
private fun chooseStrategy(a: PageAnalysis, box: BoxInternal, text: String, overflow: String?, fonts: FontEmbedder, lookup: FontLookup, wrapWidth: Double?, style: LayoutStyle?): Chosen {
    val st = style ?: LayoutStyle()
    val s1 = layoutBox(box, text, overflow, originalEncoding(box), wrapWidth, st)
    if (s1.missing.isEmpty() && s1.reason == null) return Chosen(s1, "original", null, emptyList())
    val r0 = box.runs[0]
    val font = r0.font
    val info = a.interp.streams.getValue(r0.streamId)
    val why = if (s1.missing.isNotEmpty()) "characters not in the original font: ${s1.missing.joinToString(" ")}" else "the original font can't be used: ${s1.reason}"
    if (font.vertical) return Chosen(s1, "none", null, listOf("Vertical writing is not editable"))
    val text1 = nfc(text)
    val req = fontRequest(font)

    if (!font.isType3) {
        val hit = lookup.findSubstitute(req)
        val face = hit?.let { lookup.loadFace(it.first) }
        if (face != null && lookup.faceCovers(face, text1.replace(NEWLINES, ""))) {
            val pdfFont = fonts.embed(face)
            val key = fonts.resourceKey(a.pageIndex, info, pdfFont)
            val enc = BoxEncoding({ p ->
                EncodeResult(codePoints(nfc(p)).map { ch ->
                    val g = fonts.glyph(pdfFont, ch)
                    EncodedItem.Glyph(ch, -1, g.bytes, g.width, false, 1, ch == " " && !font.isType0)
                }, emptyList())
            }, mutableListOf(r0.state.fontKey, key))
            val layout = layoutBox(box, text1, overflow, enc, wrapWidth, st)
            val how = hit.second.name.lowercase()
            return Chosen(layout, "substitute", face.face.postscriptName, listOf("S2: $why; substituted ${face.face.postscriptName} ($how match)"))
        }
    }

    val emu = Emulator(font, lookup)
    val enc = BoxEncoding({ p -> encodeForFont(font, nfc(p)) { ch -> emu.emulate(ch) } }, mutableListOf(r0.state.fontKey))
    val probe = layoutBox(box, text1, overflow, enc, wrapWidth, st)
    if (probe.missing.isNotEmpty() || probe.reason != null) {
        val w = if (probe.missing.isNotEmpty()) "NO_GLYPH_SOURCE: no glyph source for ${probe.missing.joinToString(" ")}" else "NO_GLYPH_SOURCE: ${probe.reason}"
        return Chosen(probe, "none", null, listOf("$w; the box was left unchanged"))
    }
    val layerChars = LinkedHashSet<String>()
    for (p in text1.split("\n")) {
        for (it in enc.encode(p).items) if (it is EncodedItem.Emulated && it.parts.all { q -> q is GlyphPart.Path }) layerChars.add(it.ch)
    }
    val warnings = arrayListOf("S3: $why")
    if (layerChars.isNotEmpty()) {
        val layerFace = lookup.findFallback(emu.request, layerChars.joinToString(""))
        if (layerFace != null) {
            val pdfFont = fonts.embed(layerFace)
            enc.fontKeys.add(fonts.resourceKey(a.pageIndex, info, pdfFont))
            enc.layer = BoxEncoding.Layer(1) { ch -> fonts.glyph(pdfFont, ch) }
        } else warnings.add("No Unicode font covers the emulated characters, so they have no invisible text layer")
    }
    val layout = layoutBox(box, text1, overflow, enc, wrapWidth, st)
    val used = emu.fallbackFaces.toList()
    return Chosen(layout, "emulated", if (used.isNotEmpty()) used.joinToString(", ") else null, warnings)
}

/**
 * Edits of one document. Every apply re-applies the full op list to the original, so a page no op touches comes
 * out as it went in: its model is kept from the first apply, and later applies analyse only the pages they edit.
 */
class EditSession(val original: ByteArray, private val fontSource: FontSource, private val imageDecoder: ImageDecoder? = null, private val xfaInitialize: Boolean = true) {
    internal var models: List<PageModel>? = null
    /** Pages analysed by all applies so far. */
    var analysedPages = 0
        internal set

    fun apply(ops: List<EditOp>): ApplyResult = applyEdits(original, ops, fontSource, this, imageDecoder, xfaInitialize = xfaInitialize)

    /** Page models of the original, analysed once and shared with the applies. */
    fun originalModels(checkCancel: () -> Unit = {}): List<PageModel> = models ?: analyzeDocument(loadPdf(original).doc, checkCancel = checkCancel)
        .map { it.model }.also { models = it; analysedPages += it.size }
}

/**
 * Applies the full op list to the original bytes and saves the result as an incremental update. `imageDecoder` decodes
 * scans pdf-lib's filters can't (JPEG) so scanned tables are redrawn from pieces; `now` is the time written next to
 * stored table models (epoch milliseconds). A dynamic XFA form's initialize scripts run before its fills only when
 * `xfaInitialize` (see [com.pagepatch.core.xfa.writeXfaFills]).
 */
fun applyEdits(original: ByteArray, ops: List<EditOp>, fontSource: FontSource, imageDecoder: ImageDecoder? = null, now: () -> Long = System::currentTimeMillis, xfaInitialize: Boolean = true): ApplyResult =
    applyEdits(original, ops, fontSource, null, imageDecoder, now, xfaInitialize)

private fun pathBox(p: PathItem): Rect? {
    val rs = p.rects + p.segments.map { s -> Rect(Math.min(s.x0, s.x1), Math.min(s.y0, s.y1), Math.max(s.x0, s.x1), Math.max(s.y0, s.y1)) }
    if (rs.isEmpty()) return null
    val half = if (p.paint == "fill") 0.0 else p.lineWidth / 2
    val u = union(rs)
    return Rect(u.x0 - half, u.y0 - half, u.x1 + half, u.y1 + half)
}

private fun styleKey(s: LayoutStyle?) = s?.let { "${it.fill}|${it.align}|${it.lineSpacing}" }

private fun applyEdits(original: ByteArray, ops: List<EditOp>, fontSource: FontSource, session: EditSession?, imageDecoder: ImageDecoder? = null, now: () -> Long = System::currentTimeMillis, xfaInitialize: Boolean = true): ApplyResult {
    val loaded = loadPdf(original)
    val doc = loaded.doc
    val snapshot = if (loaded.decrypted) null else snapshotObjects(doc.context)
    addArrangedPages(doc, ops)
    applyDeskews(doc, ops)
    val arrange = lastArrange(ops)
    // Added or straightened pages differ from the original the session's models describe.
    val pagesChanged = deskews(ops).isNotEmpty() || arrange?.blanks?.isNotEmpty() == true
    val defs = tableDefinitions(ops)
    val cached = if (pagesChanged) null else session?.models
    val models: List<PageModel>
    val analyses: Map<Int, PageAnalysis>
    val state: EditState
    val fontCache = FontCache()
    if (cached == null) {
        val all = analyzeDocument(doc, defs)
        models = all.map { it.model }
        if (session != null && !pagesChanged) {
            // The cache holds the original's models: pages a defineTable redefines are analysed again without it.
            session.models = if (defs.isEmpty()) models else models.map { m -> if (m.pageIndex in defs) analyzePage(doc, m.pageIndex, fontCache).model else m }
            session.analysedPages += all.size + defs.size
        } else if (session != null) session.analysedPages += all.size
        analyses = all.associateBy { it.pageIndex }
        state = reduceEdits(models, ops)
    } else {
        val defined = defs.keys.sorted().associateWith { analyzePage(doc, it, fontCache, defs.getValue(it)) }
        models = cached.map { m -> defined[m.pageIndex]?.model ?: m }
        state = reduceEdits(models, ops)
        val touched = (state.boxes.values.map { it.pageIndex } + state.added.values.map { it.pageIndex } + state.tables.values.map { it.pageIndex }).toSortedSet()
        analyses = defined + (touched - defined.keys).associateWith { analyzePage(doc, it, fontCache) }
        session!!.analysedPages += analyses.size
    }
    val textBoxes = models.map { it.textBoxes.toMutableList() }
    val pageTables = models.associate { it.pageIndex to it.tables.toMutableList() }
    val reports = ArrayList<StrategyReport>()
    val warnings = ArrayList<String>()
    val lookup = FontLookup(fontSource)
    val fonts = FontEmbedder(doc)
    class Patch(val info: StreamInfo, val patch: StreamPatch, val pageIndex: Int)
    val patches = LinkedHashMap<String, Patch>()
    /** Content appended at the end of a page, in the page's initial graphics state. */
    val tail = LinkedHashMap<Int, MutableList<String>>()
    fun addTail(pageIndex: Int, content: String) { tail.getOrPut(pageIndex) { ArrayList() }.add(content) }

    fun patchOf(a: PageAnalysis, streamId: String): StreamPatch = patches.getOrPut(streamId) {
        val info = a.interp.streams.getValue(streamId)
        if (info.uses > 1) warnings.add("Form XObject $streamId is painted ${info.uses} times; the edit changes every copy")
        Patch(info, StreamPatch(), a.pageIndex)
    }.patch
    fun remove(a: PageAnalysis, runs: List<RunInternal>) { for (r in runs) patchOf(a, r.streamId).replace[r.opIndex] = removalOp(r) }

    // Cells are laid out once to measure row growth and again to place them; the strategy is chosen once.
    val chosenCache = HashMap<String, Chosen>()
    fun choose(a: PageAnalysis, box: BoxInternal, text: String, overflow: String?, wrapWidth: Double?, style: LayoutStyle?): Chosen =
        chosenCache.getOrPut(listOf(a.pageIndex, box.id, text, overflow, wrapWidth, styleKey(style)).toString()) {
            chooseStrategy(a, box, text, overflow, fonts, lookup, wrapWidth, style)
        }

    /** Lays out `text` in the style of `box` and inserts it after the box's text object, translated by (dx, dy). */
    fun place(a: PageAnalysis, box: BoxInternal, text: String, elementId: String, o: PlaceOptions): Rect? {
        val r0 = box.runs[0]
        val chosen = choose(a, box, text, o.overflow, o.wrapWidth, o.style)
        val layout = chosen.layout
        reports.add(StrategyReport(elementId, a.pageIndex, chosen.strategy, r0.font.cleanName, chosen.substituteFont, layout.glyphs, (chosen.warnings + layout.warnings).toMutableList()))
        if (chosen.strategy == "none") return null
        val moved = Math.abs(o.dx) > 1e-6 || Math.abs(o.dy) > 1e-6
        val fill = (o.background as? EditOp.Background.Fill)?.color
        val body = if (fill != null) "${backgroundFill(fill, layout.bbox, r0.ctm)}\n${layout.content}" else layout.content
        val content = if (moved) "q ${translateIn(r0.ctm, o.dx, o.dy)}\n$body\nQ" else body
        // With a fill, the moved text must sit on top of whatever the page paints at the destination, which may
        // come later in the stream than the original text: draw it at the end of the page.
        if (((moved && fill != null) || o.onTop) && r0.streamId == "page:${a.pageIndex}") {
            addTail(a.pageIndex, "q ${r0.ctm.joinToString(" ") { num(it) }} cm\n$content\nQ")
            return shiftRect(layout.bbox, o.dx, o.dy)
        }
        val p = patchOf(a, r0.streamId)
        val at = if (r0.etIndex >= 0) r0.etIndex else a.interp.streams.getValue(r0.streamId).content.ops.size - 1
        p.insertAfter.getOrPut(at) { ArrayList() }.add(content)
        return shiftRect(layout.bbox, o.dx, o.dy)
    }

    /** `q cm … Q` around ops first..last, translating what they paint by (dx, dy) in user space. */
    fun shiftOps(a: PageAnalysis, streamId: String, first: Int, last: Int, ctm: DoubleArray, dx: Double, dy: Double) {
        val p = patchOf(a, streamId)
        p.insertBefore.getOrPut(first) { ArrayList() }.add("q ${translateIn(ctm, dx, dy)}")
        p.insertAfter.getOrPut(last) { ArrayList() }.add("Q")
    }

    val tables = TableDrawer(
        TableDrawContext(
            doc, analyses, pageTables, warnings, ::patchOf, ::remove, ::addTail,
            { a, box, text, overflow, wrap, style -> choose(a, box, text, overflow, wrap, style).let { ChosenLayout(it.layout, it.strategy) } },
            ::place,
            { ab, measure -> placeNew(analyses.getValue(ab.pageIndex), ab, reports, fonts, lookup, ::addTail, measure) },
            ::shiftOps, imageDecoder,
        ),
    )
    tables.growRows(state.tables.values)

    // Paths and images under a table whose bottom moved follow it, like the text boxes and tables there.
    class Shift(val pageIndex: Int, val dy: Double)
    val shiftedPaths = LinkedHashMap<PathItem, Shift>()
    val shiftedImages = LinkedHashMap<ImageItem, Shift>()
    val reflows = reflowBelow(models, state)
    for (rf in reflows) {
        val a = analyses.getValue(rf.pageIndex)
        val tablePaths = a.tables.flatMap { it.paths }.toIdentitySet()
        val cellImages = a.tables.flatMap { t -> t.cellImages.values.flatten() }.toIdentitySet()
        fun below(r: Rect) = r.y1 <= rf.area.y0 + 1
        for (p in a.interp.paths) {
            val b = if (p.paint == "none" || p in tablePaths) null else pathBox(p)
            if (b != null && below(b)) shiftedPaths[p] = Shift(rf.pageIndex, (shiftedPaths[p]?.dy ?: 0.0) + rf.shift)
        }
        for (im in a.interp.images) if (im !in cellImages && below(im.bbox)) shiftedImages[im] = Shift(rf.pageIndex, (shiftedImages[im]?.dy ?: 0.0) + rf.shift)
    }

    for (edit in state.boxes.values) {
        val a = analyses.getValue(edit.pageIndex)
        val box = a.boxes.first { it.id == edit.boxId }
        val page = textBoxes[edit.pageIndex]
        val modelIdx = page.indexOfFirst { it.id == edit.boxId }
        if (edit.deleted) {
            remove(a, box.runs)
            page.removeAt(modelIdx)
            continue
        }
        val text = edit.text ?: box.text
        val st = edit.style
        val style = st?.let { LayoutStyle(it.color?.let { c -> listOf(colorOp(c, false)) }, it.align, it.lineSpacing) }
        val bbox = place(a, box, text, box.id, PlaceOptions(edit.overflow, edit.width, edit.dx, edit.dy, style, st?.background ?: EditOp.Background.Unset)) ?: continue
        remove(a, box.runs)
        val prev = page[modelIdx]
        val r0 = prev.runs[0]
        val lineHeight = st?.lineSpacing?.let { it * r0.fontSize * jsHypot(r0.matrix[2], r0.matrix[3]) } ?: prev.lineHeight
        page[modelIdx] = TextBox(prev.id, prev.runs, bbox, lineHeight, st?.align ?: prev.align, text)
    }

    for (ab in state.added.values) placeNew(analyses.getValue(ab.pageIndex), ab, reports, fonts, lookup, ::addTail)?.let { textBoxes[ab.pageIndex].add(it) }

    tables.draw(state.tables.values)

    for ((p, sh) in shiftedPaths) shiftOps(analyses.getValue(sh.pageIndex), p.streamId, p.opStart, p.opEnd - 1, p.ctm, 0.0, sh.dy)
    for ((im, sh) in shiftedImages) shiftOps(analyses.getValue(sh.pageIndex), im.streamId, im.opIndex, im.opIndex, im.ctm, 0.0, sh.dy)

    val stamp by lazy { pdfDate(now()) }
    for (a in analyses.values.sortedBy { it.pageIndex }) {
        val list = pageTables.getValue(a.pageIndex).mapNotNull { t -> t.setup?.let { StoredTable(t.id, t.bbox, it, t.pattern) } }
        val json = Json.Arr(list.map { it.toJson() }).stringify()
        if (json != Json.Arr(a.stored.map { it.toJson() }).stringify()) writeStoredTables(doc, doc.page(a.pageIndex), list, stamp, ::deflate)
    }

    for ((pageIndex, contents) in tail) {
        val a = analyses.getValue(pageIndex)
        val p = patchOf(a, "page:$pageIndex")
        val last = a.interp.streams.getValue("page:$pageIndex").content.ops.size - 1
        if (last < 0) {
            p.insertAfter[-1] = contents
            continue
        }
        // The original content may leave the CTM or clipping changed, so it is wrapped in q … Q.
        p.insertAfter[-1] = (listOf("q") + (p.insertAfter[-1] ?: emptyList())).toMutableList()
        p.insertAfter[last] = ((p.insertAfter[last] ?: emptyList()) + listOf("Q") + contents).toMutableList()
    }

    for (p in patches.values) writeStream(doc, p.pageIndex, p.info, applyPatch(p.info.content, p.patch))

    val edited = models.map { m ->
        val tbs = pageTables.getValue(m.pageIndex)
        if (m.textBoxes == textBoxes[m.pageIndex] && m.tables == tbs) m
        else PageModel(m.pageIndex, m.width, m.height, m.rotate, m.view, textBoxes[m.pageIndex], tbs, m.backgrounds, m.rulings, m.junctions, m.editable, m.warnings)
    }
    val order = arrange?.let { displayOrder(it, models.size, models.size) }
    val flowOp = ops.lastOrNull { it is EditOp.SetPageFlow } as EditOp.SetPageFlow?
    val continuation = LinkedHashMap<String, Boolean>()
    val scanLayouts = HashMap<Int, EditOp.ScanLayout>()
    for (op in ops) {
        if (op is EditOp.TableContinuation) continuation[op.tableId] = op.repeatHeader
        if (op is EditOp.ScanLayout) scanLayouts[op.pageIndex] = op
    }
    // Without a reflow nothing is pushed, so the flow leaves every page as it is; a session then skips analysing the pages no op touches.
    val flowIdle = cached != null && reflows.none { Math.abs(it.shift) > 0.01 }
    val extra = HashMap<Int, PageAnalysis>()
    fun analysisOf(k: Int) = analyses[k] ?: extra.getOrPut(k) { analyzePage(doc, k, fontCache) }
    val flowPages = if (flowIdle) emptyList() else edited.map { page ->
        val a = analysisOf(page.pageIndex)
        fun tall(r: Rect) = r.y1 - r.y0 > 0.6 * (page.view.y1 - page.view.y0)
        // `orig`: where the unit was before the reflow under tables, so user moves and edits count as placed there.
        fun reflowDy(y1: Double) = reflows.filter { it.pageIndex == a.pageIndex && y1 <= it.area.y0 + 1 }.fold(0.0) { x, rf -> x + rf.shift }
        fun unit(y0: Double, y1: Double, dy: Double, pageNumber: PageNumberText? = null) =
            FlowUnit(y0, y1, Span(y0 - dy, y1 - dy), pushed = Math.abs(dy) > 0.01, pageNumber = pageNumber)
        val origBoxes = a.model.textBoxes.associate { it.id to it.bbox }
        val origTables = a.model.tables.associate { it.id to it.bbox }
        val units = ArrayList<FlowUnit>()
        for (b in page.textBoxes) {
            val ob = origBoxes[b.id]
            if (ob == null) {
                units.add(FlowUnit(b.bbox.y0, b.bbox.y1))
                continue
            }
            val t = b.text.trim()
            units.add(unit(b.bbox.y0, b.bbox.y1, reflowDy(ob.y1), if (PAGE_NUMBER.matches(t)) PageNumberText(t, b.bbox.x0, b.bbox.x1) else null))
        }
        val headers = LinkedHashMap<String, Span>()
        val tops = LinkedHashMap<String, TableEdge>()
        val bottoms = LinkedHashMap<String, TableEdge>()
        for (t in page.tables) {
            val ob = origTables[t.id]
            val rows = t.rows.map { Triple(it.y0, it.y1, it.index) } + t.cells.filter { (it.rowSpan ?: 1) > 1 }.map { Triple(it.bbox.y0, it.bbox.y1, it.row) }
            for ((y0, y1, row) in rows) {
                val pushed = ob == null || y0 < ob.y0 - 0.01 || reflowDy(ob.y1) != 0.0
                units.add(FlowUnit(y0, y1, ob?.let { Span(it.y0, it.y1) }, table = true, pushed = pushed, tableId = t.id, row = row))
            }
            val hr = headerRowsOf(t)
            if (hr > 0 && t.rows.size > hr) headers[t.id] = Span(t.rows[hr - 1].y0, t.rows[0].y1)
            tableEdge(t, true)?.let { tops[t.id] = it }
            tableEdge(t, false)?.let { bottoms[t.id] = it }
        }
        val tablePaths = a.tables.flatMap { it.paths }.toIdentitySet()
        val cellImages = a.tables.flatMap { t -> t.cellImages.values.flatten() }.toIdentitySet()
        for (p in a.interp.paths) {
            val b = (if (p.paint == "none" || p in tablePaths) null else pathBox(p)) ?: continue
            if (tall(b)) continue
            val dy = shiftedPaths[p]?.dy ?: 0.0
            units.add(unit(b.y0 + dy, b.y1 + dy, dy))
        }
        for (im in a.interp.images) {
            if (im in cellImages || tall(im.bbox)) continue
            val dy = shiftedImages[im]?.dy ?: 0.0
            units.add(unit(im.bbox.y0 + dy, im.bbox.y1 + dy, dy))
        }
        val layout = scanLayouts[a.pageIndex]
        for ((y0, y1) in layout?.lines ?: emptyList()) {
            if (a.model.tables.any { y0 < it.bbox.y1 - 1 && y1 > it.bbox.y0 + 1 }) continue
            val dy = reflowDy(y1)
            units.add(unit(y0 + dy, y1 + dy, dy))
        }
        FlowPage(page.view, units, headers, tops, bottoms, layout?.paper)
    }
    val flowOpts = FlowOptions(continuation.filterValues { it }.keys, flowOp?.pageNumbers)
    val plan = if (flowIdle) null else planFlowInOrder(flowPages, order, flowOp?.newPages, flowOpts)
    // Content that only moves up can't leave its page, so it needs no measured layout.
    fun involved(k: Int) = plan?.pages?.getOrNull(k) != null || reflows.any { it.pageIndex == k && it.shift < 0 }
    val unmeasured = (order ?: models.indices.toList()).filter { k -> !models[k].editable && k !in scanLayouts }
    val firstUnmeasured = unmeasured.firstOrNull { involved(it) }
    val overflows = ArrayList<PageOverflow>()
    val continuations = ArrayList<Continuation>()
    if (session != null) session.analysedPages += extra.size
    var pages = edited
    if (firstUnmeasured != null) {
        val needsLayout = unmeasured.subList(unmeasured.indexOf(firstUnmeasured), unmeasured.size)
        overflows.add(PageOverflow(firstUnmeasured, 0.0, needsLayout))
        warnings.add("Scanned pages ${needsLayout.joinToString(", ") { (it + 1).toString() }} need a measured layout before content can flow across pages")
    } else if (plan != null) {
        plan.overflow?.let { o ->
            overflows.add(PageOverflow(o.pageIndex, o.by, pageNumber = o.pageNumber, needsPage = true))
            warnings.add("Content on page ${o.pageIndex + 1} extends ${BigDecimal(o.by).setScale(1, RoundingMode.HALF_UP).toPlainString()} pt past the bottom of the body area")
        }
        // Cut tables with header rows ask whether to repeat them; past the last page, a trial flow onto new pages finds them.
        val splits = if (plan.overflow != null) planFlowInOrder(flowPages, order, "empty", flowOpts).splits else plan.splits
        for (sp in splits) if (sp.tableId !in continuation && flowPages.any { sp.tableId in it.headers }) continuations.add(Continuation(sp.tableId, sp.pageIndex))
        if (plan.pages.any { it != null }) {
            writeFlow(doc, plan)
            pages = flowModels(edited, plan)
        }
    }
    val fieldFallbacks = com.pagepatch.core.forms.fillFields(doc, com.pagepatch.core.forms.fieldFills(ops), fonts, lookup, warnings, xfaInitialize)
    fonts.flush(::deflate)
    fonts.finalize()
    com.pagepatch.core.forms.applySignatures(doc, ops, imageDecoder)
    val bytes = if (snapshot != null) writeIncremental(original, doc.context, snapshot) else doc.saveClassic()
    return ApplyResult(bytes, reports, warnings, pages, overflows, continuations, fieldFallbacks)
}

private fun <T> List<T>.toIdentitySet(): MutableSet<T> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<T, Boolean>()).also { it.addAll(this) }

/**
 * New text (addTextBox). A font the page already uses (`fontFamily` = its name) is used as is when it has every
 * glyph (S1); otherwise the family is looked up like an S2 substitute and embedded.
 */
private fun placeNew(a: PageAnalysis, ab: AddedBox, reports: MutableList<StrategyReport>, fonts: FontEmbedder, lookup: FontLookup, addTail: (Int, String) -> Unit, measure: Boolean = false): TextBox? {
    val pageStream = a.interp.streams.getValue("page:${ab.pageIndex}")
    val family = ab.fontFamily ?: "Helvetica"
    val report = StrategyReport(ab.id, ab.pageIndex, "none", family, null, GlyphCounts(), ArrayList(), substituteLast = true)
    if (!measure) reports.add(report)
    val paragraphs = ab.text.split("\n")
    val chars = ab.text.replace("\n", "")
    /** Glyph to show (`bytes`) or a space drawn as a displacement (`bytes` null); width in 1/1000 em. */
    class G(val ch: String, val bytes: IntArray?, val width: Double)

    val glyphs: List<List<G>>
    val key: String
    val ascent: Double
    val descent: Double
    val own = a.interp.runs.firstOrNull { it.streamId == pageStream.id && it.font.cleanName == family && it.decodable && !it.font.isType3 }
    val encoded = if (own != null) paragraphs.map { encodeForFont(own.font, it) } else emptyList()
    if (own != null && encoded.all { it.missing.isEmpty() && it.reason == null }) {
        glyphs = encoded.map { e -> e.items.map { G(it.ch, (it as? EncodedItem.Glyph)?.bytes, it.width) } }
        key = own.state.fontKey
        ascent = own.font.ascent / 1000
        descent = own.font.descent / 1000
        report.strategy = "original"
        report.glyphs.original = codePoints(chars).size
    } else {
        val req = if (own != null) fontRequest(own.font) else familyRequest(family)
        val hit = lookup.findSubstitute(req)
        var face = hit?.let { lookup.loadFace(it.first) }
        if (face != null && !lookup.faceCovers(face, chars)) face = null
        face = face ?: lookup.findFallback(req, chars)
        if (face == null) {
            report.warnings.add("NO_GLYPH_SOURCE: no font covers the text of ${ab.id}; it was not added")
            return null
        }
        if (own != null) report.warnings.add("$family in this file lacks glyphs for: ${encoded.flatMap { it.missing }.distinct().joinToString(" ")}")
        if (hit == null || hit.first.key != face.face.key) report.warnings.add("$family is not available; used ${face.face.postscriptName}")
        report.strategy = "substitute"
        report.substituteFont = face.face.postscriptName
        report.glyphs.substitute = codePoints(chars).size
        val pdfFont = fonts.embed(face)
        key = fonts.resourceKey(ab.pageIndex, pageStream, pdfFont)
        glyphs = paragraphs.map { p -> codePoints(p).map { ch -> val g = fonts.glyph(pdfFont, ch); G(ch, g.bytes, g.width) } }
        ascent = face.font.ascent.toDouble() / face.font.unitsPerEm
        descent = face.font.descent.toDouble() / face.font.unitsPerEm
    }

    val size = ab.fontSize
    val maxW = ((ab.bbox.x1 - ab.bbox.x0) * 1000) / size
    fun widthOf(gs: List<G>) = gs.fold(0.0) { s, g -> s + g.width }
    val lines = ArrayList<List<G>>()
    val paraEnds = HashSet<Int>()
    for (para in glyphs) {
        var cur = ArrayList<G>()
        var word = ArrayList<G>()
        fun flush() {
            val trimmed = ArrayList(cur + word)
            while (trimmed.isNotEmpty() && trimmed.last().ch == " ") trimmed.removeAt(trimmed.size - 1)
            if (cur.isNotEmpty() && widthOf(trimmed) > maxW) {
                while (cur.isNotEmpty() && cur.last().ch == " ") cur.removeAt(cur.size - 1)
                lines.add(cur)
                cur = word
            } else cur = ArrayList(cur + word)
            word = ArrayList()
        }
        for (g in para) {
            word.add(g)
            if (g.ch == " ") flush()
        }
        flush()
        paraEnds.add(lines.size)
        lines.add(cur)
    }
    val lh = size * (ab.lineSpacing ?: 1.2)
    /** `extra`: added advance per space (1/1000 em), for justified lines. */
    fun tj(line: List<G>, extra: Double = 0.0) = line.joinToString(" ", "[", "] TJ") { g ->
        val b = g.bytes
        if (g.ch != " " || extra == 0.0) (if (b != null) hex(b) else num(-g.width))
        else if (b != null) "${hex(b)} ${num(-extra)}" else num(-g.width - extra)
    }
    val y0 = ab.bbox.y1 - ascent * size
    val boxW = ab.bbox.x1 - ab.bbox.x0
    fun lineX(l: List<G>): Double {
        val w = (widthOf(l) * size) / 1000
        return when (ab.align) { "right" -> boxW - w; "center" -> (boxW - w) / 2; else -> 0.0 }
    }
    // One Tm per line so each line can start at its own x; justified lines widen their spaces with TJ gaps.
    val body = lines.mapIndexed { i, l ->
        val spaces = l.count { it.ch == " " }
        val extra = if (ab.align == "justify" && i !in paraEnds && spaces > 0) maxOf(0.0, (maxW - widthOf(l)) / spaces) else 0.0
        "1 0 0 1 ${num(ab.bbox.x0 + lineX(l))} ${num(y0 - i * lh)} Tm ${tj(l, extra)}"
    }.joinToString("\n")
    val bottom = y0 - (lines.size - 1) * lh + descent * size
    val bbox = Rect(ab.bbox.x0, minOf(ab.bbox.y0, bottom), ab.bbox.x1, ab.bbox.y1)
    if (measure) return TextBox(ab.id, emptyList(), bbox, lh, ab.align ?: "left", ab.text)
    val fill = (ab.background as? EditOp.Background.Fill)?.let { "${backgroundFill(it.color, bbox, doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0))}\n" } ?: ""
    addTail(ab.pageIndex, "${fill}q BT /$key ${num(size)} Tf ${colorOp(ab.color, false)}\n$body\nET Q")
    return TextBox(ab.id, emptyList(), bbox, lh, ab.align ?: "left", ab.text)
}

private val SERIF_FAMILY = Regex("serif|times|roman|georgia|cambria", RegexOption.IGNORE_CASE)
private val SANS_FAMILY = Regex("sans", RegexOption.IGNORE_CASE)
private val MONO_FAMILY = Regex("mono|courier|consol", RegexOption.IGNORE_CASE)

private fun familyRequest(family: String): FontRequest {
    val p = parseFontName(family)
    return FontRequest(family, p.bold, p.italic, SERIF_FAMILY.containsMatchIn(family) && !SANS_FAMILY.containsMatchIn(family), MONO_FAMILY.containsMatchIn(family))
}

fun ApplyResult.toJson(fixture: String, ops: Json) = Json.obj(
    "fixture" to Json.Str(fixture), "ops" to ops, "reports" to Json.Arr(reports.map { it.toJson() }),
    "warnings" to Json.Arr(warnings.map { Json.Str(it) }), "overflows" to Json.Arr(overflows.map { it.toJson() }),
    "continuations" to Json.Arr(continuations.map { it.toJson() }), "pages" to Json.Arr(pages.map { it.toJson() }),
)
