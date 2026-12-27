package com.pagepatch.core

import com.pagepatch.core.crypto.CipherMethod
import com.pagepatch.core.crypto.EncryptParams
import com.pagepatch.core.crypto.computeLegacyKey
import com.pagepatch.core.crypto.computeLegacyO
import com.pagepatch.core.crypto.computeLegacyU
import com.pagepatch.core.crypto.rc4
import com.pagepatch.core.crypto.aesEncryptNoPad
import com.pagepatch.core.crypto.hashR6
import com.pagepatch.core.pdf.Filters
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfWriter
import com.pagepatch.core.pdf.saveWithObjectStreams
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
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

private fun hex(b: ByteArray) = PdfHexString(b.joinToString("") { "%02x".format(it.toInt() and 0xff) })

/** Replaces each string in a dict or array, at any depth, by `f` of its bytes (as a hex string). Stream dicts are left alone. */
private fun encryptStrings(obj: Any, f: (ByteArray) -> ByteArray) {
    fun strBytes(v: Any) = if (v is PdfString) v.asBytes() else (v as PdfHexString).asBytes()
    if (obj is PdfDict) for ((name, v) in obj.entries()) {
        if (v is PdfString || v is PdfHexString) obj.set(name, hex(f(strBytes(v)))) else encryptStrings(v, f)
    }
    if (obj is PdfArray) for (i in 0 until obj.size()) {
        val v = obj.get(i)
        if (v is PdfString || v is PdfHexString) obj.set(i, hex(f(strBytes(v)))) else encryptStrings(v, f)
    }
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
    val ctx = doc.context
    for ((ref, obj) in ctx.enumerateIndirectObjects()) {
        val k = objKey(ref.objectNumber, ref.generationNumber)
        if (obj is PdfRawStream) ctx.assign(ref, PdfRawStream(obj.dict, rc4(k, obj.contents)))
        encryptStrings(obj) { rc4(k, it) }
    }
    val enc = ctx.dict(
        "Filter" to PdfName.of("Standard"), "V" to PdfNumber(2.0), "R" to PdfNumber(3.0), "Length" to PdfNumber(128.0),
        "P" to PdfNumber(-4.0), "O" to hex(o), "U" to hex(u),
    )
    ctx.trailerInfo.encrypt = ctx.register(enc)
    ctx.trailerInfo.id = ctx.array(hex(id0), hex(id0))
    return doc.saveClassic()
}

/**
 * Encrypts a fixture with AES, 128-bit (V4/R4, AESV2) or 256-bit (V5/R6, AESV3), with a classic xref. The salts, IVs
 * and the AES-256 file key are fixed, so the bytes are the same on every run. With `objectStreams`, the fixture is
 * first written with object streams; they stay streams, each encrypted as a whole, and the strings of the objects
 * inside them stay plain, as the spec says. The xref doesn't list those objects: the parser reads the file front to
 * back and never uses it.
 */
internal fun encryptAes(source: ByteArray, userPassword: String, ownerPassword: String, bits: Int, objectStreams: Boolean = false): ByteArray {
    require(bits == 128 || bits == 256)
    val objStms = LinkedHashMap<PdfRef, PdfRawStream>()
    val members = HashSet<Int>()
    val doc = if (!objectStreams) loadPdf(source).doc else PdfDocument.load(loadPdf(source).doc.saveWithObjectStreams()) { raw, ref ->
        objStms[ref] = raw
        Filters.decode(raw).also { data ->
            val n = (raw.dict.lookup("N") as PdfNumber).value.toInt()
            val head = String(data, 0, (raw.dict.lookup("First") as PdfNumber).value.toInt(), Charsets.ISO_8859_1).trim().split(Regex("\\s+"))
            for (i in 0 until n) members.add(head[2 * i].toInt())
        }
    }
    val ctx = doc.context
    for (m in members) ctx.delete(PdfRef.of(m))
    for ((ref, raw) in objStms) ctx.assign(ref, raw)
    val utf8 = { s: String -> s.toByteArray(Charsets.UTF_8) }
    val id0 = MessageDigest.getInstance("MD5").digest(utf8(userPassword + ownerPassword + bits))
    val p = -4
    var iv = 0
    fun aes(key: ByteArray, data: ByteArray): ByteArray {
        val ivBytes = ByteArray(16) { (iv * 16 + it).toByte() }.also { iv++ }
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivBytes))
        return ivBytes + c.doFinal(data)
    }
    val fileKey: ByteArray
    val enc: PdfDict
    if (bits == 128) {
        val latin1 = { s: String -> s.toByteArray(Charsets.ISO_8859_1) }
        val o = computeLegacyO(4.0, 16.0, latin1(ownerPassword), latin1(userPassword))
        val params = EncryptParams(4.0, 4.0, 16.0, o, ByteArray(32), p = p, id0 = id0, encryptMetadata = true, stmMethod = CipherMethod.AES128, strMethod = CipherMethod.AES128)
        fileKey = computeLegacyKey(params, latin1(userPassword))
        enc = ctx.dict(
            "Filter" to PdfName.of("Standard"), "V" to PdfNumber(4.0), "R" to PdfNumber(4.0), "Length" to PdfNumber(128.0), "P" to PdfNumber(p.toDouble()),
            "O" to hex(o), "U" to hex(computeLegacyU(params, fileKey)),
            "CF" to ctx.dict("StdCF" to ctx.dict("AuthEvent" to PdfName.of("DocOpen"), "CFM" to PdfName.of("AESV2"), "Length" to PdfNumber(16.0))),
            "StmF" to PdfName.of("StdCF"), "StrF" to PdfName.of("StdCF"),
        )
    } else {
        fileKey = ByteArray(32) { (0xa0 + it).toByte() }
        fun salt(from: Int) = ByteArray(8) { (from + it).toByte() }
        fun wrap(k: ByteArray, data: ByteArray) = aesEncryptNoPad(k, ByteArray(16), data)
        val user = utf8(userPassword)
        val owner = utf8(ownerPassword)
        val u = hashR6(user, salt(1), ByteArray(0), 6.0) + salt(1) + salt(9)
        val ue = wrap(hashR6(user, salt(9), ByteArray(0), 6.0), fileKey)
        val o = hashR6(owner, salt(17), u, 6.0) + salt(17) + salt(25)
        val oe = wrap(hashR6(owner, salt(25), u, 6.0), fileKey)
        val permsPlain = byteArrayOf(p.toByte(), (p shr 8).toByte(), (p shr 16).toByte(), (p shr 24).toByte(), -1, -1, -1, -1, 'T'.code.toByte(), 'a'.code.toByte(), 'd'.code.toByte(), 'b'.code.toByte(), 0, 0, 0, 0)
        val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(fileKey, "AES")) }
        enc = ctx.dict(
            "Filter" to PdfName.of("Standard"), "V" to PdfNumber(5.0), "R" to PdfNumber(6.0), "Length" to PdfNumber(256.0), "P" to PdfNumber(p.toDouble()),
            "O" to hex(o), "U" to hex(u), "OE" to hex(oe), "UE" to hex(ue), "Perms" to hex(ecb.doFinal(permsPlain)),
            "CF" to ctx.dict("StdCF" to ctx.dict("AuthEvent" to PdfName.of("DocOpen"), "CFM" to PdfName.of("AESV3"), "Length" to PdfNumber(32.0))),
            "StmF" to PdfName.of("StdCF"), "StrF" to PdfName.of("StdCF"),
        )
    }
    fun objKey(n: Int, g: Int): ByteArray {
        if (bits == 256) return fileKey
        val h = MessageDigest.getInstance("MD5")
        h.update(fileKey)
        h.update(byteArrayOf((n and 255).toByte(), ((n shr 8) and 255).toByte(), ((n shr 16) and 255).toByte(), (g and 255).toByte(), ((g shr 8) and 255).toByte()))
        h.update("sAlT".toByteArray(Charsets.ISO_8859_1))
        return h.digest().copyOfRange(0, 16)
    }
    for ((ref, obj) in ctx.enumerateIndirectObjects()) {
        val k = objKey(ref.objectNumber, ref.generationNumber)
        if (obj is PdfRawStream) ctx.assign(ref, PdfRawStream(obj.dict, aes(k, obj.contents)))
        encryptStrings(obj) { aes(k, it) }
    }
    ctx.trailerInfo.encrypt = ctx.register(enc)
    ctx.trailerInfo.id = ctx.array(hex(id0), hex(id0))
    // Not saveClassic: it looks the pages up, and the catalog now sits inside an encrypted object stream.
    return PdfWriter.serialize(ctx)
}
