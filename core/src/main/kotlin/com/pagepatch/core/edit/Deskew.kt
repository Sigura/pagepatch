package com.pagepatch.core.edit

import com.pagepatch.core.PdfError
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.pageContentBytes
import com.pagepatch.core.pdf.PdfContext
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfPage
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.saveClassic
import com.pagepatch.core.save.snapshotObjects
import com.pagepatch.core.save.writeIncremental
import java.io.ByteArrayOutputStream

/** Port of edit/deskew.ts: pages added by arrangePages, page copies and deskewPage. */

private fun num6(n: Double) = jsNumOr0(jsToFixed(n, 6))

/** The last deskewPage op of each page. */
fun deskews(ops: List<EditOp>): LinkedHashMap<Int, EditOp.DeskewPage> {
    val out = LinkedHashMap<Int, EditOp.DeskewPage>()
    for (op in ops) if (op is EditOp.DeskewPage) out[op.pageIndex] = op
    return out
}

fun lastArrange(ops: List<EditOp>): EditOp.ArrangePages? = ops.lastOrNull { it is EditOp.ArrangePages } as EditOp.ArrangePages?

/** Appends the arrangement's blank and copied pages, so edit page indices exist before analysis. */
fun addArrangedPages(doc: PdfDocument, ops: List<EditOp>) {
    for (b in lastArrange(ops)?.blanks ?: emptyList()) {
        when (b) {
            is EditOp.Blank.Copy -> {
                val count = doc.pageCount()
                if (b.page >= count) throw PdfError(PdfError.Code.INVALID_EDIT, "arrangePages: page ${b.page + 1} to copy does not exist ($count pages)")
                copyPage(doc, b.page)
            }
            is EditOp.Blank.Empty -> {
                val page = doc.addPage(b.width, b.height)
                page.node.set("Contents", doc.context.register(PdfRawStream(PdfDict(doc.context), ByteArray(0))))
            }
        }
    }
}

private val INHERITED = listOf("Resources", "MediaBox", "CropBox", "Rotate")

/**
 * Appends a copy of page k that shares content streams, fonts and images with it: an edit writes a new
 * page content stream, but patches a Form XObject in place, so forms (and forms inside them) are cloned.
 * Only link annotations are copied: widgets belong to form fields, markup annotations pair with popups.
 */
fun copyPage(doc: PdfDocument, k: Int) {
    val ctx = doc.context
    val src = doc.page(k).node
    val leaf = src.clone(ctx)
    for (key in INHERITED) {
        val v = if (leaf.get(key) != null) null else src.inheritable(key)
        if (v != null) leaf.set(key, v)
    }
    leaf.delete(PdfName.of("Parent"))
    val res = leaf.lookup("Resources")
    if (res is PdfDict) leaf.set("Resources", withOwnForms(ctx, res, HashMap()))
    val ref = ctx.register(leaf)
    val annots = src.lookup("Annots") as? com.pagepatch.core.pdf.PdfArray
    leaf.delete(PdfName.of("Annots"))
    val links = (annots?.items ?: emptyList()).mapNotNull { a ->
        val d = ctx.lookup(a)
        if (d !is PdfDict || d.get("Subtype")?.toString() != "/Link") return@mapNotNull null
        val c = d.clone(ctx)
        c.set("P", ref)
        ctx.register(c)
    }
    if (links.isNotEmpty()) leaf.set("Annots", ctx.array(*links.toTypedArray()))
    doc.addPage(PdfPage(leaf, ref))
}

private fun withOwnForms(ctx: PdfContext, res: PdfDict, done: HashMap<PdfRef, PdfRef>): PdfDict {
    val xobjects = res.lookup("XObject") as? PdfDict ?: return res
    val out = res.clone(ctx)
    val own = xobjects.clone(ctx)
    for ((name, v) in xobjects.entries()) {
        val form = if (v is PdfRef) ctx.lookup(v) else null
        if (v !is PdfRef || form !is PdfRawStream || form.dict.get("Subtype")?.toString() != "/Form") continue
        var copy = done[v]
        if (copy == null) {
            val c = form.clone(ctx)
            copy = ctx.register(c)
            done[v] = copy
            val inner = c.dict.lookup("Resources")
            if (inner is PdfDict) c.dict.set("Resources", withOwnForms(ctx, inner, done))
        }
        own.set(name, copy)
    }
    out.set("XObject", own)
    return out
}

/** Replaces each deskewed page's content with one stream: paper fill, then the old content rotated about the crop box centre. */
fun applyDeskews(doc: PdfDocument, ops: List<EditOp>) {
    val pages = doc.pages()
    for ((k, op) in deskews(ops)) {
        val page = pages.getOrNull(k) ?: throw PdfError(PdfError.Code.INVALID_EDIT, "deskewPage: page ${k + 1} does not exist (${pages.size} pages)")
        if (Math.abs(op.angle) < 1e-6) continue
        val mb = page.mediaBox()
        val cb = page.cropBox()
        val cx = cb[0] + cb[2] / 2
        val cy = cb[1] + cb[3] / 2
        // V8's Math.cos and Math.sin are fdlibm's, as StrictMath's are.
        val t = (op.angle * Math.PI) / 180
        val c = StrictMath.cos(t)
        val s = StrictMath.sin(t)
        val cm = listOf(c, s, -s, c, cx - c * cx + s * cy, cy - s * cx - c * cy).joinToString(" ") { num6(it) }
        val head = "q ${fillOp(op.paper)} ${num6(mb[0])} ${num6(mb[1])} ${num6(mb[2])} ${num6(mb[3])} re f Q\nq $cm cm\n"
        val out = ByteArrayOutputStream()
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(pageContentBytes(page))
        out.write("\nQ\n".toByteArray(Charsets.UTF_8))
        page.node.set("Contents", doc.context.register(PdfRawStream(doc.context.dict("Filter" to PdfName.of("FlateDecode")), deflate(out.toByteArray()))))
    }
}

/** The file with only its deskewPage ops (and page copies) applied, incrementally: the coordinates every other op is in. */
fun deskewPdf(original: ByteArray, ops: List<EditOp>): ByteArray {
    // Copies keep the indices of the edit document, so pages measured here (scan layouts) line up.
    if (deskews(ops).isEmpty() && lastArrange(ops)?.blanks?.any { it is EditOp.Blank.Copy } != true) return original
    val loaded = loadPdf(original)
    val doc = loaded.doc
    val snapshot = if (loaded.decrypted) null else snapshotObjects(doc.context)
    addArrangedPages(doc, ops)
    applyDeskews(doc, ops)
    return if (snapshot != null) writeIncremental(original, doc.context, snapshot) else doc.saveClassic()
}
