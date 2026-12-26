package com.pagepatch.core

import com.pagepatch.core.crypto.StandardDecryptor
import com.pagepatch.core.crypto.readEncryptParams
import com.pagepatch.core.fonts.JS_S
import com.pagepatch.core.model.jsTrim
import com.pagepatch.core.pdf.EncryptedPdf
import com.pagepatch.core.pdf.Filters
import com.pagepatch.core.pdf.JsNumber
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfString

/** Port of load.ts. `decrypted`: the source was encrypted and has been decrypted in memory. */
class LoadedPdf(val doc: PdfDocument, val decrypted: Boolean)

private fun contains(bytes: ByteArray, needle: String, limit: Int = bytes.size): Boolean {
    val n = needle.toByteArray(Charsets.ISO_8859_1)
    val end = Math.min(limit, bytes.size) - n.size
    outer@ for (i in 0..end) {
        for (k in n.indices) if (bytes[i + k] != n[k]) continue@outer
        return true
    }
    return false
}

fun loadPdf(bytes: ByteArray, password: String? = null): LoadedPdf {
    if (!contains(bytes, "%PDF-", 1024)) throw PdfError(PdfError.Code.INVALID_PDF, "Not a PDF file (missing %PDF- header)")
    val plainError: Exception
    try {
        return LoadedPdf(PdfDocument.load(bytes), false)
    } catch (e: EncryptedPdf) {
        plainError = e
    } catch (e: RuntimeException) {
        // Any parse failure: reported as INVALID_PDF unless the file looks encrypted, as load.ts does.
        if (!contains(bytes, "/Encrypt")) throw PdfError(PdfError.Code.INVALID_PDF, "Could not parse PDF: ${e.message}")
        plainError = e
    }
    return try {
        loadEncrypted(bytes, password, plainError)
    } catch (e: PdfError) {
        throw e
    } catch (e: RuntimeException) {
        // A broken object, filter or key in an encrypted file: callers only ever see PdfError.
        throw PdfError(PdfError.Code.INVALID_PDF, "Could not parse PDF: ${e.message}")
    }
}

private fun loadEncrypted(bytes: ByteArray, password: String?, plainError: Exception): LoadedPdf {
    val probe = PdfDocument.load(bytes, ignoreEncryption = true) { _, _ -> null }
    val encRaw = probe.context.trailerInfo.encrypt
    val encrypt = probe.context.lookup(encRaw) as? PdfDict
        ?: throw PdfError(PdfError.Code.INVALID_PDF, "Could not parse PDF: ${plainError.message}")
    val id = probe.context.lookup(probe.context.trailerInfo.id)
    val params = readEncryptParams(encrypt, id as? PdfArray)

    val decryptor = StandardDecryptor.open(params, password ?: "")
    if (decryptor == null) {
        if (password == null) throw PdfError(PdfError.Code.ENCRYPTED, "The PDF is password-protected; a password is required")
        throw PdfError(PdfError.Code.BAD_PASSWORD, "The password is incorrect")
    }

    val objStmMembers = HashSet<Double>()
    val doc = PdfDocument.load(bytes, ignoreEncryption = true) { raw, ref ->
        val plain = PdfRawStream(raw.dict, decryptor.decryptStream(ref.objectNumber, ref.generationNumber, raw.contents))
        objStmMembers.addAll(objectStreamMembers(plain))
        Filters.decode(plain)
    }

    val encryptRef = encRaw as? PdfRef
    val ctx = doc.context
    for ((ref, obj) in ctx.enumerateIndirectObjects()) {
        if (ref.objectNumber.toDouble() in objStmMembers) continue
        if (encryptRef != null && ref === encryptRef) continue
        val decStr = { s: PdfObject ->
            val raw = if (s is PdfString) s.asBytes() else (s as PdfHexString).asBytes()
            lowerHex(decryptor.decryptString(ref.objectNumber, ref.generationNumber, raw))
        }
        if (obj is PdfRawStream) {
            val type = obj.dict.lookup("Type")
            if (type === PdfName.of("XRef")) continue
            transformStrings(obj.dict, decStr)
            val skipMeta = type === PdfName.of("Metadata") && !params.encryptMetadata
            if (!skipMeta) ctx.assign(ref, PdfRawStream(obj.dict, decryptor.decryptStream(ref.objectNumber, ref.generationNumber, obj.contents)))
        } else {
            val replaced = transformStrings(obj, decStr)
            if (replaced !== obj) ctx.assign(ref, replaced)
        }
    }
    ctx.trailerInfo.encrypt = null
    return LoadedPdf(doc, true)
}

/** Buffer.toString('hex') is lower case. */
private fun lowerHex(b: ByteArray): PdfHexString {
    val sb = StringBuilder(b.size * 2)
    for (x in b) sb.append(Character.forDigit((x.toInt() shr 4) and 0xf, 16)).append(Character.forDigit(x.toInt() and 0xf, 16))
    return PdfHexString(sb.toString())
}

private val JS_WS = Regex("[$JS_S]+")

private fun objectStreamMembers(raw: PdfRawStream): List<Double> {
    val n = raw.dict.lookup("N")
    val first = raw.dict.lookup("First")
    if (n == null || first == null) return emptyList()
    val data = Filters.decode(raw)
    val firstNum = JsNumber.number(first.toString()) ?: Double.NaN
    val end = if (firstNum.isNaN()) 0 else Math.max(0.0, Math.min(data.size.toDouble(), Math.floor(firstNum))).toInt()
    val header = String(data, 0, end, Charsets.ISO_8859_1)
    val nums = jsTrim(header).split(JS_WS).map { JsNumber.number(it) ?: Double.NaN }
    val out = ArrayList<Double>()
    var i = 0
    while (i + 1 < nums.size) { out.add(nums[i]); i += 2 }
    return out
}

/** Applies fn to every string reachable without following references; returns the (possibly new) object. */
private fun transformStrings(obj: PdfObject, fn: (PdfObject) -> PdfObject): PdfObject {
    if (obj is PdfString || obj is PdfHexString) return fn(obj)
    if (obj is PdfArray) {
        for (i in 0 until obj.size()) {
            val item = obj.get(i)
            val t = transformStrings(item, fn)
            if (t !== item) obj.set(i, t)
        }
    } else if (obj is PdfDict) {
        for ((k, v) in obj.entries()) {
            val t = transformStrings(v, fn)
            if (t !== v) obj.set(k, t)
        }
    }
    return obj
}
