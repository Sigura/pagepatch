package com.pagepatch.core.pdf

import java.io.ByteArrayOutputStream

/** pdf-lib 1.17.1's object serialization (`copyBytesInto`): every char is written as its low byte, like `copyStringIntoBuffer`. */
object PdfSerializer {
    private fun ByteArrayOutputStream.ascii(s: String) { for (c in s) write(c.code and 0xff) }

    fun write(o: PdfObject, out: ByteArrayOutputStream) {
        when (o) {
            is PdfNull, is PdfBool, is PdfNumber, is PdfName, is PdfString, is PdfHexString, is PdfRef -> out.ascii(o.toString())
            is PdfArray -> {
                out.ascii("[ ")
                for (item in o.items) { write(item, out); out.write(' '.code) }
                out.write(']'.code)
            }
            is PdfStream -> {
                updateDict(o)
                write(o.dict, out)
                out.ascii("\nstream\n")
                out.write(contents(o))
                out.ascii("\nendstream")
            }
            is PdfDict -> {
                out.ascii("<<\n")
                for ((k, v) in o.map) {
                    write(k, out)
                    out.write(' '.code)
                    write(v, out)
                    out.write('\n'.code)
                }
                out.ascii(">>")
            }
            is PdfInvalidObject -> out.write(o.data)
        }
    }

    private fun contents(s: PdfStream): ByteArray = when (s) {
        is PdfRawStream -> s.contents
        is PdfContentStream -> s.encoded()
        else -> throw IllegalArgumentException("unknown stream type ${s::class.simpleName}")
    }

    /** PDFStream.updateDict: /Length becomes the size of the contents (in place when the key exists, else appended). */
    fun updateDict(s: PdfStream) = s.dict.set("Length", PdfNumber(contents(s).size.toDouble()))
}

/** pdf-lib 1.17.1's PDFWriter: `save({ useObjectStreams: false })` of an untouched document, a classic xref table at the end. */
object PdfWriter {
    private fun ByteArrayOutputStream.ascii(s: String) { for (c in s) write(c.code and 0xff) }

    private class Entry(val ref: PdfRef, val offset: Int, val deleted: Boolean)

    fun serialize(context: PdfContext): ByteArray {
        val out = ByteArrayOutputStream()
        out.ascii("%PDF-1.7\n%")
        repeat(4) { out.write(129) }
        out.ascii("\n\n")
        // Subsections of consecutive object numbers, starting with the free entry 0 65535.
        val subsections = ArrayList<MutableList<Entry>>()
        subsections.add(arrayListOf(Entry(PdfRef.of(0, 65535), 0, true)))
        for ((ref, obj) in context.enumerateIndirectObjects()) {
            val chunk = subsections.last()
            val entry = Entry(ref, out.size(), false)
            if (ref.objectNumber - chunk.last().ref.objectNumber > 1) subsections.add(arrayListOf(entry)) else chunk.add(entry)
            out.ascii("${ref.objectNumber} ${ref.generationNumber} obj\n")
            PdfSerializer.write(obj, out)
            out.ascii("\nendobj\n\n")
        }
        val xrefOffset = out.size()
        out.ascii("xref\n")
        for (range in subsections) {
            out.ascii("${range[0].ref.objectNumber} ${range.size}\n")
            for (e in range) out.ascii("${e.offset.toString().padStart(10, '0')} ${e.ref.generationNumber.toString().padStart(5, '0')} ${if (e.deleted) 'f' else 'n'} \n")
        }
        out.write('\n'.code)
        val info = context.trailerInfo
        val trailer = PdfDict(context)
        trailer.set("Size", PdfNumber((context.largestObjectNumber + 1).toDouble()))
        info.root?.let { trailer.set("Root", it) }
        info.encrypt?.let { trailer.set("Encrypt", it) }
        info.info?.let { trailer.set("Info", it) }
        info.id?.let { trailer.set("ID", it) }
        out.ascii("trailer\n")
        PdfSerializer.write(trailer, out)
        out.ascii("\n\nstartxref\n$xrefOffset\n%%EOF")
        return out.toByteArray()
    }
}

/**
 * PDFDocument.save({ useObjectStreams: false }) for a loaded document: nothing to embed or flush, so it is the
 * writer alone. pdf-lib would add a blank page to a document without pages; that path is not ported.
 */
fun PdfDocument.saveClassic(): ByteArray {
    if (pages().isEmpty()) throw com.pagepatch.core.PdfError(com.pagepatch.core.PdfError.Code.UNSUPPORTED, "Saving a document without pages is not supported")
    return PdfWriter.serialize(context)
}

/**
 * PDFDocument.save({ useObjectStreams: true }) for a document with nothing to embed: pdf-lib's PDFStreamWriter. Objects
 * other than streams go into object streams of 50; a cross-reference stream ends the file.
 */
fun PdfDocument.saveWithObjectStreams(): ByteArray {
    if (pages().isEmpty()) throw com.pagepatch.core.PdfError(com.pagepatch.core.PdfError.Code.UNSUPPORTED, "Saving a document without pages is not supported")
    return PdfStreamWriter.serialize(context)
}

private object PdfStreamWriter {
    private const val OBJECTS_PER_STREAM = 50

    private fun bytesOf(o: PdfObject) = ByteArrayOutputStream().also { PdfSerializer.write(o, it) }.toByteArray()

    /** One xref entry: type 0 (free), 1 (offset) or 2 (in an object stream), as pdf-lib's entry tuples. */
    private class Entry(val ref: PdfRef, val type: Int, val second: Int, val third: Int)

    /** `Math.ceil(n.toString(2).length / 8)` */
    private fun sizeInBytes(n: Int) = (Integer.toBinaryString(n).length + 7) / 8

    fun serialize(ctx: PdfContext): ByteArray {
        var objectNumber = ctx.largestObjectNumber + 1
        val header = ByteArrayOutputStream().apply {
            for (c in "%PDF-1.7\n%") write(c.code)
            repeat(4) { write(129) }
            write('\n'.code)
            write('\n'.code)
        }.toByteArray()
        val body = ByteArrayOutputStream()
        body.write(header)
        val entries = arrayListOf(Entry(PdfRef.of(0, 65535), 0, 0, 65535))
        val chunks = ArrayList<MutableList<Pair<PdfRef, PdfObject>>>()
        val streamRefs = ArrayList<PdfRef>()
        fun writeObject(ref: PdfRef, obj: PdfObject) {
            for (c in "${ref.objectNumber} ${ref.generationNumber} obj\n") body.write(c.code)
            PdfSerializer.write(obj, body)
            for (c in "\nendobj\n\n") body.write(c.code)
        }
        for ((ref, obj) in ctx.enumerateIndirectObjects()) {
            val plain = ref == ctx.trailerInfo.encrypt || obj is PdfStream || obj is PdfInvalidObject || ref.generationNumber != 0
            if (plain) {
                entries.add(Entry(ref, 1, body.size(), ref.generationNumber))
                writeObject(ref, obj)
            } else {
                if (chunks.isEmpty() || chunks.last().size % OBJECTS_PER_STREAM == 0) {
                    chunks.add(ArrayList())
                    streamRefs.add(PdfRef.of(objectNumber++))
                }
                entries.add(Entry(ref, 2, streamRefs.last().objectNumber, chunks.last().size))
                chunks.last().add(ref to obj)
            }
        }
        chunks.forEachIndexed { i, chunk ->
            val offsets = StringBuilder()
            val objects = ByteArrayOutputStream()
            for ((ref, obj) in chunk) {
                offsets.append("${ref.objectNumber} ${objects.size()} ")
                objects.write(bytesOf(obj))
                objects.write('\n'.code)
            }
            val raw = ByteArrayOutputStream()
            for (c in offsets) raw.write(c.code)
            raw.write(objects.toByteArray())
            val dict = ctx.dict(
                "Filter" to PdfName.of("FlateDecode"), "Type" to PdfName.of("ObjStm"),
                "N" to PdfNumber(chunk.size.toDouble()), "First" to PdfNumber(offsets.length.toDouble()),
            )
            entries.add(Entry(streamRefs[i], 1, body.size(), 0))
            writeObject(streamRefs[i], PdfRawStream(dict, com.pagepatch.core.edit.deflate(raw.toByteArray())))
        }
        val xrefRef = PdfRef.of(objectNumber++)
        val info = ctx.trailerInfo
        val dict = PdfDict(ctx)
        dict.set("Size", PdfNumber(objectNumber.toDouble()))
        info.root?.let { dict.set("Root", it) }
        info.encrypt?.let { dict.set("Encrypt", it) }
        info.info?.let { dict.set("Info", it) }
        info.id?.let { dict.set("ID", it) }
        dict.set("Filter", PdfName.of("FlateDecode"))
        dict.set("Type", PdfName.of("XRef"))
        val xrefOffset = body.size()
        entries.add(Entry(xrefRef, 1, xrefOffset, 0))
        val widths = intArrayOf(0, 0, 0)
        for (e in entries) {
            widths[0] = maxOf(widths[0], sizeInBytes(e.type))
            widths[1] = maxOf(widths[1], sizeInBytes(e.second))
            widths[2] = maxOf(widths[2], sizeInBytes(e.third))
        }
        val table = ByteArrayOutputStream()
        for (e in entries) for ((v, w) in listOf(e.type to widths[0], e.second to widths[1], e.third to widths[2])) {
            for (b in w - 1 downTo 0) table.write((v ushr (8 * b)) and 0xff)
        }
        val index = ArrayList<Int>()
        var length = 0
        entries.forEachIndexed { i, e ->
            if (i == 0) index.add(e.ref.objectNumber)
            else if (e.ref.objectNumber - entries[i - 1].ref.objectNumber > 1) {
                index.add(length)
                index.add(e.ref.objectNumber)
                length = 0
            }
            length++
        }
        index.add(length)
        val contents = com.pagepatch.core.edit.deflate(table.toByteArray())
        // /Length comes before /W and /Index, as PDFCrossRefStream.updateDict writes them.
        dict.set("Length", PdfNumber(contents.size.toDouble()))
        dict.set("W", ctx.array(*widths.map { PdfNumber(it.toDouble()) }.toTypedArray()))
        dict.set("Index", ctx.array(*index.map { PdfNumber(it.toDouble()) }.toTypedArray()))
        writeObject(xrefRef, PdfRawStream(dict, contents))
        for (c in "startxref\n$xrefOffset\n%%EOF") body.write(c.code)
        return body.toByteArray()
    }
}
