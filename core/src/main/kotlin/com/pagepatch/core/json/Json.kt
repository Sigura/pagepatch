package com.pagepatch.core.json

import com.pagepatch.core.pdf.JsNumber

/** A JSON value; numbers are doubles and objects keep their key order, as in JavaScript. */
sealed class Json {
    object Null : Json()
    data class Bool(val value: Boolean) : Json()
    data class Num(val value: Double) : Json()
    data class Str(val value: String) : Json()
    data class Arr(val items: List<Json>) : Json()
    data class Obj(val fields: LinkedHashMap<String, Json>) : Json()

    val obj: Map<String, Json> get() = (this as Obj).fields
    val arr: List<Json> get() = (this as Arr).items
    val num: Double get() = (this as Num).value
    val str: String get() = (this as Str).value
    val bool: Boolean get() = (this as Bool).value

    /** JSON.stringify without spacing. */
    fun stringify(): String = StringBuilder().also { write(it) }.toString()

    private fun write(sb: StringBuilder) {
        when (this) {
            Null -> sb.append("null")
            is Bool -> sb.append(value)
            is Num -> sb.append(if (value.isNaN() || value.isInfinite()) "null" else JsNumber.toJsString(value))
            is Str -> quote(value, sb)
            is Arr -> { sb.append('['); items.forEachIndexed { i, v -> if (i > 0) sb.append(','); v.write(sb) }; sb.append(']') }
            is Obj -> {
                sb.append('{')
                var first = true
                for ((k, v) in fields) {
                    if (!first) sb.append(',')
                    first = false
                    quote(k, sb); sb.append(':'); v.write(sb)
                }
                sb.append('}')
            }
        }
    }

    companion object {
        fun parse(text: String): Json = Parser(text).run { val v = value(); ws(); require(i == s.length) { "trailing data at $i" }; v }

        fun obj(vararg fields: Pair<String, Json?>): Obj =
            Obj(LinkedHashMap<String, Json>().also { m -> for ((k, v) in fields) if (v != null) m[k] = v })

        fun quote(s: String, sb: StringBuilder) {
            sb.append('"')
            for (c in s) when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c == '\b' -> sb.append("\\b")
                c == '\u000c' -> sb.append("\\f")
                c < ' ' || c.isSurrogate() && !validSurrogateAt(s, s.indexOf(c)) -> sb.append(String.format("\\u%04x", c.code))
                else -> sb.append(c)
            }
            sb.append('"')
        }

        private fun validSurrogateAt(s: String, i: Int): Boolean {
            val c = s[i]
            return if (c.isHighSurrogate()) i + 1 < s.length && s[i + 1].isLowSurrogate() else i > 0 && s[i - 1].isHighSurrogate()
        }
    }

    private class Parser(val s: String) {
        var i = 0
        // Text cut short is a parse error, as other bad input is.
        fun cur(): Char { require(i < s.length) { "unexpected end" }; return s[i] }
        fun take(): Char = cur().also { i++ }
        fun ws() { while (i < s.length && s[i] in " \t\r\n") i++ }
        fun value(): Json {
            ws()
            require(i < s.length) { "unexpected end" }
            return when (val c = s[i]) {
                '{' -> {
                    i++
                    val m = LinkedHashMap<String, Json>()
                    ws()
                    if (cur() == '}') { i++; return Obj(m) }
                    while (true) {
                        ws(); val k = string(); ws(); expect(':'); m[k] = value(); ws()
                        if (cur() == ',') { i++; continue }
                        expect('}'); return Obj(m)
                    }
                    @Suppress("UNREACHABLE_CODE") Null
                }
                '[' -> {
                    i++
                    val l = ArrayList<Json>()
                    ws()
                    if (cur() == ']') { i++; return Arr(l) }
                    while (true) {
                        l.add(value()); ws()
                        if (cur() == ',') { i++; continue }
                        expect(']'); return Arr(l)
                    }
                    @Suppress("UNREACHABLE_CODE") Null
                }
                '"' -> Str(string())
                't' -> { lit("true"); Bool(true) }
                'f' -> { lit("false"); Bool(false) }
                'n' -> { lit("null"); Null }
                else -> {
                    require(c == '-' || c.isDigit()) { "unexpected '$c' at $i" }
                    val start = i
                    while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
                    Num(s.substring(start, i).toDouble())
                }
            }
        }
        fun expect(c: Char) { require(i < s.length && s[i] == c) { "expected '$c' at $i" }; i++ }
        fun lit(w: String) { require(s.startsWith(w, i)) { "expected $w at $i" }; i += w.length }
        fun string(): String {
            expect('"')
            val sb = StringBuilder()
            while (true) {
                val c = take()
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> when (val e = take()) {
                        'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b')
                        'f' -> sb.append('\u000c'); 'u' -> { require(i + 4 <= s.length) { "unexpected end" }; sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> sb.append(e)
                    }
                    else -> sb.append(c)
                }
            }
        }
    }
}
