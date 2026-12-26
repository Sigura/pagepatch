package com.pagepatch.core

import com.pagepatch.core.fonts.JS_S
import com.pagepatch.core.model.jsTrim

private val PART = Regex("^(\\d+)?[$JS_S]*(-)?[$JS_S]*(\\d+)?$")

/**
 * Port of ranges.ts. Parses a 1-based page range spec ("1-3,5,8-", "-2", "5-3") into 0-based indices, in the order
 * given. Duplicates are kept (a range may intentionally repeat pages).
 */
fun parsePageRanges(spec: String?, pageCount: Int): List<Int> {
    if (spec == null || jsTrim(spec) == "" || jsTrim(spec) == "*") return List(pageCount) { it }
    val out = ArrayList<Int>()
    for (raw in spec.split(',')) {
        val part = jsTrim(raw)
        if (part == "") throw PdfError(PdfError.Code.INVALID_RANGE, "Empty element in page range \"$spec\"")
        val m = PART.find(part)
        if (m == null || (m.groups[1] == null && m.groups[3] == null)) throw PdfError(PdfError.Code.INVALID_RANGE, "Invalid page range element \"$part\"")
        val isRange = m.groups[2] != null
        if (!isRange && m.groups[3] != null) throw PdfError(PdfError.Code.INVALID_RANGE, "Invalid page range element \"$part\"")
        val start = m.groups[1]?.value?.toDouble() ?: 1.0
        val end = if (isRange) m.groups[3]?.value?.toDouble() ?: pageCount.toDouble() else start
        for (n in listOf(start, end)) {
            if (n < 1 || n > pageCount) {
                throw PdfError(PdfError.Code.INVALID_RANGE, "Page ${com.pagepatch.core.pdf.JsNumber.toJsString(n)} out of bounds in \"$part\" (document has $pageCount pages)")
            }
        }
        val step = if (end >= start) 1 else -1
        var p = start.toInt()
        while (if (step > 0) p <= end else p >= end) { out.add(p - 1); p += step }
    }
    return out
}
