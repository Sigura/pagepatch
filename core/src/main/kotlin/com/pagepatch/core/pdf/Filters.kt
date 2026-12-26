package com.pagepatch.core.pdf

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** pdf-lib's decodePDFRawStream: Flate, LZW, ASCII85, ASCIIHex and RunLength, no predictors; other filters throw. */
object Filters {
    fun decode(raw: PdfRawStream): ByteArray {
        var data = raw.contents
        val filter = raw.dict.lookup("Filter")
        val parms = raw.dict.lookup("DecodeParms")
        when (filter) {
            null -> {}
            is PdfName -> data = decodeOne(data, filter, parms as? PdfDict)
            is PdfArray -> for (i in 0 until filter.size()) {
                val name = filter.lookup(i) as? PdfName ?: throw PdfLibError("Filter array holds a non-name")
                val p = (parms as? PdfArray)?.let { if (i < it.size()) it.lookup(i) as? PdfDict else null }
                data = decodeOne(data, name, p)
            }
            else -> throw PdfLibError("Expected Filter to be a name or an array")
        }
        return data
    }

    private fun decodeOne(data: ByteArray, name: PdfName, parms: PdfDict?): ByteArray = when (name.value) {
        "FlateDecode" -> inflate(data)
        "LZWDecode" -> lzw(data, (parms?.lookup("EarlyChange") as? PdfNumber)?.value?.toInt() ?: 1)
        "ASCII85Decode" -> ascii85(data)
        "ASCIIHexDecode" -> asciiHex(data)
        "RunLengthDecode" -> runLength(data)
        else -> throw UnsupportedFilter(name.value)
    }

    class UnsupportedFilter(val filter: String) : RuntimeException("Unsupported encoding: $filter")

    fun inflate(data: ByteArray): ByteArray {
        if (data.size < 2) throw PdfLibError("Invalid header in flate stream")
        val cmf = data[0].toInt() and 0xff
        val flg = data[1].toInt() and 0xff
        if (cmf and 0x0f != 8) throw PdfLibError("Unknown compression method in flate stream")
        if (((cmf shl 8) + flg) % 31 != 0) throw PdfLibError("Bad FCHECK in flate stream")
        if (flg and 0x20 != 0) throw PdfLibError("FDICT bit set in flate stream")
        val inf = Inflater(true)
        inf.setInput(data, 2, data.size - 2)
        val out = ByteArrayOutputStream(maxOf(64, data.size * 4))
        val buf = ByteArray(64 * 1024)
        try {
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                out.write(buf, 0, n)
            }
        } catch (e: DataFormatException) {
            throw PdfLibError("Bad encoding in flate stream: ${e.message}")
        } finally {
            inf.end()
        }
        return out.toByteArray()
    }

    private fun isSpace(c: Int) = c == 0x20 || c == 0x09 || c == 0x0d || c == 0x0a

    fun ascii85(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        var pos = 0
        fun get(): Int = if (pos < data.size) data[pos++].toInt() and 0xff else -1
        val input = IntArray(5)
        while (true) {
            var c = get()
            while (isSpace(c)) c = get()
            if (c == -1 || c == 0x7e) break
            if (c == 0x7a) { repeat(4) { out.write(0) }; continue }
            input[0] = c
            var i = 1
            while (i < 5) {
                c = get()
                while (isSpace(c)) c = get()
                input[i] = c
                if (c == -1 || c == 0x7e) break
                i++
            }
            val count = i - 1
            var eof = false
            if (i < 5) {
                while (i < 5) { input[i] = 0x21 + 84; i++ }
                eof = true
            }
            var t = 0
            for (k in 0 until 5) t = t * 85 + (input[k] - 0x21)
            val block = IntArray(4)
            for (k in 3 downTo 0) { block[k] = t and 0xff; t = t shr 8 }
            for (k in 0 until count) out.write(block[k])
            if (eof) break
        }
        return out.toByteArray()
    }

    fun asciiHex(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size / 2 + 1)
        var first = -1
        var eof = false
        for (b in data) {
            val ch = b.toInt() and 0xff
            val digit = when {
                ch in 0x30..0x39 -> ch and 0x0f
                ch in 0x41..0x46 || ch in 0x61..0x66 -> (ch and 0x0f) + 9
                ch == 0x3e -> { eof = true; break }
                else -> continue
            }
            if (first < 0) first = digit else { out.write((first shl 4) or digit); first = -1 }
        }
        if (first >= 0 && eof) out.write(first shl 4)
        return out.toByteArray()
    }

    fun runLength(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size * 2)
        var pos = 0
        while (pos + 1 < data.size + 0) {
            val n0 = data[pos].toInt() and 0xff
            if (n0 == 128) break
            val b1 = data[pos + 1].toInt() and 0xff
            pos += 2
            if (n0 < 128) {
                out.write(b1)
                val take = minOf(n0, data.size - pos)
                out.write(data, pos, take)
                pos += take
            } else {
                repeat(257 - n0) { out.write(b1) }
            }
        }
        return out.toByteArray()
    }

    fun lzw(data: ByteArray, earlyChange: Int): ByteArray {
        val out = ByteArrayOutputStream(data.size * 3)
        val values = IntArray(4096)
        val lengths = IntArray(4096)
        val prevCodes = IntArray(4096)
        val seq = IntArray(4096)
        for (i in 0 until 256) { values[i] = i; lengths[i] = 1 }
        var nextCode = 258
        var codeLength = 9
        var prevCode = 0
        var seqLen = 0
        var pos = 0
        var cached = 0L
        var bits = 0
        fun readBits(n: Int): Int? {
            while (bits < n) {
                if (pos >= data.size) return null
                cached = ((cached shl 8) or (data[pos++].toLong() and 0xff)) and 0xffffffffL
                bits += 8
            }
            bits -= n
            return ((cached ushr bits) and ((1L shl n) - 1)).toInt()
        }
        var eof = false
        var step = 0
        while (true) {
            // pdf-lib decodes in blocks of 512 codes and checks for the end only between blocks; past the end of
            // the data every remaining code of the block reads as 0.
            if (eof && step % 512 == 0) break
            step++
            val code = readBits(codeLength)
            if (code == null) eof = true
            val hasPrev = seqLen > 0
            if (code == null || code < 256) {
                seq[0] = code ?: 0
                seqLen = 1
            } else if (code >= 258) {
                if (code < nextCode) {
                    seqLen = if (code < 4096) lengths[code] else 0
                    var q: Int = code
                    for (j in seqLen - 1 downTo 0) { seq[j] = values[q]; q = prevCodes[q] }
                } else {
                    seq[seqLen++] = seq[0]
                }
            } else if (code == 256) {
                codeLength = 9
                nextCode = 258
                seqLen = 0
                continue
            } else {
                break
            }
            if (hasPrev) {
                // Typed arrays in pdf-lib drop writes past 4096 while nextCode keeps counting.
                if (nextCode < 4096) {
                    prevCodes[nextCode] = prevCode
                    lengths[nextCode] = (lengths[prevCode] + 1) and 0xffff
                    values[nextCode] = seq[0]
                }
                nextCode++
                val t = nextCode + earlyChange
                codeLength = if (t and (t - 1) != 0) codeLength else minOf((Math.log(t.toDouble()) / 0.6931471805599453 + 1).toInt(), 12)
            }
            prevCode = code ?: 0
            for (j in 0 until seqLen) out.write(seq[j])
        }
        return out.toByteArray()
    }
}
