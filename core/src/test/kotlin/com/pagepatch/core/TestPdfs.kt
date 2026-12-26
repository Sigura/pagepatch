package com.pagepatch.core

import com.pagepatch.core.crypto.CipherMethod
import com.pagepatch.core.crypto.EncryptParams
import com.pagepatch.core.crypto.computeLegacyKey
import com.pagepatch.core.crypto.computeLegacyO
import com.pagepatch.core.crypto.computeLegacyU
import com.pagepatch.core.crypto.rc4
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfPage
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfString
import com.pagepatch.core.pdf.saveClassic
import java.security.MessageDigest

/** Ports of pdf-core/test/helpers.ts: small generated files for the tests. */

/** makePdf: pages of `size` with "<label> page <n>" in Helvetica at (20, 350). */
internal fun makePdf(pageCount: Int, label: String, width: Double = 300.0, height: Double = 400.0, rotate: Int = 0): PdfDocument {
    val doc = createPdfDocument()
    val ctx = doc.context
    val font = ctx.register(ctx.dict("Type" to PdfName.of("Font"), "Subtype" to PdfName.of("Type1"), "BaseFont" to PdfName.of("Helvetica"), "Encoding" to PdfName.of("WinAnsiEncoding")))
    repeat(pageCount) { i ->
        val page = doc.addPage(width, height)
        if (rotate != 0) page.setRotation(rotate.toDouble())
        (page.node.get("Resources") as PdfDict).set("Font", ctx.dict("F1" to font))
        val text = "BT /F1 14 Tf 20 350 Td ($label page ${i + 1}) Tj ET"
        page.node.set("Contents", ctx.register(PdfRawStream(PdfDict(ctx), text.toByteArray(Charsets.ISO_8859_1))))
    }
    return doc
}

internal fun addInternalLink(doc: PdfDocument, from: PdfPage, to: PdfPage) {
    val ctx = doc.context
    fun nums(vararg v: Int) = ctx.array(*v.map { PdfNumber(it.toDouble()) }.toTypedArray())
    val link = ctx.dict(
        "Type" to PdfName.of("Annot"), "Subtype" to PdfName.of("Link"), "Rect" to nums(10, 10, 100, 30), "Border" to nums(0, 0, 0),
        "Dest" to ctx.array(to.ref, PdfName.of("Fit")),
    )
    addAnnot(from, ctx.register(link))
}

internal fun addAnnot(page: PdfPage, annot: com.pagepatch.core.pdf.PdfRef) {
    val annots = page.node.lookup("Annots") as? PdfArray ?: page.node.context.array().also { page.node.set("Annots", it) }
    annots.push(annot)
}

/** Port of test/helpers.ts encryptRc4 (RC4-128, V2/R3, classic xref), applied to a fixture instead of a generated file. */
internal fun encryptRc4(source: ByteArray, userPassword: String, ownerPassword: String): ByteArray {
    val doc = loadPdf(source).doc
    val latin1 = { s: String -> s.toByteArray(Charsets.ISO_8859_1) }
    val id0 = MessageDigest.getInstance("MD5").digest((userPassword + ownerPassword).toByteArray(Charsets.UTF_8))
    val o = computeLegacyO(3.0, 16.0, latin1(ownerPassword), latin1(userPassword))
    val params = EncryptParams(2.0, 3.0, 16.0, o, ByteArray(32), p = -4, id0 = id0, encryptMetadata = true, stmMethod = CipherMethod.RC4, strMethod = CipherMethod.RC4)
    val key = computeLegacyKey(params, latin1(userPassword))
    val u = computeLegacyU(params, key)
    fun objKey(n: Int, g: Int): ByteArray {
        val h = MessageDigest.getInstance("MD5")
        h.update(key)
        h.update(byteArrayOf((n and 255).toByte(), ((n shr 8) and 255).toByte(), ((n shr 16) and 255).toByte(), (g and 255).toByte(), ((g shr 8) and 255).toByte()))
        return h.digest().copyOfRange(0, 16)
    }
    fun hex(b: ByteArray) = PdfHexString(b.joinToString("") { "%02x".format(it.toInt() and 0xff) })
    fun strBytes(v: Any) = if (v is PdfString) v.asBytes() else (v as PdfHexString).asBytes()
    fun encStrings(obj: Any, k: ByteArray) {
        if (obj is PdfDict) for ((name, v) in obj.entries()) {
            if (v is PdfString || v is PdfHexString) obj.set(name, hex(rc4(k, strBytes(v)))) else encStrings(v, k)
        }
        if (obj is PdfArray) for (i in 0 until obj.size()) {
            val v = obj.get(i)
            if (v is PdfString || v is PdfHexString) obj.set(i, hex(rc4(k, strBytes(v)))) else encStrings(v, k)
        }
    }
    val ctx = doc.context
    for ((ref, obj) in ctx.enumerateIndirectObjects()) {
        val k = objKey(ref.objectNumber, ref.generationNumber)
        if (obj is PdfRawStream) ctx.assign(ref, PdfRawStream(obj.dict, rc4(k, obj.contents)))
        encStrings(obj, k)
    }
    val enc = ctx.dict(
        "Filter" to PdfName.of("Standard"), "V" to PdfNumber(2.0), "R" to PdfNumber(3.0), "Length" to PdfNumber(128.0),
        "P" to PdfNumber(-4.0), "O" to hex(o), "U" to hex(u),
    )
    ctx.trailerInfo.encrypt = ctx.register(enc)
    ctx.trailerInfo.id = ctx.array(hex(id0), hex(id0))
    return doc.saveClassic()
}
