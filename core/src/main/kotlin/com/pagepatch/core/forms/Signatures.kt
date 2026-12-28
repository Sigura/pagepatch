package com.pagepatch.core.forms

import com.pagepatch.core.PdfError
import com.pagepatch.core.edit.DecodedImage
import com.pagepatch.core.edit.EditOp
import com.pagepatch.core.edit.ImageDecoder
import com.pagepatch.core.edit.deflate
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfContentStream
import com.pagepatch.core.pdf.PdfContext
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfPage
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfString

/**
 * M12: visual signatures and flattening, done as pdf-lib 1.17.1 does them (scripts/goldens/sign.mts makes the goldens
 * with pdf-lib): images go in through `embedPng`/`embedJpg` and `drawImage`, ink as stroked paths, and the
 * flattening is `PDFForm.flatten` without regenerating appearances. No cryptographic signature is made: a signature
 * field gets an appearance and stays unsigned.
 */
class SignatureInk(val width: Double, val height: Double, val lineWidth: Double, val color: List<Double>, val strokes: List<List<Double>>)

/** `whiteToTransparent`: near-white pixels become transparent (a scan or photo of a signature on paper). */
class SignatureImage(val format: String, val data: ByteArray, val whiteToTransparent: Boolean = false)

/**
 * The alpha that makes paper transparent: 0 where the darkest channel is at least 235 (about 92 % white), opaque at
 * 200 and below, linear between; never more opaque than `alpha`, the image's own.
 */
fun whiteToAlpha(rgb: ByteArray, alpha: ByteArray?): ByteArray = ByteArray(rgb.size / 3) { i ->
    val m = minOf(rgb[i * 3].toInt() and 0xff, rgb[i * 3 + 1].toInt() and 0xff, rgb[i * 3 + 2].toInt() and 0xff)
    val a = when {
        m >= WHITE_FULL -> 0
        m <= WHITE_NONE -> 255
        else -> ((WHITE_FULL - m) * 255 + (WHITE_FULL - WHITE_NONE) / 2) / (WHITE_FULL - WHITE_NONE)
    }
    minOf(a, alpha?.let { it[i].toInt() and 0xff } ?: 255).toByte()
}

private const val WHITE_FULL = 235
private const val WHITE_NONE = 200

private fun num(v: Double) = PdfNumber(v).toString()
private fun op(name: String, vararg args: Double) = (args.map(::num) + name).joinToString(" ")
private fun cm(a: Double, b: Double, c: Double, d: Double, e: Double, f: Double) = op("cm", a, b, c, d, e, f)

/** pdf-lib's `drawImage` operations with no rotation, skew or graphics state. */
private fun drawImageOps(name: PdfName, x: Double, y: Double, w: Double, h: Double) = listOf(
    "q", cm(1.0, 0.0, 0.0, 1.0, x, y), cm(Math.cos(0.0), Math.sin(0.0), -Math.sin(0.0), Math.cos(0.0), 0.0, 0.0),
    cm(w, 0.0, 0.0, h, 0.0, 0.0), cm(1.0, Math.tan(0.0), Math.tan(0.0), 1.0, 0.0, 0.0), "$name Do", "Q",
)

/** Strokes of the drawing pad (y down, `width` × `height`) mapped into a box at (x, y) of `w` × `h` points. */
private fun inkOps(ink: SignatureInk, x: Double, y: Double, w: Double, h: Double): List<String> {
    val ops = arrayListOf(
        "q", op("RG", ink.color[0], ink.color[1], ink.color[2]), cm(w / ink.width, 0.0, 0.0, -h / ink.height, x, y + h),
        op("w", ink.lineWidth), op("J", 1.0), op("j", 1.0),
    )
    for (s in ink.strokes) {
        ops.add(op("m", s[0], s[1]))
        // A single point is a dot: a zero-length line with round caps.
        if (s.size == 2) ops.add(op("l", s[0], s[1]))
        for (i in 2 until s.size step 2) ops.add(op("l", s[i], s[i + 1]))
    }
    ops.add("S")
    ops.add("Q")
    return ops
}

/** PDFPage's `pushOperators`: the page's own new content stream, made and added to /Contents on first use. */
private fun pushOperators(ctx: PdfContext, page: PdfPage, ops: List<String>) {
    val leaf = page.node
    val stream = leaf.contentStream ?: PdfContentStream(PdfDict(ctx)).also {
        leaf.contentStream = it
        leaf.addContentStream(ctx.register(it))
    }
    stream.operators.addAll(ops)
}

/** pdf-lib's JPEG frame markers (all SOFn but DHT). */
private val SOF_MARKERS = setOf(0xffc0, 0xffc1, 0xffc2, 0xffc3, 0xffc5, 0xffc6, 0xffc7, 0xffc8, 0xffc9, 0xffca, 0xffcb, 0xffcc, 0xffcd, 0xffce, 0xffcf)

/** An image whose ref is taken when it is embedded and whose objects are written by `flush`, as pdf-lib's PDFImage. */
internal class PendingImage(val ref: PdfRef, val width: Int, val height: Int, val write: () -> Unit)

internal class Images(private val ctx: PdfContext, private val decoder: ImageDecoder?) {
    val pending = ArrayList<PendingImage>()

    fun embed(image: SignatureImage): PendingImage {
        val p = when (image.format) {
            "png" -> decoded(image.data, PNG, image.whiteToTransparent)
            // pdf-lib has no GIF embedder: the first frame goes in as a PNG's pixels would.
            "gif" -> decoded(image.data, GIF, image.whiteToTransparent)
            // A JPEG with its paper taken out needs its pixels: it goes in as a PNG would.
            "jpeg" -> if (image.whiteToTransparent) decoded(image.data, "/DCTDecode", true) else jpeg(image.data)
            else -> throw PdfError(PdfError.Code.INVALID_EDIT, "Signature image format \"${image.format}\" is not png, gif or jpeg")
        }
        pending.add(p)
        return p
    }

    fun flush() {
        for (p in pending) p.write()
        pending.clear()
    }

    /** PngEmbedder: 8-bit RGB, and the alpha as a /SMask when any pixel is not opaque. */
    private fun decoded(bytes: ByteArray, filter: String, whiteToTransparent: Boolean): PendingImage {
        val img: DecodedImage = decoder?.decode(bytes, filter) ?: throw PdfError(PdfError.Code.INVALID_EDIT, "The signature image could not be decoded")
        val n = img.width * img.height
        val rgb = if (img.comps == 3) img.data else ByteArray(n * 3) { img.data[it / 3] }
        val alpha = (if (whiteToTransparent) whiteToAlpha(rgb, img.alpha) else img.alpha)?.takeIf { a -> a.any { (it.toInt() and 0xff) < 255 } }
        val ref = ctx.nextRef()
        return PendingImage(ref, img.width, img.height) {
            val sMask = alpha?.let {
                val d = ctx.dict(
                    "Type" to PdfName.of("XObject"), "Subtype" to PdfName.of("Image"), "Height" to PdfNumber(img.height.toDouble()),
                    "Width" to PdfNumber(img.width.toDouble()), "BitsPerComponent" to PdfNumber(8.0), "ColorSpace" to PdfName.of("DeviceGray"),
                    "Decode" to ctx.array(PdfNumber(0.0), PdfNumber(1.0)), "Filter" to PdfName.of("FlateDecode"),
                )
                ctx.register(PdfRawStream(d, deflate(it)))
            }
            val d = ctx.dict(
                "Type" to PdfName.of("XObject"), "Subtype" to PdfName.of("Image"), "BitsPerComponent" to PdfNumber(8.0),
                "Width" to PdfNumber(img.width.toDouble()), "Height" to PdfNumber(img.height.toDouble()), "ColorSpace" to PdfName.of("DeviceRGB"),
            )
            if (sMask != null) d.set("SMask", sMask)
            d.set("Filter", PdfName.of("FlateDecode"))
            ctx.assign(ref, PdfRawStream(d, deflate(rgb)))
        }
    }

    /** JpegEmbedder: the file as is, with the size, depth and colour space of its first SOF marker. */
    private fun jpeg(b: ByteArray): PendingImage {
        fun u16(i: Int) = ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
        fun bad(): Nothing = throw PdfError(PdfError.Code.INVALID_EDIT, "The signature image is not a valid JPEG")
        if (b.size < 4 || u16(0) != 0xffd8) bad()
        var pos = 2
        var marker = 0
        while (pos + 1 < b.size) {
            marker = u16(pos)
            pos += 2
            if (marker in SOF_MARKERS) break
            if (pos + 1 >= b.size) bad()
            pos += u16(pos)
        }
        if (marker !in SOF_MARKERS || pos + 8 > b.size) bad()
        pos += 2
        val bits = b[pos++].toInt() and 0xff
        val height = u16(pos)
        val width = u16(pos + 2)
        val space = when (b[pos + 4].toInt() and 0xff) {
            1 -> "DeviceGray"
            3 -> "DeviceRGB"
            4 -> "DeviceCMYK"
            else -> bad()
        }
        val ref = ctx.nextRef()
        return PendingImage(ref, width, height) {
            val d = ctx.dict(
                "Type" to PdfName.of("XObject"), "Subtype" to PdfName.of("Image"), "BitsPerComponent" to PdfNumber(bits.toDouble()),
                "Width" to PdfNumber(width.toDouble()), "Height" to PdfNumber(height.toDouble()), "ColorSpace" to PdfName.of(space),
                "Filter" to PdfName.of("DCTDecode"),
            )
            if (space == "DeviceCMYK") d.set("Decode", ctx.array(*DoubleArray(8) { if (it % 2 == 0) 1.0 else 0.0 }.map { PdfNumber(it) }.toTypedArray()))
            ctx.assign(ref, PdfRawStream(d, b))
        }
    }

    companion object {
        /** The `filter` an ImageDecoder gets for a whole PNG or GIF file (a GIF's first frame). */
        const val PNG = "PNG"
        const val GIF = "GIF"
    }
}

/** A field of pdf-lib's form model: terminal ones have a `kind` ("Btn", "Ch", "Tx", "Sig" or null when pdf-lib can't use it). */
private class AcroField(val dict: PdfDict, val ref: PdfObject, val terminal: Boolean) {
    fun parent(): AcroField? = (dict.get("Parent") as? PdfRef)?.let { r -> (dict.lookup("Parent") as? PdfDict)?.let { AcroField(it, r, false) } }

    fun inherited(key: String): PdfObject? {
        var f: AcroField? = this
        while (f != null) {
            f.dict.get(key)?.let { return it }
            f = f.parent()
        }
        return null
    }

    val kind: String? get() = (dict.context.lookup(inherited("FT")) as? PdfName)?.decodeText()?.takeIf { terminal && it in KINDS }
    val flags: Int get() = ((dict.context.lookup(inherited("Ff")) as? PdfNumber)?.value ?: 0.0).toInt()

    /** `getFullyQualifiedName`: the partial names /T from the root down, joined with dots. */
    fun name(): String {
        val parts = ArrayList<String>()
        var f: AcroField? = this
        while (f != null) {
            when (val t = f.dict.lookup("T")) {
                is PdfString -> parts.add(t.decodeText())
                is PdfHexString -> parts.add(t.decodeText())
                else -> {}
            }
            f = f.parent()
        }
        return parts.reversed().joinToString(".")
    }

    /** `getWidgets`: the field itself when merged with its widget, else its kids. */
    fun widgets(): List<PdfDict> {
        val kids = dict.lookup("Kids") as? PdfArray ?: return listOf(dict)
        return kids.items.indices.map { kids.lookup(it) as? PdfDict ?: throw PdfError(PdfError.Code.INVALID_PDF, "A widget of field \"${name()}\" is not a dictionary") }
    }

    companion object {
        val KINDS = setOf("Btn", "Ch", "Tx", "Sig")

        fun of(dict: PdfDict, ref: PdfObject): AcroField {
            val kids = dict.lookup("Kids") as? PdfArray
            val nonTerminal = kids != null && kids.items.indices.any { (kids.lookup(it) as? PdfDict)?.has(PdfName.of("T")) == true }
            return AcroField(dict, ref, !nonTerminal)
        }
    }
}

/** `getAllFields` filtered by `convertToPDFField`: the terminal fields pdf-lib knows, depth first in the /Fields tree. */
private fun formFields(form: PdfDict): List<AcroField> {
    val all = ArrayList<AcroField>()
    fun push(fields: List<AcroField>) {
        for (f in fields) {
            all.add(f)
            if (!f.terminal) {
                val kids = f.dict.lookup("Kids") as? PdfArray ?: continue
                push(kids.items.indices.mapNotNull { i -> (kids.get(i) as? PdfRef)?.let { r -> (kids.lookup(i) as? PdfDict)?.let { AcroField.of(it, r) } } })
            }
        }
    }
    val fields = form.lookup("Fields") as? PdfArray ?: return emptyList()
    push(fields.items.indices.map { i -> AcroField.of(fields.lookup(i) as? PdfDict ?: throw PdfError(PdfError.Code.INVALID_PDF, "A form field is not a dictionary"), fields.get(i)) })
    return all.filter { it.kind != null }
}

private fun rectOf(widget: PdfDict): DoubleArray {
    val r = widget.lookup("Rect") as? PdfArray ?: return doubleArrayOf(0.0, 0.0, 0.0, 0.0)
    val v = DoubleArray(4) { (r.lookup(it) as? PdfNumber)?.value ?: 0.0 }
    return doubleArrayOf(v[0], v[1], v[2] - v[0], v[3] - v[1])
}

/** Applies the placeSignature ops (the last op of each id, unless a removeSignature follows it) and then a flattenForm. */
fun applySignatures(doc: PdfDocument, ops: List<EditOp>, decoder: ImageDecoder?) {
    val live = LinkedHashMap<String, EditOp.PlaceSignature>()
    for (o in ops) when (o) {
        is EditOp.PlaceSignature -> live[o.id] = o
        is EditOp.RemoveSignature -> live.remove(o.id)
        else -> {}
    }
    val flatten = ops.any { it is EditOp.FlattenForm }
    if (live.isEmpty() && !flatten) return
    val ctx = doc.context
    val images = Images(ctx, decoder)
    for (o in ops) if (o is EditOp.PlaceSignature && live[o.id] === o) place(doc, o, images)
    if (flatten) flattenForm(doc)
    images.flush()
}

private fun place(doc: PdfDocument, op: EditOp.PlaceSignature, images: Images) {
    val ctx = doc.context
    if (op.field != null) {
        val form = doc.catalog.lookup("AcroForm") as? PdfDict ?: throw PdfError(PdfError.Code.INVALID_EDIT, "The document has no form fields")
        val field = formFields(form).firstOrNull { it.name() == op.field } ?: throw PdfError(PdfError.Code.INVALID_EDIT, "No form field \"${op.field}\"")
        val widget = field.widgets()[0]
        val (_, _, w, h) = rectOf(widget).toList()
        val ap = if (op.image != null) {
            val img = images.embed(op.image)
            // Fitted into the field, keeping its aspect ratio, centred.
            val s = Math.min(w / img.width, h / img.height)
            val dw = img.width * s
            val dh = img.height * s
            formXObject(ctx, drawImageOps(PdfName.of("Image"), (w - dw) / 2, (h - dh) / 2, dw, dh), w, h, ctx.dict("XObject" to ctx.dict("Image" to img.ref)))
        } else {
            val ink = op.ink!!
            val s = Math.min(w / ink.width, h / ink.height)
            val dw = ink.width * s
            val dh = ink.height * s
            formXObject(ctx, inkOps(ink, (w - dw) / 2, (h - dh) / 2, dw, dh), w, h)
        }
        widget.set("AP", ctx.dict("N" to ctx.register(ap)))
        return
    }
    val pageIndex = op.pageIndex ?: throw PdfError(PdfError.Code.INVALID_EDIT, "placeSignature needs a field or a page")
    if (pageIndex !in 0 until doc.pageCount()) throw PdfError(PdfError.Code.INVALID_EDIT, "placeSignature: no page ${pageIndex + 1}")
    val page = doc.page(pageIndex)
    val r = op.rect!!
    if (op.image != null) {
        val img = images.embed(op.image)
        val key = page.node.newXObject("Image", img.ref)
        pushOperators(ctx, page, drawImageOps(key, r.x0, r.y0, r.x1 - r.x0, r.y1 - r.y0))
    } else pushOperators(ctx, page, inkOps(op.ink!!, r.x0, r.y0, r.x1 - r.x0, r.y1 - r.y0))
}

/** PDFContext's `formXObject`: BBox, Matrix, the given Resources, then Type and Subtype (and Filter, from the content stream). */
private fun formXObject(ctx: PdfContext, ops: List<String>, w: Double, h: Double, resources: PdfDict? = null): PdfContentStream {
    val d = ctx.dict(
        "BBox" to ctx.array(PdfNumber(0.0), PdfNumber(0.0), PdfNumber(w), PdfNumber(h)),
        "Matrix" to ctx.array(PdfNumber(1.0), PdfNumber(0.0), PdfNumber(0.0), PdfNumber(1.0), PdfNumber(0.0), PdfNumber(0.0)),
    )
    if (resources != null) d.set("Resources", resources)
    d.set("Type", PdfName.of("XObject"))
    d.set("Subtype", PdfName.of("Form"))
    return PdfContentStream(d, ops.toMutableList())
}

/**
 * pdf-lib's `PDFForm.flatten({ updateFieldAppearances: false })`: each widget's normal appearance is drawn on its page
 * as an XObject at the widget's rect, and the field is removed. Two changes from pdf-lib: a widget with no normal
 * appearance (pdf-lib throws) is removed without being drawn, and widget kids are taken out of /Annots as well as
 * deleted (pdf-lib leaves them there, and an incremental update would keep them).
 */
fun flattenForm(doc: PdfDocument) {
    val form = doc.catalog.lookup("AcroForm") as? PdfDict ?: return
    val ctx = doc.context
    val fields = formFields(form)
    val kids = HashSet<PdfRef>()
    for (f in fields) (f.dict.lookup("Kids") as? PdfArray)?.items?.forEach { if (it is PdfRef) kids.add(it) }
    for (f in fields) {
        for (w in f.widgets()) {
            val page = widgetPage(doc, w)
            val ap = appearanceRef(f, w) ?: continue
            val key = page.node.newXObject("FlatWidget", ap)
            val (x, y) = rectOf(w).toList()
            pushOperators(ctx, page, listOf("q", cm(1.0, 0.0, 0.0, 1.0, x, y), cm(1.0, 0.0, 0.0, 1.0, 0.0, 0.0), cm(1.0, 0.0, -0.0, 1.0, 0.0, 0.0), "$key Do", "Q"))
        }
        removeField(doc, form, f)
    }
    for (p in doc.pages()) {
        val annots = p.node.annots() ?: continue
        for (i in annots.size() - 1 downTo 0) if (annots.get(i) in kids) annots.remove(i)
    }
}

/** `findWidgetPage`: the page the widget's /P names, else the first page whose /Annots holds the widget. */
private fun widgetPage(doc: PdfDocument, widget: PdfDict): PdfPage {
    val p = widget.get("P") as? PdfRef
    doc.pages().firstOrNull { p != null && it.ref == p }?.let { return it }
    val ref = doc.context.indirectObjects.entries.firstOrNull { it.value === widget }?.key ?: throw PdfError(PdfError.Code.INVALID_PDF, "Could not find PDFRef for PDFObject")
    return doc.pages().firstOrNull { pg -> pg.node.annots()?.items?.contains(ref) == true } ?: throw PdfError(PdfError.Code.INVALID_PDF, "Could not find page for PDFRef $ref")
}

/** `findWidgetAppearanceRef`: /AP /N, or for a button its state for the field's value (else /Off); null when there is none. */
private fun appearanceRef(field: AcroField, widget: PdfDict): PdfRef? {
    var n: PdfObject? = (widget.lookup("AP") as? PdfDict)?.get("N")
    if (n is PdfDict && field.kind == "Btn" && field.flags and FormField.PUSHBUTTON == 0) {
        val value = field.dict.context.lookup(field.inherited("V")) as? PdfName ?: PdfName.of(FormField.OFF)
        (n.get(value) ?: n.get(FormField.OFF))?.let { if (it is PdfRef) n = it }
    }
    return n as? PdfRef
}

/** PDFForm's `removeField`, then PDFAcroForm's, which also drops a parent left with no kids. */
private fun removeField(doc: PdfDocument, form: PdfDict, field: AcroField) {
    val pages = LinkedHashSet<PdfPage>()
    for (w in field.widgets()) {
        val ap = appearanceRef(field, w)
        val page = widgetPage(doc, w)
        pages.add(page)
        if (ap != null) page.node.removeAnnot(ap)
    }
    for (p in pages) (field.ref as? PdfRef)?.let { p.node.removeAnnot(it) }
    removeAcroField(form, field)
    val kids = field.dict.lookup("Kids") as? PdfArray
    if (kids != null) for (k in kids.items) if (k is PdfRef) doc.context.delete(k)
    else (field.ref as? PdfRef)?.let { doc.context.delete(it) }
    (field.ref as? PdfRef)?.let { doc.context.delete(it) }
}

private fun removeAcroField(form: PdfDict, field: AcroField) {
    val parent = field.parent()
    val list = if (parent == null) form.lookup("Fields") as? PdfArray else parent.dict.lookup("Kids") as? PdfArray
    val i = list?.items?.indexOf(field.ref) ?: -1
    if (list == null || i < 0) throw PdfError(PdfError.Code.INVALID_PDF, "Tried to remove inexistent field ${field.name()}")
    list.remove(i)
    if (parent != null && list.size() == 0) removeAcroField(form, parent)
}

/** A signature field of the form: where its widget is, and whether it shows an appearance (signed or drawn into). */
class SignatureField(val name: String, val pageIndex: Int, val rect: DoubleArray, val hasAppearance: Boolean)

fun signatureFields(doc: PdfDocument): List<SignatureField> {
    val form = doc.catalog.lookup("AcroForm") as? PdfDict ?: return emptyList()
    val pages = doc.pages()
    return formFields(form).filter { it.kind == "Sig" }.mapNotNull { f ->
        val w = f.widgets().firstOrNull() ?: return@mapNotNull null
        val page = runCatching { widgetPage(doc, w) }.getOrNull() ?: return@mapNotNull null
        val (x, y, width, height) = rectOf(w).toList()
        val rect = doubleArrayOf(minOf(x, x + width), minOf(y, y + height), maxOf(x, x + width), maxOf(y, y + height))
        SignatureField(f.name(), pages.indexOf(page), rect, (w.lookup("AP") as? PdfDict)?.get("N") != null)
    }
}

/** A signature placed on a page by the op list, as the overlay shows it: the last placeSignature of its id. */
class PlacedSignature(val id: String, val pageIndex: Int, val rect: com.pagepatch.core.Rect, val op: com.pagepatch.core.json.Json)

fun placedSignatures(ops: List<com.pagepatch.core.json.Json>): List<PlacedSignature> {
    val live = LinkedHashMap<String, com.pagepatch.core.json.Json>()
    for (op in ops) {
        val o = op.obj
        val id = (o["id"] as? com.pagepatch.core.json.Json.Str)?.value ?: continue
        when (o["type"]) {
            com.pagepatch.core.json.Json.Str("placeSignature") -> live[id] = op
            com.pagepatch.core.json.Json.Str("removeSignature") -> live.remove(id)
            else -> {}
        }
    }
    return live.mapNotNull { (id, op) ->
        val o = op.obj
        val page = (o["pageIndex"] as? com.pagepatch.core.json.Json.Num)?.value?.toInt() ?: return@mapNotNull null
        val r = o.getValue("rect").obj
        PlacedSignature(id, page, com.pagepatch.core.Rect(r.getValue("x0").num, r.getValue("y0").num, r.getValue("x1").num, r.getValue("y1").num), op)
    }
}

/** "png", "gif" or "jpeg", from the image's own bytes (a provider's MIME type or a file's extension can be wrong); null for anything else. */
fun signatureImageFormat(b: ByteArray): String? = listOf("png", "gif", "jpeg").firstOrNull { signatureImageSize(it, b) != null }

/** Width and height in pixels of a PNG (its IHDR), a GIF (its screen) or a JPEG (its first SOF marker), else null. */
fun signatureImageSize(format: String, b: ByteArray): Pair<Int, Int>? {
    fun u16(i: Int) = ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
    fun u32(i: Int) = (u16(i) shl 16) or u16(i + 2)
    return when (format) {
        "png" -> if (b.size >= 24 && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte()) u32(16) to u32(20) else null
        "gif" -> if (b.size >= 10 && String(b, 0, 4, Charsets.ISO_8859_1) == "GIF8") {
            ((b[6].toInt() and 0xff) or ((b[7].toInt() and 0xff) shl 8)) to ((b[8].toInt() and 0xff) or ((b[9].toInt() and 0xff) shl 8))
        } else null
        "jpeg" -> {
            if (b.size < 4 || u16(0) != 0xffd8) return null
            var pos = 2
            while (pos + 3 < b.size) {
                val marker = u16(pos)
                if (marker in SOF_MARKERS) {
                    return if (pos + 9 <= b.size) u16(pos + 7) to u16(pos + 5) else null
                }
                pos += 2 + u16(pos + 2)
            }
            null
        }
        else -> null
    }
}
