package com.pagepatch.core.xfa

import com.pagepatch.core.pdf.JsNumber
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfString
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.streamBytes

/** The XFA namespaces pdf.js tells apart (NamespaceIds); every other URI, and none, is OTHER. */
enum class XfaNs(private val check: (String) -> Boolean) {
    CONFIG({ it.startsWith("http://www.xfa.org/schema/xci/") }),
    CONNECTION_SET({ it.startsWith("http://www.xfa.org/schema/xfa-connection-set/") }),
    DATASETS({ it.startsWith("http://www.xfa.org/schema/xfa-data/") }),
    FORM({ it.startsWith("http://www.xfa.org/schema/xfa-form/") }),
    LOCALE_SET({ it.startsWith("http://www.xfa.org/schema/xfa-locale-set/") }),
    PDF({ it == "http://ns.adobe.com/xdp/pdf/" }),
    SIGNATURE({ it == "http://www.w3.org/2000/09/xmldsig#" }),
    SOURCE_SET({ it.startsWith("http://www.xfa.org/schema/xfa-source-set/") }),
    STYLESHEET({ it == "http://www.w3.org/1999/XSL/Transform" }),
    TEMPLATE({ it.startsWith("http://www.xfa.org/schema/xfa-template/") }),
    XDC({ it.startsWith("http://www.xfa.org/schema/xdc/") }),
    XDP({ it == "http://ns.adobe.com/xdp/" }),
    XFDF({ it == "http://ns.adobe.com/xfdf/" }),
    XHTML({ it == "http://www.w3.org/1999/xhtml" }),
    XMPMETA({ it == "http://ns.adobe.com/xmpmeta/" }),
    OTHER({ false });

    companion object {
        fun of(uri: String) = entries.firstOrNull { it.check(uri) } ?: OTHER
    }
}

/**
 * A node of the XFA document: template (and the form cloned from it), datasets and their data. pdf.js builds a class
 * per element; here one node type carries what the binder and layout read, and the rules that differ by kind live in
 * the parser and the binder. Data nodes keep their attributes as attribute nodes (pdf.js's XFAAttribute), which
 * bind like data values.
 */
class XfaNode(val ns: XfaNs, val name: String, attributes: Map<String, String> = emptyMap()) {
    private val attrs = LinkedHashMap(attributes)
    val attributes: Map<String, String> get() = attrs
    var parent: XfaNode? = null
        private set
    val children = ArrayList<XfaNode>()
    /** Text of a content node; null where pdf.js's content is null (an integer that doesn't parse). */
    var content: String? = ""
    var isAttribute = false
        private set

    /** xfa:dataNode="dataValue" or "dataGroup" of a data node, null without it. */
    var dataValue: Boolean? = null
    var consumed = false
    /** The data node a form node is bound to. */
    var data: XfaNode? = null
    private val attrNodes = lazy { attrs.mapValues { (n, v) -> XfaNode(ns, n).also { it.content = v; it.isAttribute = true; it.parent = this } } }
    val attributeNodes: Map<String, XfaNode> by attrNodes

    fun attr(n: String): String? = attrs[n]

    /** Changes an attribute the node has (setProperty with an attribute target). */
    fun setAttr(n: String, v: String) {
        require(n in attrs) { "No attribute $n on <$name>" }
        attrs[n] = v
        if (attrNodes.isInitialized()) attrNodes.value.getValue(n).content = v
    }
    fun child(n: String): XfaNode? = children.firstOrNull { it.name == n }
    fun children(n: String): List<XfaNode> = children.filter { it.name == n }

    fun append(c: XfaNode) { c.parent = this; children.add(c) }
    fun insert(at: Int, c: XfaNode) { c.parent = this; children.add(at, c) }
    fun remove(c: XfaNode) { children.remove(c); c.parent = null }

    /** A deep copy without bindings or consumed marks, as pdf.js's $clone. */
    fun clone(): XfaNode {
        val n = XfaNode(ns, name, attributes)
        n.content = content
        n.dataValue = dataValue
        for (c in children) n.append(c.clone())
        return n
    }

    fun isDescendantOf(other: XfaNode): Boolean {
        var p: XfaNode? = this
        while (p != null) { if (p === other) return true; p = p.parent }
        return false
    }

    /** XFAObject.$text: the content, or the children's text joined. */
    fun text(): String = if (children.isEmpty()) content.orEmpty() else children.joinToString("") { it.text() }

    // XmlObject's data value rules.
    fun isDataValue(): Boolean = if (isAttribute) true else dataValue ?: (children.isEmpty() || children[0].ns == XfaNs.XHTML)

    fun dataValueText(): String? = when {
        isAttribute -> content.orEmpty()
        dataValue != null -> content.orEmpty().trim()
        children.isEmpty() -> content.orEmpty().trim()
        children[0].ns == XfaNs.XHTML -> children[0].text().trim()
        else -> null
    }

    override fun toString() = "<$name>"
}

/** The parsed XFA packets: the template, the datasets and its data element (empty when the file has none), and the localeSet. */
class XfaDocument(val template: XfaNode, val datasets: XfaNode?, val data: XfaNode, val localeSet: XfaNode? = null)

/**
 * The XFA packets of the AcroForm joined as pdf.js joins them (`_xfaStreams`, XFAFactory._createDocument): an array's
 * first stream is the preamble and its last the postamble, the others are kept by name (template, datasets, config,
 * connectionSet, localeSet, stylesheet; others are dropped) and joined in that fixed order. Without a postamble the
 * preamble alone is the document, as with a single stream. Null without XFA, and where a packet isn't UTF-8 (pdf.js
 * then has no XFA data).
 */
fun xfaPackets(doc: PdfDocument): String? {
    val form = doc.catalog.lookup("AcroForm") as? PdfDict ?: return null
    val entries = linkedMapOf<String, String?>("xdp:xdp" to null, "template" to null, "datasets" to null, "config" to null, "connectionSet" to null, "localeSet" to null, "stylesheet" to null, "/xdp:xdp" to null)
    fun decoded(o: Any?): String? {
        val s = o as? PdfStream ?: return null
        val b = streamBytes(s)
        return if (b.isEmpty()) null else utf8(b) ?: throw NotUtf8()
    }
    try {
        when (val xfa = form.lookup("XFA")) {
            is PdfStream -> entries["xdp:xdp"] = decoded(xfa) ?: return null
            is PdfArray -> {
                if (xfa.size() == 0) return null
                for (i in 0 until xfa.size() step 2) {
                    val name = when (i) { 0 -> "xdp:xdp"; xfa.size() - 2 -> "/xdp:xdp"; else -> text(xfa.lookup(i)) }
                    if (name == null || name !in entries) continue
                    decoded(xfa.lookup(i + 1))?.let { entries[name] = it }
                }
            }
            else -> return null
        }
    } catch (e: NotUtf8) {
        return null
    }
    return if (entries["/xdp:xdp"] == null) entries["xdp:xdp"] else entries.values.joinToString("") { it.orEmpty() }
}

private class NotUtf8 : Exception()

private fun text(o: Any?) = when (o) { is PdfString -> o.decodeText(); is PdfHexString -> o.decodeText(); else -> null }

private fun utf8(b: ByteArray): String? = try {
    Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b)).toString()
} catch (e: java.nio.charset.CharacterCodingException) {
    null
}

/** Parses an XDP document as pdf.js's XFAParser does; null where its XML parser stops or there is no template. */
fun parseXfa(xml: String): XfaDocument? {
    val p = XfaParser(xml)
    if (!p.parse()) return null
    val root = p.root ?: return null
    fun find(n: XfaNode, ns: XfaNs, name: String): XfaNode? =
        if (n.ns == ns && n.name == name) n else n.children.firstNotNullOfOrNull { find(it, ns, name) }
    val template = find(root, XfaNs.TEMPLATE, "template") ?: return null
    val datasets = find(root, XfaNs.DATASETS, "datasets")
    val data = datasets?.children?.firstOrNull { it.ns == XfaNs.DATASETS && it.name == "data" } ?: XfaNode(XfaNs.DATASETS, "data")
    return XfaDocument(template, datasets, data, find(root, XfaNs.LOCALE_SET, "localeSet"))
}

private val NO_WHITES = setOf("body", "html")
private val NBSPS = Regex("\u00a0+")

private class XfaParser(s: String) : XmlTokenizer(s) {
    var root: XfaNode? = null
    private val stack = ArrayList<XfaNode>()
    private val defaults = ArrayList<String?>()
    private val prefixes = HashMap<String, ArrayList<String>>()
    private val pushed = ArrayList<Pair<Boolean, List<String>>>()
    private var current: XfaNode? = null

    private fun mixed(n: XfaNode) = n.ns != XfaNs.TEMPLATE

    private fun acceptsWhitespace(n: XfaNode) = (n.ns == XfaNs.TEMPLATE && n.name == "text") || (n.ns == XfaNs.XHTML && n.name !in NO_WHITES)

    override fun onText(text: String) {
        val node = current ?: return
        val t = NBSPS.replace(text) { it.value.substring(1) + " " }
        when {
            acceptsWhitespace(node) -> node.content = node.content.orEmpty() + t
            t.all { it.isWhitespace() } -> {}
            else -> node.content = node.content.orEmpty() + t.trim()
        }
    }

    override fun onCdata(text: String) {
        current?.let { it.content = it.content.orEmpty() + text }
    }

    override fun onBegin(name: String, attributes: List<Pair<String, String>>, empty: Boolean) {
        var default: String? = null
        val added = ArrayList<String>()
        val plain = LinkedHashMap<String, String>()
        val nsAttrs = ArrayList<Triple<String, String, String>>()
        for ((n, v) in attributes) when {
            n == "xmlns" -> if (default == null) default = v
            n.startsWith("xmlns:") -> { val pre = n.substring(6); prefixes.getOrPut(pre) { ArrayList() }.add(v); added.add(pre) }
            ':' in n -> nsAttrs.add(Triple(n.substringBefore(':'), n.substringAfter(':'), v))
            else -> plain[n] = v
        }
        if (default != null) defaults.add(default)
        pushed.add((default != null) to added)
        val colon = name.indexOf(':')
        val local = if (colon < 0) name else name.substring(colon + 1)
        val uri = if (colon < 0) defaults.lastOrNull().orEmpty() else prefixes[name.substring(0, colon)]?.lastOrNull().orEmpty()
        val node = XfaNode(XfaNs.of(uri), local, plain)
        for ((pre, n, v) in nsAttrs) {
            if (n == "dataNode" && XfaNs.of(prefixes[pre]?.lastOrNull().orEmpty()) == XfaNs.DATASETS) node.dataValue = when (v) { "dataValue" -> true; "dataGroup" -> false; else -> null }
        }
        val parent = current
        if (parent == null) root = node
        else {
            if (mixed(parent) && !parent.content.isNullOrEmpty()) { parent.append(XfaNode(parent.ns, "#text").also { it.content = parent.content }); parent.content = "" }
            parent.append(node)
        }
        if (empty) { finish(node); pop() } else { current?.let { stack.add(it) }; current = node }
    }

    override fun onEnd(name: String) {
        val node = current ?: return
        finish(node)
        current = if (stack.isEmpty()) null else stack.removeAt(stack.size - 1)
        pop()
    }

    private fun pop() {
        val (hadDefault, added) = pushed.removeAt(pushed.size - 1)
        if (hadDefault) defaults.removeAt(defaults.size - 1)
        for (pre in added) prefixes[pre]?.let { it.removeAt(it.size - 1) }
    }

    // $finalize: text after children becomes a text node of a data or XHTML node; template numbers are parsed.
    private fun finish(n: XfaNode) {
        if (mixed(n)) {
            if (!n.content.isNullOrEmpty() && n.children.isNotEmpty()) { n.append(XfaNode(n.ns, "#text").also { it.content = n.content }); n.content = "" }
            return
        }
        if (n.ns != XfaNs.TEMPLATE) return
        val c = n.content.orEmpty()
        when (n.name) {
            "integer" -> n.content = jsParseIntOrNull(c.trim())?.toString()
            "decimal", "float" -> n.content = jsParseFloat(c.trim())?.let { JsNumber.toJsString(it) }
            "boolean" -> n.content = if (jsParseIntOrNull(c.trim()) == 1L) "1" else "0"
        }
    }
}

private fun jsParseIntOrNull(s: String): Long? {
    val m = Regex("^[+-]?\\d+").find(s) ?: return null
    return m.value.toLongOrNull()
}

private fun jsParseFloat(s: String): Double? {
    val m = Regex("^[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?").find(s) ?: return null
    return m.value.toDouble()
}

/** A script of the template: FormCalc or JavaScript (or another contentType as written), and what runs it. */
class XfaScript(val language: String, val trigger: String, val owner: String?)

/**
 * The template's scripts (pdf.js runs none; [runsHere] says which run here): a script's language comes from its
 * contentType (FormCalc without one, as in the XFA spec), its trigger from its parent: an event's activity, or
 * calculate, validate, or variables for a script object. Empty scripts are left out.
 */
fun xfaScripts(doc: XfaDocument): List<XfaScript> {
    val out = ArrayList<XfaScript>()
    fun owner(n: XfaNode): String? {
        var p = n.parent
        while (p != null) { if (p.name in setOf("field", "exclGroup", "subform", "draw") && !p.attr("name").isNullOrEmpty()) return p.attr("name"); p = p.parent }
        return null
    }
    fun walk(n: XfaNode) {
        if (n.ns == XfaNs.TEMPLATE && n.name == "script" && !n.text().isBlank()) {
            val language = when (val t = n.attr("contentType").orEmpty()) {
                "", "application/x-formcalc" -> "FormCalc"
                "application/x-javascript" -> "JavaScript"
                else -> t
            }
            val parent = n.parent
            val trigger = when (parent?.name) {
                "event" -> parent.attr("activity") ?: "click"
                null -> "script"
                else -> parent.name
            }
            out.add(XfaScript(language, trigger, owner(n)))
        }
        for (c in n.children) walk(c)
    }
    walk(doc.template)
    return out
}
