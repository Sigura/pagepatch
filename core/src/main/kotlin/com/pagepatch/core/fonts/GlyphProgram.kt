package com.pagepatch.core.fonts

class GlyphBox(val x0: Double, val y0: Double, val x1: Double, val y1: Double)

/**
 * Uniform view of an embedded font program (port of fonts/program.ts). Paths, boxes and advances are in
 * glyph space (1/1000 em), like PDF widths.
 */
interface GlyphProgram {
    val kind: String
    val numGlyphs: Int
    /** Built-in encoding (code → gid) of Type1 and name-keyed CFF programs. */
    val builtinEncoding: Map<Int, Int>?
    fun gidForName(name: String): Int?
    fun gidForUnicode(ch: String): Int?
    /** CID → gid for CID-keyed CFF (charset); identity otherwise. */
    fun gidForCid(cid: Int): Int?
    fun nameOf(gid: Int): String?
    fun hasOutline(gid: Int): Boolean
    fun path(gid: Int): List<PathCmd>
    fun advance(gid: Int): Double
    fun bbox(gid: Int): GlyphBox?
}

fun pathBox(path: List<PathCmd>): GlyphBox? {
    var box: GlyphBox? = null
    for (c in path) {
        var i = 0
        while (i + 1 < c.p.size) {
            val x = c.p[i]; val y = c.p[i + 1]
            box = box?.let { GlyphBox(minOf(it.x0, x), minOf(it.y0, y), maxOf(it.x1, x), maxOf(it.y1, y)) } ?: GlyphBox(x, y, x, y)
            i += 2
        }
    }
    return box
}

internal fun namesFor(ch: String): List<String> {
    val cp = ch.codePointAt(0)
    val hex = Integer.toHexString(cp).uppercase().padStart(4, '0')
    val agl = Encodings.UNICODE_TO_NAME[ch]
    return listOfNotNull(agl?.takeIf { it.isNotEmpty() }, "uni$hex", "u$hex")
}

abstract class BaseProgram : GlyphProgram {
    private val boxes = HashMap<Int, GlyphBox?>()
    override fun bbox(gid: Int): GlyphBox? = if (boxes.containsKey(gid)) boxes[gid] else pathBox(path(gid)).also { boxes[gid] = it }
    override fun hasOutline(gid: Int) = path(gid).isNotEmpty()
}

class Type1GlyphProgram(private val t1: Type1Program) : BaseProgram() {
    override val kind = "Type1"
    private val gids = HashMap<String, Int>()
    private val order: List<String> = listOf(".notdef") + t1.charStrings.keys.filter { it != ".notdef" }
    override val builtinEncoding: Map<Int, Int>
    private val k = t1.fontMatrix[0] * 1000

    init {
        order.forEachIndexed { i, n -> gids[n] = i }
        val enc = LinkedHashMap<Int, Int>()
        t1.encoding.forEachIndexed { code, n -> val g = n?.let { gids[it] }; if (g != null) enc[code] = g }
        builtinEncoding = enc
    }

    override val numGlyphs get() = order.size
    override fun nameOf(gid: Int) = order.getOrNull(gid)
    override fun gidForName(name: String) = if (t1.charStrings.containsKey(name)) gids[name] else null
    override fun gidForUnicode(ch: String): Int? {
        for (n in namesFor(ch)) gidForName(n)?.let { return it }
        return null
    }
    override fun gidForCid(cid: Int) = if (cid < order.size) cid else null
    override fun path(gid: Int): List<PathCmd> {
        val name = order.getOrNull(gid)
        if (name == null || gid == 0) return emptyList()
        val g = t1.glyph(name) ?: return emptyList()
        return g.path.map { c -> PathCmd(c.op, DoubleArray(c.p.size) { c.p[it] * k }) }
    }
    override fun advance(gid: Int): Double {
        val name = order.getOrNull(gid) ?: return 0.0
        return (t1.glyph(name)?.width ?: 0.0) * k
    }
}

/** Bare CFF, which the reference wraps in an OpenType font for fontkit; fontkit's unitsPerEm comes from the font matrix. */
class CffGlyphProgram(bytes: ByteArray, info: CffInfo) : BaseProgram() {
    override val kind = "CFF"
    override val numGlyphs = info.numGlyphs
    private val cidCharset: IntArray? = if (info.isCid) info.charset else null
    private val cffNames = CffNames(bytes)
    override val builtinEncoding: Map<Int, Int>? = if (info.isCid) null else info.encoding
    private var names: HashMap<String, Int>? = null
    private val charstrings = CffCharstrings(bytes)
    private val k = 1000.0 / maxOf(16.0, minOf(16384.0, Math.round(1 / (info.fontMatrix[0].takeIf { it != 0.0 && !it.isNaN() } ?: 0.001)).toDouble()))
    private val paths = HashMap<Int, List<PathCmd>>()

    override fun nameOf(gid: Int): String? {
        if (gid < 0 || gid >= numGlyphs || cidCharset != null) return null
        return cffNames.nameOf(gid)?.takeIf { it.isNotEmpty() }
    }
    override fun gidForName(name: String): Int? {
        val m = names ?: HashMap<String, Int>().also { m ->
            for (g in 0 until numGlyphs) { val n = nameOf(g); if (n != null && !m.containsKey(n)) m[n] = g }
            names = m
        }
        return m[name]
    }
    override fun gidForUnicode(ch: String): Int? {
        for (n in namesFor(ch)) gidForName(n)?.let { return it }
        return null
    }
    override fun gidForCid(cid: Int): Int? {
        val cs = cidCharset ?: return if (cid < numGlyphs) cid else null
        val g = cs.indexOf(cid)
        return if (g < 0) null else g
    }
    override fun path(gid: Int): List<PathCmd> {
        if (gid <= 0 || gid >= numGlyphs) return emptyList()
        return paths.getOrPut(gid) { convertFontkitPath(charstrings.path(gid), k) }
    }
    // The wrapped CFF has no hmtx; approximate the advance with equal side bearings.
    override fun advance(gid: Int): Double = bbox(gid)?.let { it.x1 + maxOf(0.0, it.x0) } ?: 0.0
}

/** Converts fontkit path commands (quadratic or cubic) to M/L/C/Z scaled by `k`. */
fun convertFontkitPath(commands: List<Pair<String, DoubleArray>>, k: Double): List<PathCmd> {
    val out = ArrayList<PathCmd>()
    var cx = 0.0
    var cy = 0.0
    for ((command, args) in commands) {
        val a = DoubleArray(args.size) { args[it] * k }
        when (command) {
            "moveTo", "lineTo" -> {
                out.add(PathCmd(if (command == "moveTo") 'M' else 'L', a))
                cx = a[0]; cy = a[1]
            }
            "quadraticCurveTo" -> {
                val (qx, qy, x, y) = a
                out.add(PathCmd('C', doubleArrayOf(cx + (2.0 / 3) * (qx - cx), cy + (2.0 / 3) * (qy - cy), x + (2.0 / 3) * (qx - x), y + (2.0 / 3) * (qy - y), x, y)))
                cx = x; cy = y
            }
            "bezierCurveTo" -> {
                out.add(PathCmd('C', a))
                cx = a[4]; cy = a[5]
            }
            "closePath" -> out.add(PathCmd('Z', DoubleArray(0)))
        }
    }
    return out
}

/** The reference's FontkitProgram over an sfnt program: TrueType outlines, or OpenType's `CFF ` (CFF2 is not ported). */
class SfntGlyphProgram(override val kind: String, private val font: SfntFont) : BaseProgram() {
    override val builtinEncoding: Map<Int, Int>? = null
    override val numGlyphs: Int get() = font.numGlyphs
    private val k = 1000.0 / font.unitsPerEm
    private val hasCmap = font.has("cmap")
    private var names: HashMap<String, Int>? = null
    private val paths = HashMap<Int, List<PathCmd>>()
    private val cff: CffCharstrings? by lazy { if (font.has("glyf")) null else font.tableBytes("CFF ")?.let { CffCharstrings(it) } }

    override fun nameOf(gid: Int): String? {
        if (gid < 0 || gid >= numGlyphs) return null
        return font.glyphName(gid)?.takeIf { it.isNotEmpty() }
    }
    override fun gidForName(name: String): Int? {
        val m = names ?: HashMap<String, Int>().also { m ->
            for (g in 0 until numGlyphs) { val n = nameOf(g); if (n != null && !m.containsKey(n)) m[n] = g }
            names = m
        }
        return m[name]
    }
    override fun gidForUnicode(ch: String): Int? {
        if (hasCmap) {
            val g = font.glyphForCodePoint(ch.codePointAt(0))
            if (g > 0) return g
        }
        for (n in namesFor(ch)) gidForName(n)?.let { return it }
        return null
    }
    override fun gidForCid(cid: Int): Int? = if (cid < numGlyphs) cid else null
    override fun path(gid: Int): List<PathCmd> {
        if (gid <= 0 || gid >= numGlyphs) return emptyList()
        return paths.getOrPut(gid) {
            val c = cff
            when {
                font.has("glyf") -> convertFontkitPath(font.path(gid), k)
                c != null -> convertFontkitPath(c.path(gid), k)
                font.has("CFF2") -> throw UnsupportedOperationException("CFF2 outlines are not ported yet")
                else -> emptyList()
            }
        }
    }
    override fun advance(gid: Int): Double = font.advanceWidth(gid) * k
}

/** Loads an embedded program; throws with a readable message when it can't be parsed. */
fun loadGlyphProgram(kind: String, bytes: ByteArray, length1: Int?): GlyphProgram {
    if (kind == "Type1") return Type1GlyphProgram(parseType1(bytes, length1 ?: 0))
    if (kind == "CFF") {
        val info = readCff(bytes)
        val prog = CffGlyphProgram(bytes, info)
        if (info.standardEncoding) {
            Encodings.standard.forEachIndexed { code, name -> val g = name?.let { prog.gidForName(it) }; if (g != null) info.encoding[code] = g }
        }
        return prog
    }
    return SfntGlyphProgram(kind, SfntFont(bytes))
}
