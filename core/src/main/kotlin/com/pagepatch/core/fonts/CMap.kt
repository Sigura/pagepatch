package com.pagepatch.core.fonts

import com.pagepatch.core.content.ContentLexer
import com.pagepatch.core.content.Operand
import com.pagepatch.core.content.Token

class CodespaceRange(val bytes: Int, val low: Double, val high: Double)
class CidRange(val bytes: Int, val low: Double, val high: Double, val cid: Double)
class CodeLen(val code: Int, val len: Int)

/**
 * Port of fonts/cmap.ts. Codes and CIDs are JavaScript numbers: maps are keyed by Double so a code read from
 * a string (exact, up to 2^53) and one built with 32-bit shifts compare as they do in the reference.
 */
class CMap {
    var codespace: MutableList<CodespaceRange> = ArrayList()
    /** code → Unicode string (ToUnicode) */
    val toUnicode = LinkedHashMap<Double, String>()
    /** code → CID (encoding CMaps) */
    val toCid = HashMap<Double, Double>()
    val cidRanges = ArrayList<CidRange>()
    var name = ""
    var vertical = false
    var identity = false

    /** Splits a byte string into codes using the codespace ranges (1-byte fallback for unmatched bytes). */
    fun split(bytes: ByteArray): List<CodeLen> {
        val out = ArrayList<CodeLen>()
        val ranges = if (codespace.isNotEmpty()) codespace else listOf(CodespaceRange(1, 0.0, 255.0))
        val maxLen = ranges.maxOf { it.bytes }
        var i = 0
        while (i < bytes.size) {
            var matched = false
            var code = 0
            var len = 1
            while (len <= maxLen && i + len <= bytes.size) {
                code = (code shl 8) or (bytes[i + len - 1].toInt() and 0xff)
                val c = code.toDouble()
                if (ranges.any { it.bytes == len && c >= it.low && c <= it.high }) {
                    out.add(CodeLen(code, len))
                    i += len
                    matched = true
                    break
                }
                len++
            }
            if (!matched) {
                val l = minOf(ranges[0].bytes, bytes.size - i)
                var c = 0
                for (k in 0 until l) c = (c shl 8) or (bytes[i + k].toInt() and 0xff)
                out.add(CodeLen(c, l))
                i += l
            }
        }
        return out
    }

    fun codeLength(code: Int): Int {
        val c = code.toDouble()
        for (r in codespace) if (c >= r.low && c <= r.high && (r.bytes > 1 || code <= 0xff)) return r.bytes
        return codespace.firstOrNull()?.bytes ?: 1
    }

    fun cid(code: Int): Double {
        val c = code.toDouble()
        if (identity) return c
        toCid[c]?.let { return it }
        for (r in cidRanges) if (c >= r.low && c <= r.high) return r.cid + (c - r.low)
        return 0.0
    }

    companion object {
        fun identity(vertical: Boolean): CMap = CMap().apply {
            codespace = mutableListOf(CodespaceRange(2, 0.0, 65535.0))
            identity = true
            this.vertical = vertical
            name = if (vertical) "Identity-V" else "Identity-H"
        }
    }
}

private fun strToInt(o: Operand?): Double = when (o) {
    is Operand.Num -> o.v
    is Operand.Str -> o.v.fold(0.0) { a, b -> a * 256 + (b.toInt() and 0xff) }
    else -> 0.0
}

private fun utf16be(b: ByteArray): String {
    val sb = StringBuilder()
    var i = 0
    while (i + 1 < b.size) {
        sb.append((((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)).toChar())
        i += 2
    }
    if (b.size % 2 == 1) sb.append((b[b.size - 1].toInt() and 0xff).toChar())
    return sb.toString()
}

private fun incrementLast(s: String, by: Int): String {
    if (s.isEmpty()) return s
    val last = s[s.length - 1].code + by
    return s.substring(0, s.length - 1) + (last and 0xffff).toChar()
}

/** Parses a CMap program (ToUnicode or an embedded encoding CMap). */
fun parseCMap(bytes: ByteArray): CMap {
    val cmap = CMap()
    val lex = ContentLexer(bytes)
    var operands = ArrayList<Operand>()
    var arrayStack = ArrayList<ArrayList<Operand>>()
    var mode: String? = null
    var pendingName: String? = null
    while (true) {
        val tok = lex.token()
        if (tok === Token.Eof) break
        if (tok === Token.ArrOpen) { arrayStack.add(ArrayList()); continue }
        if (tok === Token.ArrClose) {
            if (arrayStack.isNotEmpty()) {
                val arr = arrayStack.removeAt(arrayStack.size - 1)
                (arrayStack.lastOrNull() ?: operands).add(Operand.Arr(arr))
            }
            continue
        }
        if (tok is Token.Op) {
            val v = tok.v
            if (v is Operand.Name && v.v == "CMapName") pendingName = "CMapName"
            else if (pendingName == "CMapName" && v is Operand.Name) { cmap.name = v.v; pendingName = null }
            else if (v is Operand.Name && v.v == "WMode") pendingName = "WMode"
            else if (pendingName == "WMode" && v is Operand.Num) { cmap.vertical = v.v == 1.0; pendingName = null }
            (arrayStack.lastOrNull() ?: operands).add(v)
            continue
        }
        if (tok !is Token.Word) continue
        val op = tok.v
        if (op.startsWith("begin")) {
            mode = op.substring(5)
            operands = ArrayList()
            arrayStack = ArrayList()
            continue
        }
        if (op.startsWith("end") && mode != null) {
            applyBlock(cmap, mode, operands)
            mode = null
            operands = ArrayList()
            continue
        }
        if (op == "usecmap") {
            val last = operands.lastOrNull()
            if (last is Operand.Name && last.v.startsWith("Identity")) {
                val id = CMap.identity(last.v.endsWith("V"))
                cmap.codespace.addAll(id.codespace)
                cmap.identity = cmap.toCid.isEmpty() && cmap.cidRanges.isEmpty()
            }
        }
        if (mode == null) operands = ArrayList()
    }
    return cmap
}

private fun applyBlock(cmap: CMap, mode: String, ops: List<Operand>) {
    when (mode) {
        "codespacerange" -> {
            var i = 0
            while (i + 1 < ops.size) {
                val lo = ops[i]; val hi = ops[i + 1]
                if (lo is Operand.Str && hi is Operand.Str) cmap.codespace.add(CodespaceRange(lo.v.size, strToInt(lo), strToInt(hi)))
                i += 2
            }
        }
        "bfchar" -> {
            var i = 0
            while (i + 1 < ops.size) {
                val dst = ops[i + 1]
                val u = when (dst) { is Operand.Str -> utf16be(dst.v); is Operand.Name -> dst.v; else -> "" }
                cmap.toUnicode[strToInt(ops[i])] = u
                i += 2
            }
        }
        "bfrange" -> {
            var i = 0
            while (i + 2 < ops.size) {
                val lo = strToInt(ops[i]); val hi = strToInt(ops[i + 1]); val dst = ops[i + 2]
                i += 3
                if (hi - lo > 0xffff) continue
                if (dst is Operand.Arr) {
                    dst.v.forEachIndexed { k, d -> if (d is Operand.Str && lo + k <= hi) cmap.toUnicode[lo + k] = utf16be(d.v) }
                } else if (dst is Operand.Str) {
                    val base = utf16be(dst.v)
                    var c = lo
                    while (c <= hi) { cmap.toUnicode[c] = incrementLast(base, (c - lo).toInt()); c += 1.0 }
                }
            }
        }
        "cidchar" -> {
            var i = 0
            while (i + 1 < ops.size) { cmap.toCid[strToInt(ops[i])] = strToInt(ops[i + 1]); i += 2 }
        }
        "cidrange" -> {
            var i = 0
            while (i + 2 < ops.size) {
                val lo = ops[i]
                cmap.cidRanges.add(CidRange(if (lo is Operand.Str) lo.v.size else 1, strToInt(lo), strToInt(ops[i + 1]), strToInt(ops[i + 2])))
                i += 3
            }
        }
    }
}

/** Serializes a ToUnicode CMap (used when we embed fonts or extend encodings). */
fun buildToUnicodeCMap(entries: Map<Int, String>, codeBytes: Int): String {
    fun hex(n: Int) = Integer.toHexString(n).uppercase().padStart(codeBytes * 2, '0')
    fun uhex(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            if (cp <= 0xffff) sb.append(Integer.toHexString(cp).uppercase().padStart(4, '0'))
            else {
                val v = cp - 0x10000
                sb.append((Integer.toHexString(0xd800 + (v shr 10)) + Integer.toHexString(0xdc00 + (v and 0x3ff))).uppercase())
            }
            i += Character.charCount(cp)
        }
        return sb.toString()
    }
    val lines = ArrayList<String>()
    val all = entries.entries.sortedBy { it.key }
    for (start in all.indices step 100) {
        val chunk = all.subList(start, minOf(all.size, start + 100))
        lines.add("${chunk.size} beginbfchar")
        for ((c, u) in chunk) lines.add("<${hex(c)}> <${uhex(u)}>")
        lines.add("endbfchar")
    }
    return (listOf(
        "/CIDInit /ProcSet findresource begin", "12 dict begin", "begincmap",
        "/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def", "/CMapName /Adobe-Identity-UCS def",
        "/CMapType 2 def", "1 begincodespacerange", if (codeBytes == 1) "<00> <FF>" else "<0000> <FFFF>", "endcodespacerange",
    ) + lines + listOf("endcmap", "CMapName currentdict /CMap defineresource pop", "end", "end")).joinToString("\n")
}
