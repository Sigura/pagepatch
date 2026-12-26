package com.pagepatch.core.xfa

import com.pagepatch.core.PdfError

/**
 * pdf.js's XMLParserBase: a tokenizer, not a validating parser. Text comes with its entities resolved, comments,
 * processing instructions and DOCTYPEs are skipped, and `parse` returns false where pdf.js stops with an error code.
 */
internal abstract class XmlTokenizer(private val s: String) {
    open fun onText(text: String) {}
    open fun onCdata(text: String) {}
    open fun onBegin(name: String, attributes: List<Pair<String, String>>, empty: Boolean) {}
    open fun onEnd(name: String) {}

    private fun ws(i: Int) = i < s.length && s[i].let { it == ' ' || it == '\n' || it == '\r' || it == '\t' }

    fun parse(): Boolean {
        var i = 0
        while (i < s.length) {
            var j = i
            if (s[i] == '<') {
                j++
                when (s.getOrNull(j)) {
                    '/' -> {
                        j++
                        val q = s.indexOf('>', j)
                        if (q < 0) return false
                        onEnd(s.substring(j, q))
                        j = q + 1
                    }
                    '?' -> {
                        j++
                        var p = j
                        while (p < s.length && !(s[p] == '?' && s.getOrNull(p + 1) == '>')) p++
                        if (!s.startsWith("?>", p)) return false
                        j = p + 2
                    }
                    '!' -> when {
                        s.startsWith("--", j + 1) -> { val q = s.indexOf("-->", j + 3); if (q < 0) return false; j = q + 3 }
                        s.startsWith("[CDATA[", j + 1) -> { val q = s.indexOf("]]>", j + 8); if (q < 0) return false; onCdata(s.substring(j + 8, q)); j = q + 3 }
                        s.startsWith("DOCTYPE", j + 1) -> {
                            val q2 = s.indexOf('[', j + 8)
                            var q = s.indexOf('>', j + 8)
                            if (q < 0) return false
                            var complex = false
                            if (q2 > 0 && q > q2) { q = s.indexOf("]>", j + 8); if (q < 0) return false; complex = true }
                            j = q + if (complex) 2 else 1
                        }
                        else -> return false
                    }
                    else -> {
                        val (name, attributes, parsed) = content(j) ?: return false
                        val closed = s.startsWith("/>", j + parsed)
                        if (!closed && !s.startsWith(">", j + parsed)) return false
                        onBegin(name, attributes, closed)
                        j += parsed + if (closed) 2 else 1
                    }
                }
            } else {
                while (j < s.length && s[j] != '<') j++
                onText(resolveEntities(s.substring(i, j)))
            }
            i = j
        }
        return true
    }

    /** An element's name and attributes from `start` to its `>` or `/>`, and how many chars that was. */
    private fun content(start: Int): Triple<String, List<Pair<String, String>>, Int>? {
        var pos = start
        while (pos < s.length && !ws(pos) && s[pos] != '>' && s[pos] != '/') pos++
        val name = s.substring(start, pos)
        val attrs = ArrayList<Pair<String, String>>()
        while (ws(pos)) pos++
        while (pos < s.length && s[pos] != '>' && s[pos] != '/' && s[pos] != '?') {
            while (ws(pos)) pos++
            val nameStart = pos
            while (pos < s.length && !ws(pos) && s[pos] != '=') pos++
            val attrName = s.substring(nameStart, pos)
            while (ws(pos)) pos++
            if (s.getOrNull(pos) != '=') return null
            pos++
            while (ws(pos)) pos++
            val quote = s.getOrNull(pos)
            if (quote != '"' && quote != '\'') return null
            val end = s.indexOf(quote, ++pos)
            if (end < 0) return null
            attrs.add(attrName to resolveEntities(s.substring(pos, end)))
            pos = end + 1
            while (ws(pos)) pos++
        }
        return Triple(name, attrs, pos - start)
    }
}

private val XML_ENTITY = Regex("&([^;]+);")

internal fun resolveEntities(s: String): String = XML_ENTITY.replace(s) { m ->
    val e = m.groupValues[1]
    when {
        e.startsWith("#x") -> codePoint(jsParseInt(e.substring(2), 16))
        e.startsWith("#") -> codePoint(jsParseInt(e.substring(1), 10))
        e == "lt" -> "<"
        e == "gt" -> ">"
        e == "amp" -> "&"
        e == "quot" -> "\""
        e == "apos" -> "'"
        else -> m.value
    }
}

/** JS parseInt: leading spaces, a sign and the longest run of digits; null for NaN. */
private fun jsParseInt(s: String, radix: Int): Long? {
    val t = s.trimStart()
    val neg = t.startsWith("-")
    val body = t.removePrefix("-").removePrefix("+").let { if (radix == 16) it.removePrefix("0x").removePrefix("0X") else it }
    val digits = body.takeWhile { Character.digit(it, radix) >= 0 }
    if (digits.isEmpty()) return null
    // Past 8 significant digits it is out of range in either radix; Long.MAX_VALUE stands for that.
    val significant = digits.trimStart('0')
    val n = if (significant.length > 8) Long.MAX_VALUE else significant.ifEmpty { "0" }.toLong(radix)
    return if (neg) -n else n
}

// String.fromCodePoint throws a RangeError on these: pdf.js then fails to save, so the fill stops here too.
private fun codePoint(cp: Long?): String {
    if (cp == null || cp < 0 || cp > 0x10ffff) throw PdfError(PdfError.Code.INVALID_EDIT, "The XFA datasets have an invalid character reference")
    return String(Character.toChars(cp.toInt()))
}

/** pdf.js's encodeToXmlString: the five markup chars as entities, everything outside printable ASCII as `&#x…;`. */
internal fun xmlEscape(str: String): String {
    val out = StringBuilder()
    var start = 0
    var i = 0
    while (i < str.length) {
        val c = str.codePointAt(i)
        if (c in 0x20..0x7e) {
            val entity = when (c) { 0x3c -> "&lt;"; 0x3e -> "&gt;"; 0x26 -> "&amp;"; 0x22 -> "&quot;"; 0x27 -> "&apos;"; else -> null }
            if (entity != null) { out.append(str, start, i).append(entity); start = i + 1 }
        } else {
            out.append(str, start, i).append("&#x").append(Integer.toHexString(c).uppercase()).append(';')
            if (c > 0xd7ff && (c < 0xe000 || c > 0xfffd)) i++
            start = i + 1
        }
        i++
    }
    return if (out.isEmpty()) str else out.append(str, start, str.length).toString()
}
