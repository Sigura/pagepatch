package com.pagepatch.core.content

import com.pagepatch.core.PdfError
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.RoundingMode

sealed class Operand {
    data class Num(val v: Double) : Operand()
    class Str(val v: ByteArray, val hex: Boolean) : Operand()
    data class Name(val v: String) : Operand()
    data class Bool(val v: Boolean) : Operand()
    object Null : Operand()
    data class Arr(val v: List<Operand>) : Operand()
    data class Dict(val v: LinkedHashMap<String, Operand>) : Operand()
}

/** One operator with its operands; `start`/`end` are byte offsets including the operands, end exclusive. */
class ContentOp(
    val op: String,
    val operands: List<Operand>,
    val start: Int,
    val end: Int,
    /** For BI: the raw image data between ID and EI. */
    val inlineData: ByteArray? = null,
)

class ParsedContent(val bytes: ByteArray, val ops: List<ContentOp>)

private val WS = BooleanArray(256).also { for (c in intArrayOf(0, 9, 10, 12, 13, 32)) it[c] = true }
private val DELIM = BooleanArray(256).also { for (c in "()<>[]{}/%") it[c.code] = true }
private fun isWs(c: Int) = c in 0..255 && WS[c]
private fun isRegular(c: Int) = !WS[c] && !DELIM[c]

fun latin1(b: ByteArray, from: Int = 0, to: Int = b.size): String = String(b, from, to - from, Charsets.ISO_8859_1)

/** JavaScript parseInt(s, 16): the longest hex prefix after optional whitespace and sign, null for NaN. */
internal fun jsParseIntHex(s: String): Int? {
    var i = 0
    while (i < s.length && s[i].isWhitespace()) i++
    var neg = false
    if (i < s.length && (s[i] == '+' || s[i] == '-')) { neg = s[i] == '-'; i++ }
    var v = 0
    var any = false
    while (i < s.length) {
        val d = Character.digit(s[i], 16)
        if (d < 0) break
        v = v * 16 + d; any = true; i++
    }
    return if (any) (if (neg) -v else v) else null
}

internal sealed class Token {
    class Op(val v: Operand) : Token()
    class Word(val v: String) : Token()
    object ArrOpen : Token()
    object ArrClose : Token()
    object DictOpen : Token()
    object DictClose : Token()
    object Eof : Token()
}

private val NUMBER = Regex("[+-]?(\\d+\\.?\\d*|\\.\\d+)")
private val MALFORMED_NUMBER = Regex("[+-]?\\d*\\.?\\d*[+-]\\d*")
private val NUMBER_PREFIX = Regex("^[+-]?\\d*\\.?\\d*")

class ContentLexer(val bytes: ByteArray) {
    var pos = 0
    private fun at(i: Int) = if (i < bytes.size) bytes[i].toInt() and 0xff else -1

    fun skipWs() {
        while (pos < bytes.size) {
            val c = at(pos)
            if (WS[c]) pos++
            else if (c == 0x25) {
                while (pos < bytes.size && at(pos) != 0x0a && at(pos) != 0x0d) pos++
            } else break
        }
    }

    private fun next(): Token {
        while (true) {
            skipWs()
            if (pos >= bytes.size) return Token.Eof
            when (at(pos)) {
                0x28 -> return Token.Op(Operand.Str(literalString(), false))
                0x3c -> {
                    if (at(pos + 1) == 0x3c) { pos += 2; return Token.DictOpen }
                    return Token.Op(Operand.Str(hexString(), true))
                }
                0x3e -> {
                    if (at(pos + 1) == 0x3e) { pos += 2; return Token.DictClose }
                    pos++; continue
                }
                0x5b -> { pos++; return Token.ArrOpen }
                0x5d -> { pos++; return Token.ArrClose }
                0x7b, 0x7d -> { pos++; continue }
                0x2f -> return Token.Op(Operand.Name(name()))
                0x29 -> { pos++; continue }
            }
            val start = pos
            while (pos < bytes.size && isRegular(at(pos))) pos++
            val word = latin1(bytes, start, pos)
            if (NUMBER.matches(word)) return Token.Op(Operand.Num(word.toDouble()))
            if (MALFORMED_NUMBER.matches(word) || word == "-" || word == "+" || word == ".") {
                val m = NUMBER_PREFIX.find(word)?.value ?: "0"
                val n = jsNumberOrNaN(m)
                return Token.Op(Operand.Num(if (n.isFinite()) n else 0.0))
            }
            if (word == "true" || word == "false") return Token.Op(Operand.Bool(word == "true"))
            if (word == "null") return Token.Op(Operand.Null)
            return Token.Word(word)
        }
    }

    internal fun token(): Token = next()

    private fun jsNumberOrNaN(s: String): Double {
        if (s.isEmpty()) return 0.0
        return if (NUMBER.matches(s)) s.toDouble() else Double.NaN
    }

    private fun name(): String {
        pos++
        val sb = StringBuilder()
        while (pos < bytes.size && isRegular(at(pos))) {
            val c = at(pos)
            if (c == 0x23 && pos + 2 < bytes.size) {
                val h = jsParseIntHex(latin1(bytes, pos + 1, pos + 3))
                if (h != null) { sb.append((h and 0xff).toChar()); pos += 3; continue }
            }
            sb.append(c.toChar())
            pos++
        }
        return sb.toString()
    }

    private fun literalString(): ByteArray {
        pos++
        val out = ByteArrayOutputStream()
        var depth = 1
        while (pos < bytes.size) {
            val c = at(pos++)
            if (c == 0x5c) {
                if (pos >= bytes.size) { pos++; break }
                when (val n = at(pos++)) {
                    0x6e -> out.write(0x0a)
                    0x72 -> out.write(0x0d)
                    0x74 -> out.write(0x09)
                    0x62 -> out.write(0x08)
                    0x66 -> out.write(0x0c)
                    0x0d -> if (at(pos) == 0x0a) pos++
                    0x0a -> {}
                    else -> if (n in 0x30..0x37) {
                        var v = n - 0x30
                        var i = 0
                        while (i < 2 && at(pos) in 0x30..0x37) { v = v * 8 + (at(pos++) - 0x30); i++ }
                        out.write(v and 0xff)
                    } else out.write(n)
                }
            } else if (c == 0x28) {
                depth++; out.write(c)
            } else if (c == 0x29) {
                if (--depth == 0) break
                out.write(c)
            } else out.write(c)
        }
        return out.toByteArray()
    }

    private fun hexString(): ByteArray {
        pos++
        val digits = ArrayList<Int>()
        while (pos < bytes.size && at(pos) != 0x3e) {
            val c = at(pos++)
            val v = when (c) { in 0x30..0x39 -> c - 0x30; in 0x41..0x46 -> c - 55; in 0x61..0x66 -> c - 87; else -> -1 }
            if (v >= 0) digits.add(v)
        }
        pos++
        if (digits.size % 2 == 1) digits.add(0)
        return ByteArray(digits.size / 2) { ((digits[2 * it] shl 4) or digits[2 * it + 1]).toByte() }
    }
}

/** Parses a content stream into operators, keeping exact byte ranges for lossless rewriting. */
fun parseContent(bytes: ByteArray): ParsedContent {
    val lex = ContentLexer(bytes)
    val ops = ArrayList<ContentOp>()
    var operands = ArrayList<Operand>()
    var opStart = -1
    class Frame(val arr: Boolean, val items: ArrayList<Operand> = ArrayList())
    val stack = ArrayList<Frame>()
    fun push(v: Operand) { if (stack.isNotEmpty()) stack.last().items.add(v) else operands.add(v) }
    while (true) {
        lex.skipWs()
        val tokStart = lex.pos
        val tok = lex.token()
        if (tok === Token.Eof) break
        if (opStart < 0) opStart = tokStart
        when (tok) {
            is Token.Op -> push(tok.v)
            Token.ArrOpen -> stack.add(Frame(true))
            Token.DictOpen -> stack.add(Frame(false))
            Token.ArrClose, Token.DictClose -> {
                if (stack.isNotEmpty()) {
                    val top = stack.removeAt(stack.size - 1)
                    push(if (top.arr) Operand.Arr(top.items) else Operand.Dict(itemsToDict(top.items)))
                }
            }
            is Token.Word -> {
                while (stack.isNotEmpty()) {
                    // An operator inside an unclosed array: the array is malformed. Close everything.
                    val top = stack.removeAt(stack.size - 1)
                    push(if (top.arr) Operand.Arr(top.items) else Operand.Dict(itemsToDict(top.items)))
                }
                if (tok.v == "BI") ops.add(readInlineImage(lex, bytes, opStart))
                else ops.add(ContentOp(tok.v, operands, opStart, lex.pos))
                operands = ArrayList()
                opStart = -1
            }
            Token.Eof -> {}
        }
    }
    return ParsedContent(bytes, ops)
}

private fun itemsToDict(items: List<Operand>): LinkedHashMap<String, Operand> {
    val m = LinkedHashMap<String, Operand>()
    var i = 0
    while (i + 1 < items.size) {
        val k = items[i]
        if (k is Operand.Name) m[k.v] = items[i + 1]
        i += 2
    }
    return m
}

private fun readInlineImage(lex: ContentLexer, bytes: ByteArray, start: Int): ContentOp {
    val dictItems = ArrayList<Operand>()
    while (true) {
        val tok = lex.token()
        if (tok === Token.Eof) throw PdfError(PdfError.Code.INVALID_PDF, "Unterminated inline image")
        if (tok is Token.Word && tok.v == "ID") break
        if (tok is Token.Op) dictItems.add(tok.v)
    }
    val dict = itemsToDict(dictItems)
    lex.pos++
    val dataStart = lex.pos
    fun at(i: Int) = if (i in bytes.indices) bytes[i].toInt() and 0xff else -1
    var p = dataStart
    while (true) {
        p = indexOfEI(bytes, p)
        if (p < 0) throw PdfError(PdfError.Code.INVALID_PDF, "Inline image without EI")
        val after = at(p + 2)
        if ((p == dataStart || isWs(at(p - 1))) && (after == -1 || isWs(after))) break
        p += 2
    }
    var dataEnd = p
    if (dataEnd > dataStart && isWs(at(dataEnd - 1))) dataEnd--
    lex.pos = p + 2
    return ContentOp("BI", listOf(Operand.Dict(dict)), start, lex.pos, bytes.copyOfRange(dataStart, maxOf(dataStart, dataEnd)))
}

private fun indexOfEI(b: ByteArray, from: Int): Int {
    var i = maxOf(from, 0)
    while (i + 1 < b.size) {
        if (b[i] == 0x45.toByte() && b[i + 1] == 0x49.toByte()) return i
        i++
    }
    return -1
}

/** The reference's fmtNum: integers as is, otherwise toFixed(5) without trailing zeros. */
fun fmtNum(n: Double): String {
    if (n == Math.rint(n) && !n.isInfinite()) return com.pagepatch.core.pdf.JsNumber.toJsString(n)
    if (n.isNaN()) return "NaN"
    val s = BigDecimal(n).setScale(5, RoundingMode.HALF_UP).toPlainString().trimEnd('0').trimEnd('.')
    return if (s == "-0") "0" else s
}

private val HEX = "0123456789abcdef"

fun serializeOperand(o: Operand): String = when (o) {
    is Operand.Num -> fmtNum(o.v)
    is Operand.Bool -> o.v.toString()
    Operand.Null -> "null"
    is Operand.Name -> buildString {
        append('/')
        for (c in o.v) {
            val code = c.code
            if (code !in 0x21..0x7e || c in "#()<>[]{}/%") append('#').append(Integer.toHexString(code).padStart(2, '0')) else append(c)
        }
    }
    is Operand.Str -> buildString {
        append('<')
        for (b in o.v) append(HEX[(b.toInt() shr 4) and 0xf]).append(HEX[b.toInt() and 0xf])
        append('>')
    }
    is Operand.Arr -> o.v.joinToString(" ", "[", "]") { serializeOperand(it) }
    is Operand.Dict -> o.v.entries.joinToString(" ", "<<", ">>") { "${serializeOperand(Operand.Name(it.key))} ${serializeOperand(it.value)}" }
}

fun serializeOp(op: String, operands: List<Operand>): String =
    if (operands.isNotEmpty()) operands.joinToString(" ") { serializeOperand(it) } + " " + op else op

class StreamPatch(
    /** Replace op i with this text ("" deletes it). */
    val replace: HashMap<Int, String> = HashMap(),
    /** Insert text after op i (-1 = at start). */
    val insertAfter: HashMap<Int, MutableList<String>> = HashMap(),
    /** Insert text before op i. */
    val insertBefore: HashMap<Int, MutableList<String>> = HashMap(),
)

/** Applies a patch, copying all untouched bytes (including whitespace and comments) verbatim. */
fun applyPatch(content: ParsedContent, patch: StreamPatch, append: List<String> = emptyList()): ByteArray {
    val bytes = content.bytes
    val out = ByteArrayOutputStream(bytes.size + 256)
    fun enc(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
    var cursor = 0
    patch.insertAfter[-1]?.let { enc(it.joinToString("\n") + "\n") }
    content.ops.forEachIndexed { i, op ->
        out.write(bytes, cursor, maxOf(0, op.start - cursor))
        patch.insertBefore[i]?.let { enc(it.joinToString("\n") + "\n") }
        val rep = patch.replace[i]
        if (rep == null) out.write(bytes, op.start, op.end - op.start) else enc(rep)
        patch.insertAfter[i]?.let { enc("\n" + it.joinToString("\n")) }
        cursor = op.end
    }
    if (cursor < bytes.size) out.write(bytes, cursor, bytes.size - cursor)
    if (append.isNotEmpty()) enc("\n" + append.joinToString("\n") + "\n")
    return out.toByteArray()
}
