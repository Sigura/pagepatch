package com.pagepatch.core.save

import com.pagepatch.core.PdfError
import com.pagepatch.core.pdf.PdfContext
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfSerializer
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** Port of save/incremental.ts. */

/** SHA-1 of every indirect object's serialization, by "num gen". */
typealias ObjectSnapshot = Map<String, String>

private fun key(num: Int, gen: Int) = "$num $gen"

private fun serialize(obj: PdfObject): ByteArray = ByteArrayOutputStream().also { PdfSerializer.write(obj, it) }.toByteArray()

private fun digest(b: ByteArray): String = MessageDigest.getInstance("SHA-1").digest(b).joinToString("") { "%02x".format(it) }

/** Hashes the serialization of every indirect object, taken right after loading. */
fun snapshotObjects(ctx: PdfContext): ObjectSnapshot =
    LinkedHashMap<String, String>().also { snap -> for ((ref, obj) in ctx.enumerateIndirectObjects()) snap[key(ref.objectNumber, ref.generationNumber)] = digest(serialize(obj)) }

private val STARTXREF_END = Regex("startxref\\s+(\\d+)\\s*(?:%%EOF)?\\s*$")
private val STARTXREF = Regex("startxref\\s+(\\d+)")

private fun lastStartXref(bytes: ByteArray): Int {
    val from = maxOf(0, bytes.size - 4096)
    val tail = String(bytes, from, bytes.size - from, Charsets.ISO_8859_1)
    val m = STARTXREF_END.find(tail) ?: STARTXREF.findAll(tail).lastOrNull()
        ?: throw PdfError(PdfError.Code.INVALID_PDF, "No startxref found; an incremental update is not possible")
    return m.groupValues[1].toDouble().toInt()
}

/**
 * Appends every object whose serialization differs from the snapshot (or is new) as an incremental update:
 * objects, a classic xref section and a trailer with /Prev. The original bytes stay a prefix.
 */
fun writeIncremental(original: ByteArray, ctx: PdfContext, snapshot: ObjectSnapshot): ByteArray {
    class Changed(val num: Int, val gen: Int, val bytes: ByteArray)
    val changed = ArrayList<Changed>()
    for ((ref, obj) in ctx.enumerateIndirectObjects()) {
        val bytes = serialize(obj)
        if (snapshot[key(ref.objectNumber, ref.generationNumber)] != digest(bytes)) changed.add(Changed(ref.objectNumber, ref.generationNumber, bytes))
    }
    if (changed.isEmpty()) return original
    changed.sortBy { it.num }

    val prev = lastStartXref(original)
    val out = ByteArrayOutputStream(original.size + 4096)
    fun enc(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
    out.write(original)
    val lastByte = original.lastOrNull()?.toInt()
    if (lastByte != 0x0a && lastByte != 0x0d) enc("\n")

    val offsets = HashMap<Int, Int>()
    for (c in changed) {
        offsets[c.num] = out.size()
        enc("${c.num} ${c.gen} obj\n")
        out.write(c.bytes)
        enc("\nendobj\n")
    }

    val xrefOffset = out.size()
    val xref = StringBuilder("xref\n")
    var i = 0
    while (i < changed.size) {
        var j = i
        while (j + 1 < changed.size && changed[j + 1].num == changed[j].num + 1) j++
        xref.append("${changed[i].num} ${j - i + 1}\n")
        for (k in i..j) xref.append("${offsets.getValue(changed[k].num).toString().padStart(10, '0')} ${changed[k].gen.toString().padStart(5, '0')} n \n")
        i = j + 1
    }
    val t = ctx.trailerInfo
    val root = t.root ?: throw PdfError(PdfError.Code.INVALID_PDF, "Trailer has no /Root")
    val size = maxOf(ctx.largestObjectNumber, changed.maxOf { it.num }) + 1
    val entries = arrayListOf("/Size $size", "/Root ${String(serialize(root), Charsets.ISO_8859_1)}")
    t.info?.let { entries.add("/Info ${String(serialize(it), Charsets.ISO_8859_1)}") }
    t.id?.let { entries.add("/ID ${String(serialize(it), Charsets.ISO_8859_1)}") }
    entries.add("/Prev $prev")
    enc("${xref}trailer\n<< ${entries.joinToString(" ")} >>\nstartxref\n$xrefOffset\n%%EOF\n")
    return out.toByteArray()
}
