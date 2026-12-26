package com.pagepatch.core.xfa

import com.pagepatch.core.edit.deflate
import com.pagepatch.core.json.Json
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfString
import java.util.IdentityHashMap

/** The exclGroup a field is a button of, or null. */
internal fun exclGroupOf(field: XfaNode): XfaNode? = field.parent?.takeIf { it.ns == XfaNs.TEMPLATE && it.name == "exclGroup" }

/**
 * The name of the field the in-memory form gives an XFA field: its path, or for a button of an exclGroup the
 * group's path (the buttons are one radio field). Null for a field without a path.
 */
internal fun acroName(field: XfaNode, path: String?): String? {
    path ?: return null
    return if (exclGroupOf(field) != null) path.substringBeforeLast('.') else path
}

/**
 * The values pdf.js's XFA layer stores for fills of the in-memory form (name → value), keyed by the data node they
 * go to: a text, a choice list's saved value, a check button's on or off value for true or false, the on value of
 * a radio button for its exclGroup. A field without a data node keeps its value nowhere, as in pdf.js.
 */
fun xfaStorage(form: XfaForm, fills: List<Pair<String, Json>>, warnings: MutableList<String>): Map<XfaNode, String> {
    val byName = HashMap<String, XfaNode>()
    for (it in formItems(form.form)) if (it.kind == "field") acroName(it.node, it.path)?.let { n -> byName.putIfAbsent(n, it.node) }
    val storage = IdentityHashMap<XfaNode, String>()
    for ((name, v) in fills) {
        val field = byName[name] ?: run { warnings.add("No XFA field \"$name\""); null } ?: continue
        val group = exclGroupOf(field)
        val data = (group ?: field).data ?: run { warnings.add("XFA field \"$name\" has no data node; its value isn't saved"); null } ?: continue
        storage[data] = when {
            group != null -> v.str
            uiKind(field) == "checkButton" -> checkValues(field).let { (on, off) -> if ((v as Json.Bool).value) on else off }
            v is Json.Arr -> v.items.firstOrNull()?.str.orEmpty()
            else -> v.str
        }
    }
    return storage
}

/**
 * DataHandler.serialize: the values of `storage` set on their data nodes (or on a data node's attribute), then the
 * datasets packet written as pdf.js writes it: the datasets' other children first, then the data.
 */
fun serializeDatasets(doc: XfaDocument, storage: Map<XfaNode, String>): String {
    fun set(n: XfaNode) {
        for (c in n.children) {
            val v = storage[c]
            if (v != null) c.content = v
            else if (c.attributes.isNotEmpty()) c.attributeNodes.values.firstOrNull { it in storage }?.let { it.content = storage.getValue(it) }
            set(c)
        }
    }
    set(doc.data)
    val out = StringBuilder("<xfa:datasets xmlns:xfa=\"http://www.xfa.org/schema/xfa-data/1.0/\">")
    doc.datasets?.children?.forEach { if (it.name != "data") dumpData(it, out) }
    dumpData(doc.data, out)
    return out.append("</xfa:datasets>").toString()
}

// XmlObject.$toString; tag and attribute names are written as UTF-8 by the caller's encoding.
private fun dumpData(n: XfaNode, out: StringBuilder) {
    if (n.name == "#text") { out.append(xmlEscape(n.content.orEmpty())); return }
    val tag = (if (n.ns == XfaNs.DATASETS) "xfa:" else "") + n.name
    out.append('<').append(tag)
    for ((name, v) in n.attributes) out.append(' ').append(name).append("=\"").append(xmlEscape(n.attributeNodes[name]?.content ?: v)).append('"')
    n.dataValue?.let { out.append(if (it) " xfa:dataNode=\"dataValue\"" else " xfa:dataNode=\"dataGroup\"") }
    val content = n.content.orEmpty()
    if (content.isEmpty() && n.children.isEmpty()) { out.append("/>"); return }
    out.append('>')
    if (content.isNotEmpty()) out.append(xmlEscape(content)) else for (c in n.children) dumpData(c, out)
    out.append("</").append(tag).append('>')
}

/**
 * Saves fills of a dynamic XFA form's in-memory form (see [xfaFormPdf]) into the document's XFA datasets, as pdf.js's
 * saveDocument does for a pure XFA file: the form bound to the original data, the values set, the datasets stream
 * replaced (or added after the preamble). The file stays dynamic XFA.
 */
fun writeXfaFills(doc: PdfDocument, fills: List<Pair<String, Json>>, warnings: MutableList<String>) {
    if (fills.isEmpty()) return
    val acro = doc.catalog.lookup("AcroForm") as? PdfDict ?: return
    val xfa = acro.lookup("XFA") as? PdfArray ?: run { warnings.add("The XFA form is a single stream; its values can't be saved"); return }
    val form = loadXfaForm(doc) ?: run { warnings.add("The XFA form can't be read; its values can't be saved"); return }
    val xml = serializeDatasets(form.doc, xfaStorage(form, fills, warnings))
    val stream = PdfRawStream(doc.context.dict("Type" to PdfName.of("EmbeddedFile"), "Filter" to PdfName.of("FlateDecode")), deflate(xml.toByteArray(Charsets.UTF_8)))
    val at = (0 until xfa.size() - 1 step 2).firstOrNull { com.pagepatch.core.forms.text(xfa.lookup(it)) == "datasets" }
    val ref = at?.let { xfa.items[it + 1] as? PdfRef }
    if (ref != null) doc.context.assign(ref, stream)
    else {
        xfa.items.add(minOf(2, xfa.size()), PdfString("datasets"))
        xfa.items.add(minOf(3, xfa.size()), doc.context.register(stream))
    }
}
