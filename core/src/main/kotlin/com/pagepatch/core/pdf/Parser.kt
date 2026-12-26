package com.pagepatch.core.pdf

internal object Syntax {
    private val WHITESPACE = BooleanArray(256).also { for (c in intArrayOf(0, 9, 10, 12, 13, 32)) it[c] = true }
    private val DELIMITER = BooleanArray(256).also { for (c in "()<>[]{}/%") it[c.code] = true }

    fun isWhitespace(b: Int) = b in 0..255 && WHITESPACE[b]
    fun isDelimiter(b: Int) = b in 0..255 && DELIMITER[b]
    fun isIrregular(b: Int) = isWhitespace(b) || isDelimiter(b) || b == '#'.code
    fun isDigit(b: Int) = b in '0'.code..'9'.code
    fun isNumeric(b: Int) = isDigit(b) || b == '.'.code || b == '+'.code || b == '-'.code
}

private fun kw(s: String) = IntArray(s.length) { s[it].code }

private object Keywords {
    val header = kw("%PDF-")
    val eof = kw("%%EOF")
    val obj = kw("obj")
    val endobj = kw("endobj")
    val xref = kw("xref")
    val trailer = kw("trailer")
    val startxref = kw("startxref")
    val TRUE = kw("true")
    val FALSE = kw("false")
    val NULL = kw("null")
    val stream = kw("stream")
    val streamEOF1 = kw("stream \r\n")
    val streamEOF2 = kw("stream\r\n")
    val streamEOF3 = kw("stream\r")
    val streamEOF4 = kw("stream\n")
    val endstream = kw("endstream")
    val EOF1endstream = kw("\r\nendstream")
    val EOF2endstream = kw("\rendstream")
    val EOF3endstream = kw("\nendstream")
}

/** pdf-lib's ByteStream: `peek` past the end gives -1 (undefined in JS). */
class ByteStream(private val bytes: ByteArray, private val start: Int = 0, end: Int = bytes.size) {
    private var idx = start
    private val length = end

    fun moveTo(offset: Int) { idx = start + offset }
    fun next(): Int = if (idx < length) bytes[idx++].toInt() and 0xff else { idx++; -1 }
    fun peek(): Int = if (idx < length) bytes[idx].toInt() and 0xff else -1
    fun peekAhead(steps: Int): Int = (idx + steps).let { if (it < length) bytes[it].toInt() and 0xff else -1 }
    fun done() = idx >= length
    fun offset() = idx - start
    fun slice(from: Int, to: Int): ByteArray = bytes.copyOfRange(start + from, minOf(start + to, length).coerceAtLeast(start + from))
    fun assertNext(expected: Int): Int {
        if (peek() != expected) throw PdfLibError("Expected next byte to be $expected but it was actually ${peek()} at ${offset()}")
        return next()
    }
}

/** pdf-lib's PDFObjectParser (BaseParser included). */
private const val MAX_NESTING = 500

open class ObjectParser(protected val bytes: ByteStream, protected val context: PdfContext) {

    protected fun parseRawInt(): Int {
        val sb = StringBuilder()
        while (!bytes.done()) {
            val b = bytes.peek()
            if (!Syntax.isDigit(b)) break
            sb.append(bytes.next().toChar())
        }
        val v = JsNumber.number(sb.toString())
        if (sb.isEmpty() || v == null || v.isInfinite()) throw PdfLibError("Failed to parse number at ${bytes.offset()}: \"$sb\"")
        return v.toInt()
    }

    protected fun parseRawNumber(): Double {
        val sb = StringBuilder()
        while (!bytes.done()) {
            val b = bytes.peek()
            if (!Syntax.isNumeric(b)) break
            sb.append(bytes.next().toChar())
            if (b == '.'.code) break
        }
        while (!bytes.done()) {
            val b = bytes.peek()
            if (!Syntax.isDigit(b)) break
            sb.append(bytes.next().toChar())
        }
        val v = JsNumber.number(sb.toString())
        if (sb.isEmpty() || v == null || v.isInfinite()) throw PdfLibError("Failed to parse number at ${bytes.offset()}: \"$sb\"")
        return v
    }

    protected fun skipWhitespace() {
        while (!bytes.done() && Syntax.isWhitespace(bytes.peek())) bytes.next()
    }

    private fun skipComment(): Boolean {
        if (bytes.peek() != '%'.code) return false
        while (!bytes.done()) {
            val b = bytes.peek()
            if (b == 10 || b == 13) return true
            bytes.next()
        }
        return true
    }

    protected fun skipWhitespaceAndComments() {
        skipWhitespace()
        while (skipComment()) skipWhitespace()
    }

    protected fun matchKeyword(keyword: IntArray): Boolean {
        val initial = bytes.offset()
        for (k in keyword) {
            if (bytes.done() || bytes.next() != k) {
                bytes.moveTo(initial)
                return false
            }
        }
        return true
    }

    private var depth = 0

    // Arrays and dictionaries nest through recursion: a crafted file would run the stack out before the end of input.
    fun parseObject(): PdfObject {
        if (depth >= MAX_NESTING) throw PdfLibError("Objects nest more than $MAX_NESTING deep at ${bytes.offset()}")
        depth++
        try {
            return parseObjectHere()
        } finally {
            depth--
        }
    }

    private fun parseObjectHere(): PdfObject {
        skipWhitespaceAndComments()
        if (matchKeyword(Keywords.TRUE)) return PdfBool.TRUE
        if (matchKeyword(Keywords.FALSE)) return PdfBool.FALSE
        if (matchKeyword(Keywords.NULL)) return PdfNull
        val b = bytes.peek()
        if (b == '<'.code && bytes.peekAhead(1) == '<'.code) return parseDictOrStream()
        if (b == '<'.code) return parseHexString()
        if (b == '('.code) return parseString()
        if (b == '/'.code) return parseName()
        if (b == '['.code) return parseArray()
        if (Syntax.isNumeric(b)) return parseNumberOrRef()
        throw PdfLibError("Failed to parse PDF object starting with the following byte: $b at ${bytes.offset()}")
    }

    private fun parseNumberOrRef(): PdfObject {
        val first = parseRawNumber()
        skipWhitespaceAndComments()
        val lookahead = bytes.offset()
        if (Syntax.isDigit(bytes.peek())) {
            val second = parseRawNumber()
            skipWhitespaceAndComments()
            if (bytes.peek() == 'R'.code) {
                bytes.assertNext('R'.code)
                return PdfRef.of(first.toInt(), second.toInt())
            }
        }
        bytes.moveTo(lookahead)
        return PdfNumber(first)
    }

    private fun parseHexString(): PdfHexString {
        val sb = StringBuilder()
        bytes.assertNext('<'.code)
        while (!bytes.done() && bytes.peek() != '>'.code) sb.append(bytes.next().toChar())
        bytes.assertNext('>'.code)
        return PdfHexString(sb.toString())
    }

    private fun parseString(): PdfString {
        var nesting = 0
        var escaped = false
        val sb = StringBuilder()
        while (!bytes.done()) {
            val b = bytes.next()
            sb.append(b.toChar())
            if (!escaped) {
                if (b == '('.code) nesting++
                if (b == ')'.code) nesting--
            }
            if (b == '\\'.code) escaped = !escaped else if (escaped) escaped = false
            if (nesting == 0) return PdfString(sb.substring(1, sb.length - 1))
        }
        throw PdfLibError("Failed to parse PDF literal string due to unbalanced parenthesis at ${bytes.offset()}")
    }

    protected fun parseName(): PdfName {
        bytes.assertNext('/'.code)
        val sb = StringBuilder()
        while (!bytes.done()) {
            val b = bytes.peek()
            if (Syntax.isWhitespace(b) || Syntax.isDelimiter(b)) break
            sb.append(b.toChar())
            bytes.next()
        }
        return PdfName.of(sb.toString())
    }

    private fun parseArray(): PdfArray {
        bytes.assertNext('['.code)
        skipWhitespaceAndComments()
        val arr = PdfArray(context)
        while (bytes.peek() != ']'.code) {
            arr.push(parseObject())
            skipWhitespaceAndComments()
        }
        bytes.assertNext(']'.code)
        return arr
    }

    protected fun parseDict(): PdfDict {
        bytes.assertNext('<'.code)
        bytes.assertNext('<'.code)
        skipWhitespaceAndComments()
        val map = LinkedHashMap<PdfName, PdfObject>()
        while (!bytes.done() && bytes.peek() != '>'.code && bytes.peekAhead(1) != '>'.code) {
            val key = parseName()
            val value = parseObject()
            map[key] = value
            skipWhitespaceAndComments()
        }
        skipWhitespaceAndComments()
        bytes.assertNext('>'.code)
        bytes.assertNext('>'.code)
        return when (map[PdfName.of("Type")]) {
            PdfName.of("Catalog") -> PdfCatalog(context, map)
            PdfName.of("Pages") -> PdfPageTree(context, map)
            PdfName.of("Page") -> PdfPageLeaf(context, map)
            else -> PdfDict(context, map)
        }
    }

    private fun parseDictOrStream(): PdfObject {
        val startPos = bytes.offset()
        val dict = parseDict()
        skipWhitespaceAndComments()
        if (!matchKeyword(Keywords.streamEOF1) && !matchKeyword(Keywords.streamEOF2) && !matchKeyword(Keywords.streamEOF3) &&
            !matchKeyword(Keywords.streamEOF4) && !matchKeyword(Keywords.stream)
        ) return dict
        val start = bytes.offset()
        var end: Int
        val length = dict.get("Length")
        if (length is PdfNumber) {
            end = start + length.value.toInt()
            bytes.moveTo(end)
            skipWhitespaceAndComments()
            if (!matchKeyword(Keywords.endstream)) {
                bytes.moveTo(start)
                end = findEndOfStreamFallback(startPos)
            }
        } else {
            end = findEndOfStreamFallback(startPos)
        }
        return PdfRawStream(dict, bytes.slice(start, end))
    }

    private fun findEndOfStreamFallback(startPos: Int): Int {
        var nesting = 1
        var end = bytes.offset()
        while (!bytes.done()) {
            end = bytes.offset()
            if (matchKeyword(Keywords.stream)) nesting++
            else if (matchKeyword(Keywords.EOF1endstream) || matchKeyword(Keywords.EOF2endstream) ||
                matchKeyword(Keywords.EOF3endstream) || matchKeyword(Keywords.endstream)
            ) nesting--
            else bytes.next()
            if (nesting == 0) break
        }
        if (nesting != 0) throw PdfLibError("Failed to parse PDF stream starting at $startPos")
        return end
    }
}

/**
 * pdf-lib's PDFParser: reads the file front to back and assigns every indirect object it meets, so a later
 * copy replaces an earlier one. The xref tables are skipped; xref streams only update the trailer.
 * `objectStream` decodes an object stream before it is parsed (the encrypted load passes a decrypting one).
 */
class PdfParser(
    data: ByteArray,
    private val objectStream: (PdfRawStream, PdfRef) -> ByteArray? = { raw, _ -> Filters.decode(raw) },
) : ObjectParser(ByteStream(data), PdfContext()) {

    fun parseDocument(): PdfContext {
        context.header = parseHeader()
        var prev = -1
        while (!bytes.done()) {
            parseDocumentSection()
            val off = bytes.offset()
            if (off == prev) throw PdfLibError("Parser stalled at $off")
            prev = off
        }
        maybeRecoverRoot()
        context.indirectObjects.remove(PdfRef.of(0))
        return context
    }

    private fun maybeRecoverRoot() {
        fun valid(o: PdfObject?) = o is PdfDict && o.lookup("Type") === PdfName.of("Catalog")
        if (!valid(context.lookup(context.trailerInfo.root))) {
            for ((ref, obj) in context.enumerateIndirectObjects()) if (valid(obj)) context.trailerInfo.root = ref
        }
    }

    private fun parseHeader(): String {
        while (!bytes.done()) {
            if (matchKeyword(Keywords.header)) {
                val major = parseRawInt()
                bytes.assertNext('.'.code)
                val minor = parseRawInt()
                skipBinaryHeaderComment()
                return "%PDF-$major.$minor"
            }
            bytes.next()
        }
        throw PdfLibError("No PDF header found")
    }

    private fun parseIndirectObjectHeader(): PdfRef {
        skipWhitespaceAndComments()
        val num = parseRawInt()
        skipWhitespaceAndComments()
        val gen = parseRawInt()
        skipWhitespaceAndComments()
        if (!matchKeyword(Keywords.obj)) throw PdfLibError("Expected keyword 'obj' at ${bytes.offset()}")
        return PdfRef.of(num, gen)
    }

    private fun matchIndirectObjectHeader(): Boolean {
        val initial = bytes.offset()
        return try {
            parseIndirectObjectHeader()
            true
        } catch (e: Exception) {
            bytes.moveTo(initial)
            false
        }
    }

    private fun parseIndirectObject() {
        val ref = parseIndirectObjectHeader()
        skipWhitespaceAndComments()
        val obj = parseObject()
        skipWhitespaceAndComments()
        matchKeyword(Keywords.endobj)
        if (obj is PdfRawStream && obj.dict.lookup("Type") === PdfName.of("ObjStm")) {
            parseObjectStream(obj, ref)
        } else if (obj is PdfRawStream && obj.dict.lookup("Type") === PdfName.of("XRef")) {
            parseXRefStreamTrailer(obj)
        } else {
            context.assign(ref, obj)
        }
    }

    private fun parseObjectStream(raw: PdfRawStream, ref: PdfRef) {
        // Like PDFObjectStreamParser: decode first, then read /First and /N; a skipping hook checks neither.
        val data = objectStream(raw, ref) ?: return
        val first = (raw.dict.lookup("First") as? PdfNumber ?: throw PdfLibError("Object stream has no /First")).value.toInt()
        val n = (raw.dict.lookup("N") as? PdfNumber ?: throw PdfLibError("Object stream has no /N")).value.toInt()
        val p = ObjectStreamParser(data, context)
        p.parseInto(first, n)
    }

    private fun parseXRefStreamTrailer(raw: PdfRawStream) {
        // pdf-lib also decodes the entries, but only to throw them away; it reads the stream's trailer keys.
        val d = raw.dict
        Filters.decode(raw)
        if (d.lookup("Size") !is PdfNumber) throw PdfLibError("XRef stream has no /Size")
        if (d.lookup("W") !is PdfArray) throw PdfLibError("XRef stream has no /W")
        context.trailerInfo = TrailerInfo(root = d.get("Root"), encrypt = d.get("Encrypt"), info = d.get("Info"), id = d.get("ID"))
    }

    private fun tryToParseInvalidIndirectObject() {
        val startPos = bytes.offset()
        val ref = parseIndirectObjectHeader()
        skipWhitespaceAndComments()
        val start = bytes.offset()
        var failed = true
        while (!bytes.done()) {
            if (matchKeyword(Keywords.endobj)) failed = false
            if (!failed) break
            bytes.next()
        }
        if (failed) throw PdfLibError("Failed to parse invalid PDF object at $startPos")
        val end = bytes.offset() - Keywords.endobj.size
        context.assign(ref, PdfInvalidObject(bytes.slice(start, end)))
    }

    private fun parseIndirectObjects() {
        skipWhitespaceAndComments()
        while (!bytes.done() && Syntax.isDigit(bytes.peek())) {
            val initial = bytes.offset()
            try {
                parseIndirectObject()
            } catch (e: Exception) {
                bytes.moveTo(initial)
                tryToParseInvalidIndirectObject()
            }
            skipWhitespaceAndComments()
            skipJibberish()
        }
    }

    private fun maybeParseCrossRefSection() {
        skipWhitespaceAndComments()
        if (!matchKeyword(Keywords.xref)) return
        skipWhitespaceAndComments()
        while (!bytes.done() && Syntax.isDigit(bytes.peek())) {
            parseRawInt()
            skipWhitespaceAndComments()
            parseRawInt()
            skipWhitespaceAndComments()
            val b = bytes.peek()
            if (b == 'n'.code || b == 'f'.code) bytes.next()
            skipWhitespaceAndComments()
        }
    }

    private fun maybeParseTrailerDict() {
        skipWhitespaceAndComments()
        if (!matchKeyword(Keywords.trailer)) return
        skipWhitespaceAndComments()
        val dict = parseDict()
        val t = context.trailerInfo
        context.trailerInfo = TrailerInfo(
            root = dict.get("Root") ?: t.root,
            encrypt = dict.get("Encrypt") ?: t.encrypt,
            info = dict.get("Info") ?: t.info,
            id = dict.get("ID") ?: t.id,
        )
    }

    private fun maybeParseTrailer() {
        skipWhitespaceAndComments()
        if (!matchKeyword(Keywords.startxref)) return
        skipWhitespaceAndComments()
        parseRawInt()
        skipWhitespace()
        matchKeyword(Keywords.eof)
        skipWhitespaceAndComments()
        matchKeyword(Keywords.eof)
        skipWhitespaceAndComments()
    }

    private fun parseDocumentSection() {
        parseIndirectObjects()
        maybeParseCrossRefSection()
        maybeParseTrailerDict()
        maybeParseTrailer()
        skipJibberish()
    }

    private fun skipJibberish() {
        skipWhitespaceAndComments()
        while (!bytes.done()) {
            val initial = bytes.offset()
            val b = bytes.peek()
            if (b in 0x20..0x7e) {
                if (matchKeyword(Keywords.xref) || matchKeyword(Keywords.trailer) || matchKeyword(Keywords.startxref) ||
                    matchIndirectObjectHeader()
                ) {
                    bytes.moveTo(initial)
                    break
                }
            }
            bytes.next()
        }
    }

    private fun skipBinaryHeaderComment() {
        skipWhitespaceAndComments()
        try {
            val initial = bytes.offset()
            parseIndirectObjectHeader()
            bytes.moveTo(initial)
        } catch (e: Exception) {
            bytes.next()
            skipWhitespaceAndComments()
        }
    }
}

/** pdf-lib's PDFObjectStreamParser: members get generation 0. */
class ObjectStreamParser(data: ByteArray, context: PdfContext) : ObjectParser(ByteStream(data), context) {
    fun parseInto(first: Int, count: Int) {
        val entries = ArrayList<Pair<Int, Int>>()
        repeat(count) {
            skipWhitespaceAndComments()
            val num = parseRawInt()
            skipWhitespaceAndComments()
            val off = parseRawInt()
            entries.add(num to off)
        }
        for ((num, off) in entries) {
            bytes.moveTo(first + off)
            context.assign(PdfRef.of(num, 0), parseObject())
        }
    }

    companion object {
        /** Parses one object from bytes (content of an object stream member, a dict, an array). */
        fun parseOne(data: ByteArray, context: PdfContext): PdfObject = ObjectStreamParser(data, context).parseObject()
    }
}
