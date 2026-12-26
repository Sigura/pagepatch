package com.pagepatch.core.pdf

/**
 * The PDF object model, mirroring pdf-lib 1.17.1 (the reference engine's object layer): names and refs
 * are interned, strings keep their raw (still escaped) text, dicts keep insertion order.
 */
sealed class PdfObject

object PdfNull : PdfObject() {
    override fun toString() = "null"
}

class PdfBool private constructor(val value: Boolean) : PdfObject() {
    override fun toString() = value.toString()

    companion object {
        val TRUE = PdfBool(true)
        val FALSE = PdfBool(false)
    }
}

class PdfNumber(val value: Double) : PdfObject() {
    override fun toString() = JsNumber.pdfString(value)
    override fun equals(other: Any?) = other is PdfNumber && other.value == value
    override fun hashCode() = value.hashCode()
}

class PdfName private constructor(val value: String) : PdfObject() {
    val encoded: String by lazy {
        buildString {
            append('/')
            for (c in value) {
                val code = c.code
                if (code in 0x21..0x7e && !Syntax.isIrregular(code)) append(c)
                else append('#').append(Integer.toHexString(code).uppercase())
            }
        }
    }

    /** pdf-lib's decodeText: the decoded name as Latin-1 characters. */
    fun decodeText(): String = value

    override fun toString() = encoded

    companion object {
        private val pool = HashMap<String, PdfName>()
        private val HEX = Regex("#([0-9ABCDEF]{2})")

        /** Takes the name as written (without the slash); #XX escapes with upper-case hex are decoded, as pdf-lib does. */
        fun of(name: String): PdfName {
            val decoded = if (name.indexOf('#') < 0) name else HEX.replace(name) { it.groupValues[1].toInt(16).toChar().toString() }
            synchronized(pool) { return pool.getOrPut(decoded) { PdfName(decoded) } }
        }
    }
}

/** Literal string; `raw` is the text between the parentheses, escapes not yet resolved. */
class PdfString(val raw: String) : PdfObject() {
    fun asBytes(): ByteArray {
        val out = java.io.ByteArrayOutputStream(raw.length)
        var octal = ""
        var escaped = false
        val s = raw
        var i = 0
        while (i < s.length) {
            val c = s[i]
            val b = c.code
            val next = if (i + 1 < s.length) s[i + 1] else '\u0000'
            if (!escaped) {
                if (c == '\\') escaped = true else out.write(b)
            } else {
                when {
                    c == '\n' || c == '\r' -> escaped = false
                    c == 'n' -> { out.write(10); escaped = false }
                    c == 'r' -> { out.write(13); escaped = false }
                    c == 't' -> { out.write(9); escaped = false }
                    c == 'b' -> { out.write(8); escaped = false }
                    c == 'f' -> { out.write(12); escaped = false }
                    c == '(' || c == ')' -> { out.write(b); escaped = false }
                    c == '\b' -> { out.write('\\'.code); escaped = false }
                    c in '0'..'7' -> {
                        octal += c
                        if (octal.length == 3 || next !in '0'..'7') {
                            out.write(octal.toInt(8) and 0xff)
                            octal = ""
                            escaped = false
                        }
                    }
                    else -> { out.write(b); escaped = false }
                }
            }
            i++
        }
        return out.toByteArray()
    }

    fun decodeText(): String = TextCodec.decodePdfText(asBytes())
    override fun toString() = "($raw)"
}

/** Hex string; `raw` is the text between the angle brackets as written, whitespace included. */
class PdfHexString(val raw: String) : PdfObject() {
    fun asBytes(): ByteArray {
        val hex = if (raw.length % 2 == 1) raw + "0" else raw
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) out[i] = JsNumber.parseIntHex(hex.substring(2 * i, 2 * i + 2)).toByte()
        return out
    }

    fun decodeText(): String = TextCodec.decodePdfText(asBytes())
    override fun toString() = "<$raw>"

    companion object {
        fun ofBytes(bytes: ByteArray): PdfHexString {
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) sb.append(HEX_DIGITS[(b.toInt() shr 4) and 0xf]).append(HEX_DIGITS[b.toInt() and 0xf])
            return PdfHexString(sb.toString())
        }

        /** pdf-lib's fromText: UTF-16BE with a byte order mark, 4 upper-case hex digits per code unit. */
        fun fromText(value: String): PdfHexString {
            val sb = StringBuilder("FEFF")
            for (ch in value) sb.append(Integer.toHexString(ch.code).padStart(4, '0').uppercase())
            return PdfHexString(sb.toString())
        }

        private const val HEX_DIGITS = "0123456789ABCDEF"
    }
}

class PdfRef private constructor(val objectNumber: Int, val generationNumber: Int) : PdfObject() {
    val tag = "$objectNumber $generationNumber R"
    override fun toString() = tag

    companion object {
        private val pool = HashMap<Long, PdfRef>()
        fun of(objectNumber: Int, generationNumber: Int = 0): PdfRef {
            val key = (objectNumber.toLong() shl 32) or (generationNumber.toLong() and 0xffffffffL)
            synchronized(pool) { return pool.getOrPut(key) { PdfRef(objectNumber, generationNumber) } }
        }
    }
}

class PdfArray(val context: PdfContext, val items: MutableList<PdfObject> = ArrayList()) : PdfObject() {
    fun size() = items.size
    fun get(i: Int): PdfObject = items[i]
    fun lookup(i: Int): PdfObject? = context.lookup(items[i])
    fun push(o: PdfObject) { items.add(o) }
    fun set(i: Int, o: PdfObject) { items[i] = o }
    fun insert(i: Int, o: PdfObject) { items.add(i, o) }
    fun remove(i: Int) { items.removeAt(i) }
    fun clone(ctx: PdfContext = context) = PdfArray(ctx, ArrayList(items))

    /** pdf-lib's asRectangle: [llx lly urx ury] as x, y, width, height. */
    fun asRectangle(): DoubleArray {
        if (items.size != 4) throw PdfLibError("PDFArrayIsNotRectangleError: expected 4 entries, got ${items.size}")
        val n = DoubleArray(4) { (lookup(it) as? PdfNumber ?: throw PdfLibError("expected a number in rectangle")).value }
        return doubleArrayOf(n[0], n[1], n[2] - n[0], n[3] - n[1])
    }
}

/** A dictionary. `get` returns the stored value (PdfNull as null); `lookup` also resolves one reference, as pdf-lib does. */
open class PdfDict(val context: PdfContext, val map: LinkedHashMap<PdfName, PdfObject> = LinkedHashMap()) : PdfObject() {
    fun get(key: PdfName): PdfObject? = map[key].takeUnless { it === PdfNull }
    fun get(key: String) = get(PdfName.of(key))
    fun lookup(key: PdfName): PdfObject? = context.lookup(get(key)).takeUnless { it === PdfNull }
    fun lookup(key: String) = lookup(PdfName.of(key))
    fun set(key: PdfName, value: PdfObject) { map[key] = value }
    fun set(key: String, value: PdfObject) = set(PdfName.of(key), value)
    fun delete(key: PdfName) = map.remove(key) != null

    /** pdf-lib's `uniqueKey`: "<tag>-<10 digits>" from the context's seeded generator, until no key of this dict has it. */
    fun uniqueKey(tag: String): PdfName {
        var key = PdfName.of(context.addRandomSuffix(tag, 10))
        while (map.containsKey(key)) key = PdfName.of(context.addRandomSuffix(tag, 10))
        return key
    }
    fun has(key: PdfName) = map[key].let { it != null && it !== PdfNull }
    fun entries(): List<Pair<PdfName, PdfObject>> = map.entries.map { it.key to it.value }
    fun keys(): List<PdfName> = map.keys.toList()

    /** pdf-lib's shallow clone: the same values (references stay references), keys in their order. */
    open fun clone(ctx: PdfContext = context): PdfDict = PdfDict(ctx, LinkedHashMap(map))
}

class PdfCatalog(context: PdfContext, map: LinkedHashMap<PdfName, PdfObject>) : PdfDict(context, map) {
    fun pages(): PdfPageTree = lookup("Pages") as? PdfPageTree ?: throw PdfLibError("Catalog has no page tree")
}

class PdfPageTree(context: PdfContext, map: LinkedHashMap<PdfName, PdfObject>) : PdfDict(context, map) {
    fun parent(): PdfPageTree? = lookup("Parent") as? PdfPageTree
    fun kids(): PdfArray = lookup("Kids") as? PdfArray ?: throw PdfLibError("Page tree node has no Kids array")

    fun traverse(visitor: (PdfObject?, PdfRef) -> Unit) {
        val kids = kids()
        for (i in 0 until kids.size()) {
            val kidRef = kids.get(i) as? PdfRef ?: throw PdfLibError("Page tree kid is not a reference")
            val kid = context.lookup(kidRef)
            if (kid is PdfPageTree) kid.traverse(visitor)
            visitor(kid, kidRef)
        }
    }

    fun ascend(visitor: (PdfDict) -> Unit) {
        visitor(this)
        parent()?.ascend(visitor)
    }

    /** pdf-lib's insertLeafNode: the tree node the leaf went into, or null when it is this one. */
    fun insertLeafNode(leafRef: PdfRef, targetIndex: Int): PdfRef? {
        val kids = kids()
        val count = (lookup("Count") as PdfNumber).value.toInt()
        if (targetIndex > count) throw PdfLibError("Invalid targetIndex specified: targetIndex=$targetIndex must be less than Count=$count")
        var remaining = targetIndex
        for (idx in 0 until kids.size()) {
            if (remaining == 0) {
                insertLeafKid(idx, leafRef)
                return null
            }
            val kidRef = kids.get(idx) as PdfRef
            when (val kid = context.lookup(kidRef)) {
                is PdfPageTree -> {
                    val n = (kid.lookup("Count") as PdfNumber).value.toInt()
                    if (n > remaining) return kid.insertLeafNode(leafRef, remaining) ?: kidRef
                    remaining -= n
                }
                is PdfPageLeaf -> remaining -= 1
                else -> {}
            }
        }
        if (remaining == 0) {
            insertLeafKid(kids.size(), leafRef)
            return null
        }
        throw PdfLibError("Failed to insertLeafNode at targetIndex=$targetIndex due to corrupt page tree")
    }

    private fun insertLeafKid(kidIdx: Int, leafRef: PdfRef) {
        val kids = kids()
        ascend { node -> node.set("Count", PdfNumber((node.lookup("Count") as PdfNumber).value + 1)) }
        kids.insert(kidIdx, leafRef)
    }
}

class PdfPageLeaf(context: PdfContext, map: LinkedHashMap<PdfName, PdfObject>) : PdfDict(context, map) {
    fun parent(): PdfPageTree? = lookup("Parent") as? PdfPageTree

    fun contents(): PdfObject? = lookup("Contents")

    fun inheritable(name: String): PdfObject? {
        val key = PdfName.of(name)
        var attribute: PdfObject? = null
        ascend { node -> if (attribute == null) attribute = node.get(key) }
        return attribute
    }

    fun ascend(visitor: (PdfDict) -> Unit) {
        visitor(this)
        parent()?.ascend(visitor)
    }

    fun resources(): PdfDict? = context.lookup(inheritable("Resources")) as? PdfDict
    fun mediaBox(): PdfArray = context.lookup(inheritable("MediaBox")) as? PdfArray ?: throw PdfLibError("Page has no MediaBox")
    fun cropBox(): PdfArray? = context.lookup(inheritable("CropBox")) as? PdfArray
    fun rotate(): PdfNumber? = context.lookup(inheritable("Rotate")) as? PdfNumber

    override fun clone(ctx: PdfContext): PdfPageLeaf = PdfPageLeaf(ctx, LinkedHashMap(map)).also { it.autoNormalizeCTM = autoNormalizeCTM }

    /** pdf-lib wraps the existing content of a parsed page in q … Q before adding its own; a page it creates is left as is. */
    var autoNormalizeCTM = true
    private var normalized = false
    /** PDFPage's `contentStream`: the stream new operators of this page go to, created on first use. */
    internal var contentStream: PdfContentStream? = null

    fun annots(): PdfArray? = lookup("Annots") as? PdfArray

    /**
     * pdf-lib's `normalize`: /Contents becomes an array, and /Resources with its /Font, /XObject and /ExtGState and
     * /Annots become direct entries of the leaf (an inherited or indirect one is put in by value, as pdf-lib does).
     */
    fun normalize() {
        if (normalized) return
        val contentsRef = get("Contents")
        if (context.lookup(contentsRef) is PdfStream) set("Contents", context.array(contentsRef!!))
        if (autoNormalizeCTM) {
            val push = context.pushGraphicsStateContentStream()
            val pop = context.popGraphicsStateContentStream()
            (lookup("Contents") as? PdfArray)?.let { it.insert(0, push); it.push(pop) }
        }
        val resources = context.lookup(inheritable("Resources")) as? PdfDict ?: PdfDict(context)
        set("Resources", resources)
        for (k in listOf("Font", "XObject", "ExtGState")) resources.set(k, resources.lookup(k) as? PdfDict ?: PdfDict(context))
        set("Annots", annots() ?: PdfArray(context))
        normalized = true
    }

    fun addContentStream(ref: PdfRef) {
        normalize()
        val contents = lookup("Contents") as? PdfArray ?: PdfArray(context)
        set("Contents", contents)
        contents.push(ref)
    }

    /** `newXObject`: `ref` under a fresh "<tag>-<10 digits>" name of the page's /XObject dict. */
    fun newXObject(tag: String, ref: PdfRef): PdfName {
        normalize()
        val xObjects = lookup("Resources")!!.let { (it as PdfDict).lookup("XObject") as PdfDict }
        return xObjects.uniqueKey(tag).also { xObjects.set(it, ref) }
    }

    fun removeAnnot(ref: PdfRef) {
        normalize()
        val annots = annots()!!
        val i = annots.items.indexOf(ref)
        if (i >= 0) annots.remove(i)
    }
}

abstract class PdfStream(val dict: PdfDict) : PdfObject()

/** A stream as stored in the file: `contents` are the still-encoded bytes. */
class PdfRawStream(dict: PdfDict, val contents: ByteArray) : PdfStream(dict) {
    fun clone(ctx: PdfContext = dict.context) = PdfRawStream(dict.clone(ctx), contents.copyOf())
}

/** pdf-lib's `PDFContentStream`: operators that are deflated when the stream is written, so more can be pushed until then. */
class PdfContentStream(dict: PdfDict, val operators: MutableList<String> = ArrayList()) : PdfStream(dict) {
    init {
        dict.set("Filter", PdfName.of("FlateDecode"))
    }

    fun encoded(): ByteArray = com.pagepatch.core.edit.deflate(operators.joinToString("") { it + "\n" }.toByteArray(Charsets.ISO_8859_1))
}

/** Bytes pdf-lib could not parse as an object; kept so the writer can copy them. */
class PdfInvalidObject(val data: ByteArray) : PdfObject()

/** Errors pdf-lib throws while parsing or looking up; pdf-core turns them into PdfError. */
class PdfLibError(message: String) : RuntimeException(message)

data class TrailerInfo(
    var root: PdfObject? = null,
    var encrypt: PdfObject? = null,
    var info: PdfObject? = null,
    var id: PdfObject? = null,
)

class PdfContext {
    val indirectObjects = LinkedHashMap<PdfRef, PdfObject>()
    var trailerInfo = TrailerInfo()
    var largestObjectNumber = 0
    var header: String = "%PDF-1.7"

    fun assign(ref: PdfRef, obj: PdfObject) {
        indirectObjects[ref] = obj
        if (ref.objectNumber > largestObjectNumber) largestObjectNumber = ref.objectNumber
    }

    fun delete(ref: PdfRef) = indirectObjects.remove(ref) != null

    fun nextRef(): PdfRef {
        largestObjectNumber += 1
        return PdfRef.of(largestObjectNumber)
    }

    fun register(obj: PdfObject): PdfRef = nextRef().also { assign(it, obj) }

    fun lookup(o: PdfObject?): PdfObject? = if (o is PdfRef) indirectObjects[o] else o

    fun enumerateIndirectObjects(): List<Pair<PdfRef, PdfObject>> =
        indirectObjects.entries.sortedBy { it.key.objectNumber }.map { it.key to it.value }

    fun dict(vararg entries: Pair<String, PdfObject>): PdfDict {
        val d = PdfDict(this)
        for ((k, v) in entries) d.set(k, v)
        return d
    }

    fun array(vararg items: PdfObject) = PdfArray(this, items.toMutableList())

    // pdf-lib's SimpleRNG, seeded with 1 for every context. V8's Math.sin is fdlibm's, as StrictMath.sin is.
    private var seed = 1.0
    private var pushRef: PdfRef? = null
    private var popRef: PdfRef? = null

    fun addRandomSuffix(prefix: String, suffixLength: Int = 4): String {
        val x = StrictMath.sin(seed++) * 10000
        val r = x - Math.floor(x)
        return "$prefix-${Math.floor(r * Math.pow(10.0, suffixLength.toDouble())).toLong()}"
    }

    /** The shared one-operator streams `q` and `Q` that wrap a parsed page's content (registered once per context). */
    fun pushGraphicsStateContentStream(): PdfRef = pushRef ?: register(PdfContentStream(PdfDict(this), mutableListOf("q"))).also { pushRef = it }
    fun popGraphicsStateContentStream(): PdfRef = popRef ?: register(PdfContentStream(PdfDict(this), mutableListOf("Q"))).also { popRef = it }
}
