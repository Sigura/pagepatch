package com.pagepatch.core.pdf

/** A page as pdf-lib's PDFPage exposes it to the reference engine. */
class PdfPage(val node: PdfPageLeaf, val ref: PdfRef) {
    /** x, y, width, height of the MediaBox. */
    fun mediaBox(): DoubleArray = node.mediaBox().asRectangle()
    fun cropBox(): DoubleArray = node.cropBox()?.asRectangle() ?: mediaBox()
    fun width() = mediaBox()[2]
    fun height() = mediaBox()[3]
    fun rotation(): Double = node.rotate()?.value ?: 0.0

    fun setRotation(degrees: Double) = node.set("Rotate", PdfNumber(degrees))

    fun setMediaBox(x: Double, y: Double, width: Double, height: Double) =
        node.set("MediaBox", node.context.array(PdfNumber(x), PdfNumber(y), PdfNumber(x + width), PdfNumber(y + height)))
}

/** pdf-lib's PDFDocument, as far as the reference engine uses it. */
class PdfDocument(val context: PdfContext) {
    val catalog: PdfCatalog
        get() = context.lookup(context.trailerInfo.root) as? PdfCatalog ?: throw PdfLibError("Document has no catalog")

    val isEncrypted: Boolean get() = context.lookup(context.trailerInfo.encrypt) != null

    private var pageCache: List<PdfPage>? = null

    fun pages(): List<PdfPage> = pageCache ?: computePages().also { pageCache = it }

    fun invalidatePages() { pageCache = null }

    fun page(i: Int): PdfPage = pages()[i]

    fun pageCount() = pages().size

    /** pdf-lib's `addPage([w, h])`: a new leaf with an empty /Resources and a MediaBox of that size, appended to the tree. */
    fun addPage(width: Double, height: Double): PdfPage = insertPage(pageCount(), createPage(width, height))

    /** pdf-lib's `PDFPage.create` and `setSize`: a registered leaf that is in no page tree yet. */
    fun createPage(width: Double, height: Double): PdfPage {
        val leaf = PdfPageLeaf(context, LinkedHashMap()).also { it.autoNormalizeCTM = false }
        leaf.set("Type", PdfName.of("Page"))
        leaf.set("Parent", PdfRef.of(-1))
        leaf.set("Resources", PdfDict(context))
        leaf.set("MediaBox", context.array(PdfNumber(0.0), PdfNumber(0.0), PdfNumber(612.0), PdfNumber(792.0)))
        val page = PdfPage(leaf, context.register(leaf))
        page.setMediaBox(0.0, 0.0, width, height)
        return page
    }

    fun addPage(page: PdfPage) = insertPage(pageCount(), page)

    fun insertPage(index: Int, page: PdfPage): PdfPage {
        val parent = catalog.pages().insertLeafNode(page.ref, index) ?: (catalog.get("Pages") as PdfRef)
        page.node.set("Parent", parent)
        invalidatePages()
        return page
    }

    private fun computePages(): List<PdfPage> {
        val out = ArrayList<PdfPage>()
        val seen = HashMap<PdfPageLeaf, PdfPage>()
        catalog.pages().traverse { node, ref ->
            if (node is PdfPageLeaf) out.add(seen.getOrPut(node) { PdfPage(node, ref) })
        }
        return out
    }

    companion object {
        /** PDFDocument.load: throws EncryptedPdf when the trailer has /Encrypt and `ignoreEncryption` is false. */
        fun load(
            bytes: ByteArray,
            ignoreEncryption: Boolean = false,
            objectStream: ((PdfRawStream, PdfRef) -> ByteArray?)? = null,
        ): PdfDocument {
            val ctx = if (objectStream != null) PdfParser(bytes, objectStream).parseDocument() else PdfParser(bytes).parseDocument()
            val doc = PdfDocument(ctx)
            if (!ignoreEncryption && doc.isEncrypted) throw EncryptedPdf()
            return doc
        }
    }
}

class EncryptedPdf : RuntimeException(
    "Input document to `PDFDocument.load` is encrypted. You can use `PDFDocument.load(..., { ignoreEncryption: true })` if you wish to load the document anyways.",
)

/**
 * pdf-lib's PDFObjectCopier: deep copies objects of `src` into `dest`. Each indirect object is copied once (a new
 * reference in `dest`, taken before its value is copied); a page leaf takes its inherited attributes along and leaves
 * its parent behind.
 */
class ObjectCopier(private val src: PdfContext, private val dest: PdfContext) {
    private val traversed = java.util.IdentityHashMap<PdfObject, PdfObject>()

    fun copy(o: PdfObject): PdfObject = when (o) {
        is PdfPageLeaf -> copyPage(o)
        is PdfDict -> copyDict(o)
        is PdfArray -> copyArray(o)
        is PdfRawStream -> copyStream(o)
        is PdfRef -> copyRef(o)
        else -> o
    }

    private fun copyPage(page: PdfPageLeaf): PdfDict {
        val cloned = page.clone(page.context)
        for (key in listOf("Resources", "MediaBox", "CropBox", "Rotate")) {
            val value = cloned.inheritable(key)
            if (cloned.get(key) == null && value != null) cloned.set(key, value)
        }
        cloned.delete(PdfName.of("Parent"))
        return copyDict(cloned)
    }

    private fun copyDict(d: PdfDict): PdfDict {
        (traversed[d] as? PdfDict)?.let { return it }
        val cloned = d.clone(dest)
        traversed[d] = cloned
        for ((k, v) in d.entries()) cloned.set(k, copy(v))
        return cloned
    }

    private fun copyArray(a: PdfArray): PdfArray {
        (traversed[a] as? PdfArray)?.let { return it }
        val cloned = a.clone(dest)
        traversed[a] = cloned
        for (i in 0 until a.size()) cloned.set(i, copy(a.get(i)))
        return cloned
    }

    private fun copyStream(s: PdfRawStream): PdfRawStream {
        (traversed[s] as? PdfRawStream)?.let { return it }
        val cloned = s.clone(dest)
        traversed[s] = cloned
        for ((k, v) in s.dict.entries()) cloned.dict.set(k, copy(v))
        return cloned
    }

    private fun copyRef(ref: PdfRef): PdfRef {
        if (!traversed.containsKey(ref)) {
            val newRef = dest.nextRef()
            traversed[ref] = newRef
            src.lookup(ref)?.let { dest.assign(newRef, copy(it)) }
        }
        return traversed[ref] as PdfRef
    }
}
