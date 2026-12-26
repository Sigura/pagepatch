package com.pagepatch.core.viewer

import com.pagepatch.core.pdf.JsNumber
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNull
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfString
import com.pagepatch.core.pdf.resolve
import java.net.IDN
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** A resolved explicit destination: the page, the view name (XYZ, Fit, FitH, ...) and its arguments. */
class Destination(val pageIndex: Int, val view: String, val args: List<Double?>)

/** What an outline item or a link does, as pdf.js's parseDestDictionary reads it. */
class LinkTarget(
    val dest: Destination?,
    /** Absolute http, https, ftp, mailto or tel URL; null when the action has none or it is not one of these. */
    val url: String?,
    /** The URL or file name exactly as the file gives it. */
    val unsafeUrl: String?,
    /** Name of a Named action (NextPage, PrevPage, FirstPage, LastPage, ...). */
    val action: String?,
)

class OutlineItem(val title: String, val bold: Boolean, val italic: Boolean, val target: LinkTarget, val items: List<OutlineItem>)

/** A link annotation: `rect` is x0, y0, x1, y1 in user space, normalised. */
class PageLink(val rect: DoubleArray, val target: LinkTarget)

private class FormatError(message: String) : RuntimeException(message)

/**
 * Page labels, the outline and links, ported from pdf.js 5.4.624 (catalog.js, annotation.js), whose output is
 * the reference in golden/viewer. Damaged structures give what pdf.js gives: no labels or no outline, a skipped link.
 */
class Navigation(private val doc: PdfDocument) {
    private val ctx = doc.context
    private val catalog = doc.catalog
    private val pageIndexByRef: Map<PdfRef, Int> by lazy { doc.pages().withIndex().associate { (i, p) -> p.ref to i } }

    val pageLabels: List<String>? by lazy {
        try { readPageLabels() } catch (_: FormatError) { null }
    }

    val outline: List<OutlineItem>? by lazy {
        try { readOutline() } catch (_: FormatError) { null }
    }

    fun links(pageIndex: Int): List<PageLink> {
        val annots = resolve(ctx, doc.page(pageIndex).node.inheritable("Annots")) as? PdfArray ?: return emptyList()
        val out = ArrayList<PageLink>()
        for (i in 0 until annots.size()) {
            val dict = resolve(ctx, annots.get(i)) as? PdfDict ?: continue
            if ((dict.lookup("Subtype") as? PdfName)?.value != "Link") continue
            val f = (dict.lookup("F") as? PdfNumber)?.value
            val flags = if (f != null && f > 0 && f == Math.floor(f)) f.toLong() else 0L
            if (flags and NO_VIEW != 0L) continue
            try {
                out.add(PageLink(rect(dict), parseDestDictionary(dict)))
            } catch (_: FormatError) {
                continue
            }
        }
        return out
    }

    /** The link under a point in user space; the last one in annotation order wins, as it is drawn on top. */
    fun linkAt(pageIndex: Int, x: Double, y: Double): PageLink? =
        links(pageIndex).lastOrNull { x >= it.rect[0] && x <= it.rect[2] && y >= it.rect[1] && y <= it.rect[3] }

    private fun rect(dict: PdfDict): DoubleArray {
        val arr = dict.lookup("Rect") as? PdfArray
        if (arr == null || arr.size() != 4) return DoubleArray(4)
        val r = DoubleArray(4) { (resolve(ctx, arr.get(it)) as? PdfNumber ?: return DoubleArray(4)).value }
        return doubleArrayOf(minOf(r[0], r[2]), minOf(r[1], r[3]), maxOf(r[0], r[2]), maxOf(r[1], r[3]))
    }

    private fun readPageLabels(): List<String>? {
        val root = catalog.get("PageLabels") ?: return null
        val nums = numberTree(root)
        val labels = ArrayList<String>()
        var style: String? = null
        var prefix = ""
        var index = 1.0
        for (i in 0 until doc.pages().size) {
            if (nums.containsKey(i.toDouble())) {
                val d = nums[i.toDouble()] as? PdfDict ?: throw FormatError("PageLabel is not a dictionary.")
                if (d.has(TYPE) && (d.lookup(TYPE) as? PdfName)?.value != "PageLabel") throw FormatError("Invalid type in PageLabel dictionary.")
                style = if (d.has(S)) (d.lookup(S) as? PdfName ?: throw FormatError("Invalid style in PageLabel dictionary.")).value else null
                prefix = if (d.has(P)) stringToPdfString(jsString(d.lookup(P)) ?: throw FormatError("Invalid prefix in PageLabel dictionary.")) else ""
                index = if (d.has(ST)) {
                    val st = (d.lookup(ST) as? PdfNumber)?.value
                    if (st == null || st < 1 || st != Math.floor(st) || st.isInfinite()) throw FormatError("Invalid start in PageLabel dictionary.")
                    st
                } else 1.0
            }
            val label = when (style) {
                "D" -> JsNumber.toJsString(index)
                "R", "r" -> roman(index, style == "r")
                "A", "a" -> {
                    val letter = index - 1
                    val count = Math.floor(letter / 26) + 1
                    // pdf.js would build a string of `count` letters; past this the file is broken, not labelled.
                    if (count > MAX_LETTERS) throw FormatError("Page label too long.")
                    ((if (style == "a") 'a' else 'A') + (letter % 26).toInt()).toString().repeat(count.toInt())
                }
                null -> ""
                else -> throw FormatError("Invalid style \"$style\" in PageLabel dictionary.")
            }
            labels.add(prefix + label)
            index++
        }
        return labels
    }

    private fun roman(number: Double, lowerCase: Boolean): String {
        val n = number.toLong()
        val thousands = n / 1000
        if (thousands > MAX_LETTERS) throw FormatError("Page label too long.")
        val s = "M".repeat(thousands.toInt()) + ROMAN[(n % 1000 / 100).toInt()] + ROMAN[10 + (n % 100 / 10).toInt()] + ROMAN[20 + (n % 10).toInt()]
        return if (lowerCase) s.lowercase() else s
    }

    /** NameOrNumberTree.getAll: leaves' entries, keys and values resolved; later duplicates win. */
    private fun treeEntries(root: PdfObject, type: String): List<Pair<PdfObject?, PdfObject?>> {
        val out = ArrayList<Pair<PdfObject?, PdfObject?>>()
        val processed = HashSet<PdfRef>()
        if (root is PdfRef) processed.add(root)
        val queue = ArrayDeque<PdfObject>().apply { add(root) }
        while (queue.isNotEmpty()) {
            val node = resolve(ctx, queue.removeFirst()) as? PdfDict ?: continue
            if (node.has(KIDS)) {
                val kids = node.lookup(KIDS) as? PdfArray ?: continue
                for (kid in kids.items) {
                    if (kid is PdfRef && !processed.add(kid)) throw FormatError("Duplicate entry in \"$type\" tree.")
                    queue.add(kid)
                }
                continue
            }
            val entries = node.lookup(type) as? PdfArray ?: continue
            for (i in 0 until entries.size() step 2) {
                out.add(resolve(ctx, entries.get(i)) to if (i + 1 < entries.size()) resolve(ctx, entries.get(i + 1)) else null)
            }
        }
        return out
    }

    private fun numberTree(root: PdfObject): Map<Double, PdfObject?> {
        val map = HashMap<Double, PdfObject?>()
        for ((k, v) in treeEntries(root, "Nums")) if (k is PdfNumber) map[k.value] = v
        return map
    }

    private fun readOutline(): List<OutlineItem>? {
        val outlines = catalog.lookup("Outlines") as? PdfDict ?: return null
        val first = outlines.get("First") as? PdfRef ?: return null
        class Node(val dict: PdfDict) { val items = ArrayList<Node>() }
        val root = ArrayList<Node>()
        val queue = ArrayDeque<Pair<PdfRef, MutableList<Node>>>().apply { add(first to root) }
        val processed = hashSetOf(first)
        while (queue.isNotEmpty()) {
            val (ref, parent) = queue.removeFirst()
            val dict = when (val o = ctx.lookup(ref)) {
                null, PdfNull -> continue
                is PdfDict -> o
                else -> throw FormatError("Outline item is not a dictionary.")
            }
            val node = Node(dict)
            parent.add(node)
            (dict.get("First") as? PdfRef)?.let { if (processed.add(it)) queue.add(it to node.items) }
            (dict.get("Next") as? PdfRef)?.let { if (processed.add(it)) queue.add(it to parent) }
        }
        fun build(n: Node): OutlineItem {
            val target = parseDestDictionary(n.dict)
            val title = jsString(n.dict.lookup("Title"))?.let { stringToPdfString(it) } ?: ""
            val f = (n.dict.lookup("F") as? PdfNumber)?.value?.toLong() ?: 0L
            return OutlineItem(title, f and 2L != 0L, f and 1L != 0L, target, n.items.map(::build))
        }
        return root.takeIf { it.isNotEmpty() }?.map(::build)
    }

    private fun parseDestDictionary(d: PdfDict): LinkTarget {
        var action = d.lookup("A")
        var url: String? = null
        var dest: PdfObject? = null
        var named: String? = null
        if (action !is PdfDict) {
            if (d.has(DEST)) action = d.lookup(DEST)
            else {
                action = d.lookup("AA")
                if (action is PdfDict) {
                    if (action.has(D)) action = action.lookup(D) else if (action.has(U)) action = action.lookup(U)
                }
            }
        }
        if (action is PdfDict) {
            val type = action.lookup(S) as? PdfName ?: return LinkTarget(null, null, null, null)
            when (type.value) {
                "URI" -> url = when (val u = action.lookup("URI")) { is PdfName -> "/" + u.value; else -> jsString(u) }
                "GoTo" -> dest = action.lookup(D)
                "Launch", "GoToR" -> {
                    url = when (val f = action.lookup("F")) {
                        is PdfDict -> fileSpecName(f)
                        else -> jsString(f)
                    }
                    val remote = remoteDest(action)
                    if (url != null && remote != null) url = url.substringBefore('#') + "#" + remote
                }
                "Named" -> named = (action.lookup("N") as? PdfName)?.value
            }
        } else if (d.has(DEST)) {
            dest = d.lookup(DEST)
        }
        val destination = when (dest) {
            is PdfName -> namedDestination(stringToPdfString(dest.value, keepEscape = true))
            is PdfString, is PdfHexString -> jsString(dest)!!.takeIf { it.isNotEmpty() }?.let { namedDestination(stringToPdfString(it, keepEscape = true)) }
            is PdfArray -> explicitDestination(dest)
            else -> null
        }
        return LinkTarget(destination, url?.let { webHref(it) }, url, named)
    }

    private fun fileSpecName(spec: PdfDict): String {
        val item = listOf("UF", "F", "Unix", "Mac", "DOS").firstOrNull { spec.has(PdfName.of(it)) }?.let { jsString(spec.lookup(it)) }
        if (item.isNullOrEmpty()) return ""
        return stringToPdfString(item, keepEscape = true).replace("\\\\", "\\").replace("\\/", "/").replace("\\", "/")
    }

    private fun remoteDest(action: PdfDict): String? = when (val d = action.lookup(D)) {
        is PdfName -> stringToPdfString(d.value, keepEscape = true)
        is PdfString, is PdfHexString -> jsString(d)!!.takeIf { it.isNotEmpty() }?.let { stringToPdfString(it, keepEscape = true) }
        is PdfArray -> if (isValidExplicitDest(d)) d.items.joinToString(",", "[", "]") { jsonOf(it) } else null
        else -> null
    }

    private fun jsonOf(o: PdfObject): String = when (o) {
        is PdfRef -> "{\"num\":${o.objectNumber},\"gen\":${o.generationNumber}}"
        is PdfName -> "{\"name\":${com.pagepatch.core.json.Json.Str(o.value).stringify()}}"
        is PdfNumber -> JsNumber.toJsString(o.value)
        else -> "null"
    }

    /** Catalog.getDestination: the /Names /Dests tree first, then the catalog's /Dests dictionary. */
    private val destinations: Map<String, PdfArray> by lazy {
        val map = HashMap<String, PdfArray>()
        (catalog.lookup("Names") as? PdfDict)?.takeIf { it.has(DESTS) }?.get(DESTS)?.let { root ->
            for ((k, v) in treeEntries(root, "Names")) {
                val key = jsString(k) ?: continue
                fetchDest(v)?.let { map.putIfAbsent(stringToPdfString(key, keepEscape = true), it) }
            }
        }
        (catalog.lookup(DESTS) as? PdfDict)?.let { dict ->
            for ((k, v) in dict.entries()) fetchDest(resolve(ctx, v))?.let { map.putIfAbsent(stringToPdfString(k.value, keepEscape = true), it) }
        }
        map
    }

    private fun namedDestination(id: String): Destination? = try {
        destinations[id]?.let(::explicitDestination)
    } catch (_: FormatError) {
        null
    }

    private fun fetchDest(v: PdfObject?): PdfArray? {
        val dest = if (v is PdfDict) v.lookup(D) else v
        return (dest as? PdfArray)?.takeIf(::isValidExplicitDest)
    }

    private fun explicitDestination(a: PdfArray): Destination? {
        if (!isValidExplicitDest(a)) return null
        val pageIndex = when (val page = a.get(0)) {
            is PdfRef -> pageIndexByRef[page] ?: return null
            is PdfNumber -> page.value.toInt().takeIf { it in 0 until doc.pages().size } ?: return null
            else -> return null
        }
        val args = a.items.drop(2).map { (it as? PdfNumber)?.value }
        return Destination(pageIndex, (a.get(1) as PdfName).value, args)
    }

    /** _isValidExplicitDest: elements are checked unresolved, as pdf.js does. */
    private fun isValidExplicitDest(a: PdfArray): Boolean {
        if (a.size() < 2) return false
        val page = a.get(0)
        if (page !is PdfRef && !(page is PdfNumber && page.value == Math.floor(page.value) && !page.value.isInfinite())) return false
        val zoom = a.get(1) as? PdfName ?: return false
        val args = a.items.drop(2)
        var allowNull = true
        when (zoom.value) {
            "XYZ" -> if (args.size < 2 || args.size > 3) return false
            "Fit", "FitB" -> return args.isEmpty()
            "FitH", "FitBH", "FitV", "FitBV" -> if (args.size > 1) return false
            "FitR" -> { if (args.size != 4) return false; allowNull = false }
            else -> return false
        }
        return args.all { it is PdfNumber || (allowNull && it === PdfNull) }
    }

    private companion object {
        val TYPE = PdfName.of("Type")
        val S = PdfName.of("S")
        val P = PdfName.of("P")
        val ST = PdfName.of("St")
        val D = PdfName.of("D")
        val U = PdfName.of("U")
        val KIDS = PdfName.of("Kids")
        val DEST = PdfName.of("Dest")
        val DESTS = PdfName.of("Dests")
        const val NO_VIEW = 0x20L
        const val MAX_LETTERS = 10_000.0
        val ROMAN = arrayOf(
            "", "C", "CC", "CCC", "CD", "D", "DC", "DCC", "DCCC", "CM",
            "", "X", "XX", "XXX", "XL", "L", "LX", "LXX", "LXXX", "XC",
            "", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX",
        )
    }
}

/** A PDF string as pdf.js holds it: one char per byte. */
private fun jsString(o: PdfObject?): String? = when (o) {
    is PdfString -> String(o.asBytes(), Charsets.ISO_8859_1)
    is PdfHexString -> String(o.asBytes(), Charsets.ISO_8859_1)
    else -> null
}

private val PDF_STRING_TRANSLATE = IntArray(256).also {
    intArrayOf(0x2d8, 0x2c7, 0x2c6, 0x2d9, 0x2dd, 0x2db, 0x2da, 0x2dc).copyInto(it, 0x18)
    intArrayOf(
        0x2022, 0x2020, 0x2021, 0x2026, 0x2014, 0x2013, 0x192, 0x2044, 0x2039, 0x203a, 0x2212, 0x2030, 0x201e, 0x201c, 0x201d,
        0x2018, 0x2019, 0x201a, 0x2122, 0xfb01, 0xfb02, 0x141, 0x152, 0x160, 0x178, 0x17d, 0x131, 0x142, 0x153, 0x161, 0x17e, 0, 0x20ac,
    ).copyInto(it, 0x80)
}

private fun strictDecode(bytes: ByteArray, charset: Charset): String? = try {
    charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()
} catch (_: CharacterCodingException) {
    null
}

/** pdf.js stringToPDFString: UTF-16 or UTF-8 with a byte order mark, otherwise PDFDocEncoding; ESC sequences dropped. */
internal fun stringToPdfString(str: String, keepEscape: Boolean = false): String {
    if (str.isNotEmpty() && str[0] >= '\u00ef') {
        val bytes = str.toByteArray(Charsets.ISO_8859_1)
        val even = if (bytes.size % 2 == 1) bytes.copyOf(bytes.size - 1) else bytes
        val decoded = when {
            str.startsWith("\u00fe\u00ff") -> strictDecode(even.copyOfRange(2, even.size), Charsets.UTF_16BE)
            str.startsWith("\u00ff\u00fe") -> strictDecode(even.copyOfRange(2, even.size), Charsets.UTF_16LE)
            str.startsWith("\u00ef\u00bb\u00bf") -> strictDecode(bytes.copyOfRange(3, bytes.size), Charsets.UTF_8)
            else -> null
        }
        if (decoded != null) return if (keepEscape || '\u001b' !in decoded) decoded else ESCAPE.replace(decoded, "")
    }
    val sb = StringBuilder(str.length)
    var i = 0
    while (i < str.length) {
        val c = str[i]
        if (!keepEscape && c == '\u001b') {
            i++
            while (i < str.length && str[i] != '\u001b') i++
            i++
            continue
        }
        val code = if (c.code < 256) PDF_STRING_TRANSLATE[c.code] else 0
        sb.append(if (code != 0) code.toChar() else c)
        i++
    }
    return sb.toString()
}

private val ESCAPE = Regex("\u001b[^\u001b]*(?:\u001b|$)")

private val SPECIAL_PORTS = mapOf("http" to 80, "https" to 443, "ftp" to 21)

/**
 * createValidAbsoluteUrl without a base URL: http, https, ftp, mailto and tel only, serialised the way the
 * WHATWG URL parser does for ordinary URLs. IPv4 shorthand hosts and IPv6 literals are rejected rather than
 * normalised. No fixture has a link, so this is not covered by golden/viewer.
 */
internal fun webHref(raw: String): String? {
    var url = raw
    if (url.startsWith("www.") && url.count { it == '.' } >= 2) url = "http://$url"
    // tryConvertEncoding: the one-char-per-byte string is read as UTF-8 when it is valid UTF-8.
    if (url.all { it.code < 256 }) strictDecode(url.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)?.let { url = it }
    url = url.trim { it <= ' ' }.filterNot { it == '\t' || it == '\n' || it == '\r' }
    val colon = url.indexOf(':')
    if (colon <= 0 || !url[0].isAsciiLetter() || !url.substring(0, colon).all { it.isAsciiLetter() || it in '0'..'9' || it in "+.-" }) return null
    val scheme = url.substring(0, colon).lowercase()
    val rest = url.substring(colon + 1)
    if (scheme == "mailto" || scheme == "tel") return "$scheme:" + percentEncode(rest) { it < 0x20 || it > 0x7e }
    val defaultPort = SPECIAL_PORTS[scheme] ?: return null
    val afterSlashes = rest.trimStart('/', '\\')
    val authEnd = afterSlashes.indexOfFirst { it in "/\\?#" }.let { if (it < 0) afterSlashes.length else it }
    val authority = afterSlashes.substring(0, authEnd)
    var tail = afterSlashes.substring(authEnd)
    val at = authority.lastIndexOf('@')
    val userInfo = if (at >= 0) authority.substring(0, at) else null
    val hostPort = authority.substring(at + 1)
    val portSep = hostPort.lastIndexOf(':')
    var host = if (portSep >= 0) hostPort.substring(0, portSep) else hostPort
    val portText = if (portSep >= 0) hostPort.substring(portSep + 1) else ""
    if (portText.any { it !in '0'..'9' }) return null
    val port = if (portText.isEmpty()) null else portText.toBigInteger().takeIf { it <= 65535.toBigInteger() }?.toInt() ?: return null
    host = try { IDN.toASCII(percentDecode(host), IDN.ALLOW_UNASSIGNED).lowercase() } catch (_: IllegalArgumentException) { return null }
    if (host.isEmpty() || host.any { it in " #%/:<>?@[\\]^|" || it < ' ' || it.code == 0x7f }) return null
    val fragment = tail.indexOf('#').let { if (it < 0) "" else tail.substring(it).also { _ -> tail = tail.substring(0, it) } }
    val query = tail.indexOf('?').let { if (it < 0) "" else tail.substring(it).also { _ -> tail = tail.substring(0, it) } }
    val segments = ArrayList<String>()
    val parts = tail.replace('\\', '/').split('/').drop(1)
    for ((i, seg) in parts.withIndex()) {
        val last = i == parts.size - 1
        when (seg.lowercase()) {
            ".", "%2e" -> if (last) segments.add("")
            "..", ".%2e", "%2e.", "%2e%2e" -> { segments.removeLastOrNull(); if (last) segments.add("") }
            else -> segments.add(percentEncode(seg) { it <= 0x20 || it > 0x7e || it.toChar() in "\"#<>?`{}" })
        }
    }
    val path = "/" + segments.joinToString("/")
    val user = userInfo?.let { u -> percentEncode(u) { it <= 0x20 || it > 0x7e || it.toChar() in "\"#<>?`{}/;=@[\\]^|" } + "@" } ?: ""
    val portPart = if (port == null || port == defaultPort) "" else ":$port"
    val q = if (query.isEmpty()) "" else "?" + percentEncode(query.substring(1)) { it <= 0x20 || it > 0x7e || it.toChar() in "\"#<>'" }
    val frag = if (fragment.isEmpty()) "" else "#" + percentEncode(fragment.substring(1)) { it <= 0x20 || it > 0x7e || it.toChar() in "\"<>`" }
    return "$scheme://$user$host$portPart$path$q$frag"
}

private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'

private fun percentEncode(s: String, encode: (Int) -> Boolean): String {
    val sb = StringBuilder(s.length)
    for (b in s.toByteArray(Charsets.UTF_8)) {
        val v = b.toInt() and 0xff
        if (encode(v)) sb.append('%').append("0123456789ABCDEF"[v shr 4]).append("0123456789ABCDEF"[v and 15]) else sb.append(v.toChar())
    }
    return sb.toString()
}

private fun percentDecode(s: String): String {
    if ('%' !in s) return s
    val out = java.io.ByteArrayOutputStream()
    var i = 0
    val bytes = s.toByteArray(Charsets.UTF_8)
    while (i < bytes.size) {
        val hex = if (bytes[i] == '%'.code.toByte() && i + 2 < bytes.size) String(bytes, i + 1, 2, Charsets.ISO_8859_1).toIntOrNull(16) else null
        if (hex != null) { out.write(hex); i += 3 } else { out.write(bytes[i].toInt()); i++ }
    }
    return String(out.toByteArray(), Charsets.UTF_8)
}
