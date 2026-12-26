package com.pagepatch.core.pdf

/** pdf-lib's text decoding of PDF strings: UTF-16 with a byte order mark, otherwise PDFDocEncoding. */
object TextCodec {
    private val PDF_DOC = IntArray(256) { it }.also {
        val diff = mapOf(
            0x16 to 0x17, 0x18 to 0x02D8, 0x19 to 0x02C7, 0x1a to 0x02C6, 0x1b to 0x02D9, 0x1c to 0x02DD, 0x1d to 0x02DB,
            0x1e to 0x02DA, 0x1f to 0x02DC, 0x7f to 0xFFFD, 0x80 to 0x2022, 0x81 to 0x2020, 0x82 to 0x2021, 0x83 to 0x2026,
            0x84 to 0x2014, 0x85 to 0x2013, 0x86 to 0x0192, 0x87 to 0x2044, 0x88 to 0x2039, 0x89 to 0x203A, 0x8a to 0x2212,
            0x8b to 0x2030, 0x8c to 0x201E, 0x8d to 0x201C, 0x8e to 0x201D, 0x8f to 0x2018, 0x90 to 0x2019, 0x91 to 0x201A,
            0x92 to 0x2122, 0x93 to 0xFB01, 0x94 to 0xFB02, 0x95 to 0x0141, 0x96 to 0x0152, 0x97 to 0x0160, 0x98 to 0x0178,
            0x99 to 0x017D, 0x9a to 0x0131, 0x9b to 0x0142, 0x9c to 0x0153, 0x9d to 0x0161, 0x9e to 0x017E, 0x9f to 0xFFFD,
            0xa0 to 0x20AC, 0xad to 0xFFFD,
        )
        for ((k, v) in diff) it[k] = v
    }

    fun hasUtf16Bom(b: ByteArray) = b.size >= 2 &&
        ((b[0] == 0xfe.toByte() && b[1] == 0xff.toByte()) || (b[0] == 0xff.toByte() && b[1] == 0xfe.toByte()))

    fun decodePdfText(bytes: ByteArray): String = if (hasUtf16Bom(bytes)) utf16Decode(bytes) else pdfDocDecode(bytes)

    fun pdfDocDecode(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size)
        for (b in bytes) sb.appendCodePoint(PDF_DOC[b.toInt() and 0xff])
        return sb.toString()
    }

    /** pdf-lib's utf16Decode, including how it handles broken surrogates. */
    fun utf16Decode(input: ByteArray): String {
        if (input.size <= 1) return "\uFFFD"
        val little = input[0] == 0xff.toByte() && input[1] == 0xfe.toByte()
        fun at(i: Int) = input[i].toInt() and 0xff
        fun value(i: Int) = if (little) (at(i + 1) shl 8) or at(i) else (at(i) shl 8) or at(i + 1)
        var idx = 2
        val sb = StringBuilder()
        while (input.size - idx >= 2) {
            val first = value(idx); idx += 2
            when {
                first in 0xd800..0xdbff -> {
                    if (input.size - idx < 2) sb.append('\uFFFD')
                    else {
                        val second = value(idx); idx += 2
                        if (second in 0xdc00..0xdfff) sb.append(first.toChar()).append(second.toChar()) else sb.append('\uFFFD')
                    }
                }
                first in 0xdc00..0xdfff -> { idx += 2; sb.append('\uFFFD') }
                else -> sb.append(first.toChar())
            }
        }
        if (idx < input.size) sb.append('\uFFFD')
        return sb.toString()
    }
}
