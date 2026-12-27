package com.pagepatch.core.xfa

/** The bound form: the template's clone with data merged in (pdf.js's `root.form`), and what pdf.js would have warned. */
class XfaForm(val doc: XfaDocument, val form: XfaNode, val warnings: List<String>, val locales: XfaLocales = xfaLocales(doc))

/** Binds the data to a clone of the template, as pdf.js's Binder does, setProperty and bindItems included. */
fun bindXfa(doc: XfaDocument): XfaForm {
    val b = Binder(doc)
    b.bind()
    return XfaForm(doc, b.form, b.warnings, b.locales)
}

internal fun setValue(formNode: XfaNode, value: String) {
    if (formNode.name == "exclGroup") {
        for (f in formNode.children("field")) setFieldValue(f, value)
    } else {
        setFieldValue(formNode, value)
    }
}

// _setValue and Value.$setValue with a text node: an image field takes it as its image, else it replaces the value's content.
private fun setFieldValue(field: XfaNode, value: String) {
    val v = field.child("value") ?: XfaNode(XfaNs.TEMPLATE, "value").also { field.append(it) }
    val imageEdit = field.name == "field" && field.child("ui")?.child("imageEdit") != null
    if (imageEdit) {
        (v.child("image") ?: XfaNode(XfaNs.TEMPLATE, "image").also { v.append(it) }).content = value
        return
    }
    v.child("text")?.let { it.content = value; return }
    for (c in v.children.toList()) if (c.name in VALUE_CONTENT) v.remove(c)
    v.append(XfaNode(XfaNs.TEMPLATE, "text").also { it.content = value })
}

private val BINDABLE = setOf("area", "exclGroup", "field", "subform", "subformSet")

private fun isBindable(n: XfaNode) = n.ns == XfaNs.TEMPLATE && n.name in BINDABLE

private fun hasSettableValue(n: XfaNode) = n.ns == XfaNs.TEMPLATE && (n.name == "field" || n.name == "exclGroup" || n.name == "draw")

internal class Occur(val min: Int, val max: Int, val initial: Int)

/** Occur's attributes with its $clean defaults: min 1, max -1 (unbounded), initial min; 0 and -1 in a pageArea or pageSet. */
internal fun occurOf(n: XfaNode): Occur? {
    val o = n.child("occur") ?: return null
    fun int(a: String, default: Int): Int? {
        val v = o.attr(a) ?: return default
        if (v == "") return null
        return v.trim().let { Regex("^[+-]?\\d+").find(it)?.value?.toIntOrNull() } ?: default
    }
    val page = n.name == "pageArea" || n.name == "pageSet"
    val min0 = int("min", 1)
    var max = int("max", -1)
    val min = min0 ?: if (page) 0 else 1
    if (max == null) max = if (min0 == null) (if (page) -1 else 1) else min
    if (max != -1 && max < min) max = min
    val initial = int("initial", Int.MIN_VALUE).let { if (it == null || it == Int.MIN_VALUE) (if (n.parent?.name == "template") 1 else min) else it }
    return Occur(min, max, initial)
}

private class Binder(val doc: XfaDocument) {
    val data = doc.data
    val emptyMerge = data.children.isEmpty()
    val form = doc.template.clone()
    val warnings = ArrayList<String>()
    val locales = xfaLocales(doc)
    private var mergeMode: Boolean? = null

    private fun consumeData() = !emptyMerge && mergeMode == true
    private fun matchTemplate() = !consumeData()

    fun bind() = bindElement(form, data)

    private fun bindValue(formNode: XfaNode, data: XfaNode) {
        formNode.data = data
        if (hasSettableValue(formNode)) {
            when {
                data.isDataValue() -> setValue(formNode, data.dataValueText().orEmpty().let { if (formNode.name == "field") xfaFromData(formNode, it, locales) else it })
                formNode.name == "field" && formNode.child("ui")?.child("choiceList")?.attr("open") == "multiSelect" ->
                    setValue(formNode, data.children.joinToString("\n") { it.content.orEmpty().trim() })
                consumeData() -> warnings.add("XFA - Nodes haven't the same type.")
            }
        } else if (!data.isDataValue() || matchTemplate()) {
            bindElement(formNode, data)
        } else {
            warnings.add("XFA - Nodes haven't the same type.")
        }
    }

    private fun findDataByNameToConsume(name: String, isValue: Boolean, start: XfaNode, global: Boolean): XfaNode? {
        if (name.isEmpty()) return null
        var dataNode: XfaNode? = start
        for (i in 0 until 3) {
            val node = dataNode ?: break
            realChildrenByName(node, name, false, true).firstOrNull { isValue == it.isDataValue() }?.let { return it }
            if (node.ns == XfaNs.DATASETS && node.name == "data") break
            dataNode = node.parent
        }
        if (!global) return null
        realChildrenByName(data, name, true, false).firstOrNull()?.let { return it }
        return attributeIt(data, name, true).firstOrNull()?.takeIf { it.isDataValue() }
    }

    // _setProperties: each setProperty copies the text of a data node into a property or attribute of the form node.
    private fun setProperties(formNode: XfaNode, dataNode: XfaNode) {
        for (sp in formNode.children("setProperty")) {
            if (!sp.attr("connection").isNullOrEmpty()) continue
            val ref = sp.attr("ref").takeUnless { it.isNullOrEmpty() } ?: continue
            val node = searchNode(doc, dataNode, ref, false, form)?.first()
            if (node == null) { warnings.add("XFA - Invalid reference: $ref."); continue }
            if (node === data || !node.isDescendantOf(data)) { warnings.add("XFA - Invalid node: must be a data node."); continue }
            val target = sp.attr("target").orEmpty()
            val targetNode = searchNode(doc, formNode, target, false, form)?.first()
            if (targetNode == null) { warnings.add("XFA - Invalid target: $target."); continue }
            if (targetNode === formNode || !targetNode.isDescendantOf(formNode)) { warnings.add("XFA - Invalid target: must be a property or subproperty."); continue }
            val targetParent = targetNode.parent
            if (targetNode.name == "setProperty" && !targetNode.isAttribute || targetParent?.name == "setProperty") {
                warnings.add("XFA - Invalid target: cannot be a setProperty or one of its properties."); continue
            }
            if (targetNode.name == "bindItems" && !targetNode.isAttribute || targetParent?.name == "bindItems") {
                warnings.add("XFA - Invalid target: cannot be a bindItems or one of its properties."); continue
            }
            val content = node.text()
            if (targetNode.isAttribute) { targetParent!!.setAttr(targetNode.name, content); continue }
            if (targetNode.name !in CONTENT_NODES) { warnings.add("XFA - Invalid node to use in setProperty"); continue }
            targetNode.content = content
        }
    }

    // _bindItems: a choice list's items come from the data, a labels list and a values list.
    private fun bindItems(formNode: XfaNode, dataNode: XfaNode) {
        if (formNode.name != "field" || formNode.children("bindItems").isEmpty()) return
        for (item in formNode.children("items")) formNode.remove(item)
        val labels = XfaNode(XfaNs.TEMPLATE, "items").also { formNode.append(it) }
        val values = XfaNode(XfaNs.TEMPLATE, "items").also { formNode.append(it) }
        val datasets = doc.datasets
        for (bi in formNode.children("bindItems")) {
            if (!bi.attr("connection").isNullOrEmpty()) continue
            val ref = bi.attr("ref").takeUnless { it.isNullOrEmpty() } ?: continue
            val nodes = searchNode(doc, dataNode, ref, false, form)
            if (nodes == null) { warnings.add("XFA - Invalid reference: $ref."); continue }
            for (node in nodes) {
                if (datasets == null || node === datasets || !node.isDescendantOf(datasets)) { warnings.add("XFA - Invalid ref ($ref): must be a datasets child."); continue }
                val labelRef = bi.attr("labelRef").orEmpty()
                val label = searchNode(doc, node, labelRef, true, form)?.first()
                if (label == null) { warnings.add("XFA - Invalid label: $labelRef."); continue }
                if (label === datasets || !label.isDescendantOf(datasets)) { warnings.add("XFA - Invalid label: must be a datasets child."); continue }
                val valueRef = bi.attr("valueRef").orEmpty()
                val value = searchNode(doc, node, valueRef, true, form)?.first()
                if (value == null) { warnings.add("XFA - Invalid value: $valueRef."); continue }
                if (value === datasets || !value.isDescendantOf(datasets)) { warnings.add("XFA - Invalid value: must be a datasets child."); continue }
                labels.append(XfaNode(XfaNs.TEMPLATE, "text").also { it.content = label.text() })
                values.append(XfaNode(XfaNs.TEMPLATE, "text").also { it.content = value.text() })
            }
        }
    }

    private fun setAndBindItems(formNode: XfaNode, dataNode: XfaNode) {
        setProperties(formNode, dataNode)
        bindItems(formNode, dataNode)
    }

    private fun bindOccurrences(formNode: XfaNode, matches: List<XfaNode>) {
        val base = if (matches.size > 1) formNode.clone().also { c -> c.child("occur")?.let { c.remove(it) } } else null
        bindValue(formNode, matches[0])
        setAndBindItems(formNode, matches[0])
        if (matches.size == 1) return
        val parent = formNode.parent!!
        val pos = parent.children.indexOf(formNode)
        for (i in 1 until matches.size) {
            val clone = base!!.clone()
            parent.insert(pos + i, clone)
            bindValue(clone, matches[i])
            setAndBindItems(clone, matches[i])
        }
    }

    private fun createOccurrences(formNode: XfaNode) {
        if (!emptyMerge) return
        val occur = occurOf(formNode) ?: return
        if (occur.initial <= 1) return
        val parent = formNode.parent ?: return
        val name = formNode.attr("name").orEmpty()
        val current = parent.children.count { it.name == formNode.name && (name.isEmpty() || it.attr("name").orEmpty() == name) }
        val pos = parent.children.indexOf(formNode) + 1
        val n = occur.initial - current
        if (n != 0) {
            val nodeClone = formNode.clone().also { c -> c.child("occur")?.let { c.remove(it) } }
            parent.insert(pos, nodeClone)
            for (i in 1 until n) parent.insert(pos + i, nodeClone.clone())
        }
    }

    private fun occurInfo(n: XfaNode): Pair<Int, Int> {
        val o = occurOf(n)
        if (o == null || n.attr("name").isNullOrEmpty()) return 1 to 1
        return o.min to (if (o.max == -1) Int.MAX_VALUE else o.max)
    }

    private fun setAndBind(formNode: XfaNode, dataNode: XfaNode) {
        setAndBindItems(formNode, dataNode)
        bindElement(formNode, dataNode)
    }

    private fun newDataNode(parent: XfaNode, name: String) = XfaNode(if (parent.ns == XfaNs.DATASETS) XfaNs.OTHER else parent.ns, name)

    private fun bindElement(formNode: XfaNode, dataNode: XfaNode) {
        val useless = ArrayList<XfaNode>()
        createOccurrences(formNode)
        for (child in formNode.children.toList()) {
            if (child.data != null) continue
            if (mergeMode == null && child.ns == XfaNs.TEMPLATE && child.name == "subform") {
                mergeMode = (child.attr("mergeMode") ?: "consumeData") == "consumeData"
                val dataChildren = dataNode.children
                if (dataChildren.isNotEmpty()) {
                    bindOccurrences(child, listOf(dataChildren[0]))
                } else if (emptyMerge) {
                    val dataChild = newDataNode(dataNode, child.attr("name").takeUnless { it.isNullOrEmpty() } ?: "root")
                    child.data = dataChild
                    dataNode.append(dataChild)
                    bindElement(child, dataChild)
                }
                continue
            }
            if (!isBindable(child)) continue
            var global = false
            var ref: String? = null
            val bind = child.child("bind")
            when (bind?.attr("match") ?: "once") {
                "none" -> { setAndBind(child, dataNode); continue }
                "global" -> global = true
                "dataRef" -> {
                    val r = bind?.attr("ref").orEmpty()
                    if (r.isEmpty()) {
                        warnings.add("XFA - ref is empty in node ${child.name}.")
                        setAndBind(child, dataNode)
                        continue
                    }
                    ref = r
                }
            }
            val (min, max) = occurInfo(child)
            var match: List<XfaNode>? = null
            val name = child.attr("name").orEmpty()
            if (ref != null) {
                val found = searchNode(doc, dataNode, ref, true, form)
                if (found == null) {
                    val created = createDataNode(doc, dataNode, ref) ?: continue
                    if (consumeData()) created.consumed = true
                    setAndBind(child, created)
                    continue
                }
                var m = found
                if (consumeData()) m = m.filter { !it.consumed }
                m = if (m.size > max) m.take(max) else m
                match = m.ifEmpty { null }
                if (match != null && consumeData()) match.forEach { it.consumed = true }
            } else {
                if (name.isEmpty()) { setAndBind(child, dataNode); continue }
                if (consumeData()) {
                    val matches = ArrayList<XfaNode>()
                    while (matches.size < max) {
                        val found = findDataByNameToConsume(name, hasSettableValue(child), dataNode, global) ?: break
                        found.consumed = true
                        matches.add(found)
                    }
                    match = matches.ifEmpty { null }
                } else {
                    val found = realChildrenByName(dataNode, name, false, emptyMerge).firstOrNull()
                    if (found == null) {
                        if (min == 0) { useless.add(child); continue }
                        val created = newDataNode(dataNode, name)
                        child.data = created
                        if (emptyMerge) created.consumed = true
                        dataNode.append(created)
                        setAndBind(child, created)
                        continue
                    }
                    if (emptyMerge) found.consumed = true
                    match = listOf(found)
                }
            }
            when {
                match != null -> bindOccurrences(child, match)
                min > 0 -> setAndBind(child, dataNode)
                else -> useless.add(child)
            }
        }
        for (n in useless) n.parent?.remove(n)
    }
}

private val VALUE_CONTENT = setOf("arc", "boolean", "date", "dateTime", "decimal", "exData", "float", "image", "integer", "line", "rectangle", "text", "time")

/** XmlObject's $getRealChildrenByNameIt: element children (and their descendants when `allTransparent`) with that name. */
private fun realChildrenByName(n: XfaNode, name: String, allTransparent: Boolean, skipConsumed: Boolean): Sequence<XfaNode> = sequence {
    for (c in n.children) {
        if (c.name == name && (!skipConsumed || !c.consumed)) yield(c)
        if (allTransparent) yieldAll(realChildrenByName(c, name, true, skipConsumed))
    }
}

/** XmlObject's $getAttributeIt: the attribute of that name here and in every descendant. */
private fun attributeIt(n: XfaNode, name: String, skipConsumed: Boolean): Sequence<XfaNode> = sequence {
    n.attributeNodes[name]?.let { if (!skipConsumed || !it.consumed) yield(it) }
    for (c in n.children) yieldAll(attributeIt(c, name, skipConsumed))
}

/**
 * XmlObject's $getChildrenByNameIt: the attribute first, then children of that name (descendants when `allTransparent`).
 * A template or form node follows XFAObject's instead (see [formChildrenByName]).
 */
private fun childrenByName(n: XfaNode, name: String, allTransparent: Boolean): List<XfaNode> {
    if (n.ns == XfaNs.TEMPLATE) return ArrayList<XfaNode>().also { formChildrenByName(n, name, allTransparent, true, it) }
    val out = ArrayList<XfaNode>()
    fun walk(x: XfaNode) {
        x.attributeNodes[name]?.let { out.add(it) }
        for (c in x.children) {
            if (c.name == name) out.add(c)
            if (allTransparent) walk(c)
        }
    }
    walk(n)
    return out
}

// XFAObject's $getChildrenByNameIt: "parent", then each child whose element name or name attribute matches (both, so
// twice), looking into transparent children (unnamed ones, every area and variables, never traverse); then the
// node's own attribute. pdf.js also yields an attribute its schema has but the file doesn't set; here only set ones.
private fun formChildrenByName(n: XfaNode, name: String, allTransparent: Boolean, first: Boolean, out: MutableList<XfaNode>) {
    if (name == "parent") { n.parent?.let { out.add(it) }; return }
    for (c in n.children) {
        if (c.name == name) out.add(c)
        if (c.attr("name") == name) out.add(c)
        val transparent = when (c.name) { "area", "variables" -> true; "traverse" -> false; else -> c.attr("name").isNullOrEmpty() }
        if (allTransparent || transparent) formChildrenByName(c, name, allTransparent, false, out)
    }
    if (first) n.attributeNodes[name]?.let { out.add(it) }
}

private fun childrenByClass(n: XfaNode, name: String): List<XfaNode> =
    if (n.ns == XfaNs.TEMPLATE) n.children(name) else n.attributeNodes[name]?.let { listOf(it) } ?: n.children(name)

/** Template elements with text content (pdf.js's ContentObject subclasses) that setProperty can set. */
private val CONTENT_NODES = setOf("boolean", "certificate", "date", "dateTime", "decimal", "exData", "float", "handler", "image", "integer", "oid", "picture", "script", "speak", "subjectDN", "text", "time", "toolTip", "uri")

private enum class Op { DOT, DOT_DOT, DOT_HASH, DOT_BRACKET, DOT_PAREN }

private class Step(val name: String, var index: Int, val op: Op)

private val SOM_NAME = Regex("^[^.\\[]+")
private val SOM_INDEX = Regex("^[^\\]]+")
private const val ALL = Int.MAX_VALUE

private fun parseIndex(s: String): Int {
    val t = s.trim()
    if (t == "*") return ALL
    return Regex("^[+-]?\\d+").find(t)?.value?.toIntOrNull() ?: 0
}

/** som.js's parseExpression; null for an expression it refuses (FormCalc or JavaScript subexpressions, ".." where not allowed). */
private fun parseSom(expr: String, dotDotAllowed: Boolean): List<Step>? {
    var m = SOM_NAME.find(expr) ?: return null
    val out = arrayListOf(Step(m.value, 0, Op.DOT))
    var pos = m.value.length
    while (pos < expr.length) {
        val ch = expr[pos++]
        if (ch == '[') {
            m = SOM_INDEX.find(expr.substring(pos)) ?: return null
            out.last().index = parseIndex(m.value)
            pos += m.value.length + 1
            continue
        }
        val op = when (expr.getOrNull(pos)) {
            '.' -> { if (!dotDotAllowed) return null; pos++; Op.DOT_DOT }
            '#' -> { pos++; Op.DOT_HASH }
            '[', '(' -> return null
            else -> Op.DOT
        }
        m = SOM_NAME.find(expr.substring(pos)) ?: break
        pos += m.value.length
        out.add(Step(m.value, 0, op))
    }
    return out
}

/** som.js's shortcuts; the others ($layout, $host, ...) name nothing while binding. */
private fun shortcut(doc: XfaDocument, name: String, current: XfaNode, form: XfaNode?): XfaNode? = when (name) {
    "\$data" -> doc.data
    "\$template" -> doc.template
    "\$form" -> form
    "\$record" -> doc.data.children.firstOrNull()
    "!" -> doc.datasets
    "$" -> current
    else -> null
}

private val SHORTCUTS = setOf("\$data", "\$record", "\$template", "\$connectionSet", "\$form", "\$layout", "\$host", "\$dataWindow", "\$event", "!", "\$xfa", "xfa", "$")

/** som.js's searchNode, without its cache (the binder passes useCache false); [form] is what `$form` names. */
internal fun searchNode(doc: XfaDocument, container: XfaNode, expr: String, dotDotAllowed: Boolean, form: XfaNode? = null): List<XfaNode>? {
    val parsed = parseSom(expr, dotDotAllowed) ?: return null
    var cont = container
    var i = 0
    val qualified: Boolean
    var root: List<XfaNode>
    if (parsed[0].name in SHORTCUTS) {
        qualified = true
        root = listOfNotNull(shortcut(doc, parsed[0].name, container, form))
        i = 1
    } else {
        qualified = false
        root = listOf(container)
    }
    while (i < parsed.size) {
        val step = parsed[i]
        val nodes = ArrayList<List<XfaNode>>()
        for (node in root) {
            if (node.isAttribute) continue
            val children = when (step.op) {
                Op.DOT -> childrenByName(node, step.name, false)
                Op.DOT_DOT -> childrenByName(node, step.name, true)
                Op.DOT_HASH -> childrenByClass(node, step.name)
                else -> emptyList()
            }
            if (children.isNotEmpty()) nodes.add(children)
        }
        if (nodes.isEmpty() && !qualified && i == 0) {
            cont = cont.parent ?: return null
            i = 0
            root = listOf(cont)
            continue
        }
        root = if (step.index != ALL) nodes.filter { step.index < it.size }.map { it[step.index] } else nodes.flatten()
        i++
    }
    return root.ifEmpty { null }
}

/** som.js's createDataNode: the nodes a dataRef names, made where they're missing. */
private fun createDataNode(doc: XfaDocument, container: XfaNode, expr: String): XfaNode? {
    val parsed = parseSom(expr, true) ?: return null
    if (parsed.any { it.op == Op.DOT_DOT }) return null
    var i = 0
    var root: XfaNode = if (parsed[0].name in SHORTCUTS) { i = 1; shortcut(doc, parsed[0].name, container, null) ?: return null } else container
    while (i < parsed.size) {
        val step = parsed[i]
        if (step.index == ALL) { step.index = 0; return createNodes(root, parsed.subList(i, parsed.size)) }
        val children = when (step.op) {
            Op.DOT -> childrenByName(root, step.name, false)
            Op.DOT_DOT -> childrenByName(root, step.name, true)
            Op.DOT_HASH -> childrenByClass(root, step.name)
            else -> emptyList()
        }
        if (children.isEmpty()) return createNodes(root, parsed.subList(i, parsed.size))
        if (step.index < children.size) {
            val child = children[step.index]
            if (child.isAttribute) return null
            root = child
        } else {
            step.index -= children.size
            return createNodes(root, parsed.subList(i, parsed.size))
        }
        i++
    }
    return null
}

private fun createNodes(start: XfaNode, path: List<Step>): XfaNode? {
    var root = start
    var node: XfaNode? = null
    for (step in path) {
        val n = if (step.index == ALL) 0 else step.index
        for (k in 0..n) {
            node = XfaNode(if (root.ns == XfaNs.DATASETS) XfaNs.OTHER else root.ns, step.name)
            root.append(node)
        }
        root = node!!
    }
    return node
}

/** The dynamic XFA form of a document, parsed and bound; null when it has no XFA or pdf.js couldn't read it. */
fun loadXfaForm(pdf: com.pagepatch.core.pdf.PdfDocument): XfaForm? = xfaPackets(pdf)?.let { parseXfa(it) }?.let { bindXfa(it) }

private val VALUE_ORDER = listOf("arc", "boolean", "date", "dateTime", "decimal", "float", "integer", "line", "rectangle", "text", "time")
private val NUMERIC_CONTENT = setOf("boolean", "decimal", "float", "integer")

/** Value.$text: exData's text, else the first content node's, trimmed; a numeric 0 is falsy in pdf.js and gives "". */
fun valueText(value: XfaNode?): String? {
    value ?: return null
    value.child("exData")?.let { return it.text().trim() }
    for (n in VALUE_ORDER) {
        val c = value.child(n) ?: continue
        val content = c.content
        if (content.isNullOrEmpty() || n in NUMERIC_CONTENT && content.toDoubleOrNull() == 0.0) return ""
        return content.trim()
    }
    return null
}

private val UI_KINDS = listOf("barcode", "button", "checkButton", "choiceList", "dateTimeEdit", "defaultUi", "imageEdit", "numericEdit", "passwordEdit", "signature", "textEdit")

/** The widget a field shows: its ui's child, or as pdf.js picks without one, by the number of items lists (none, one, two). */
fun uiKind(field: XfaNode): String {
    field.child("ui")?.children?.firstOrNull { it.name in UI_KINDS }?.let { return it.name }
    return when (field.children("items").size) { 0 -> "textEdit"; 1 -> "checkButton"; else -> "choiceList" }
}

internal fun itemTexts(items: XfaNode?): List<String?> = items?.children?.map { if (it.children.isEmpty()) it.content else it.text() }.orEmpty()

/** A check button's on and off values (CheckButton.$toHTML): the first items list's first two entries, or "on" and "off". */
fun checkValues(field: XfaNode): Pair<String, String> {
    val items = itemTexts(field.children("items").firstOrNull())
    return (items.getOrNull(0) ?: "on") to (items.getOrNull(1) ?: "off")
}

/** A field, a draw, and the node's path in the form as pdf.js's HTML names it (see golden/xfa-layout). */
class XfaItem(val kind: String, val path: String?, val node: XfaNode, val value: String?, val text: String?)

private val PATH_NODES = setOf("area", "draw", "exclGroup", "field", "subform")

/**
 * The fields and draws of the bound form in document order, with what pdf.js shows: a field's value as its input
 * has it (a check button's on or off value, a choice list's selected value or ""), a button's caption, a draw's text
 * with its whitespace collapsed.
 */
fun formItems(form: XfaNode): List<XfaItem> {
    val out = ArrayList<XfaItem>()
    val counters = HashMap<String, Int>()
    fun walk(n: XfaNode, parentPath: String?) {
        var here = parentPath
        val name = n.attr("name").orEmpty()
        val pathNode = n.ns == XfaNs.TEMPLATE && n.name in PATH_NODES && name.isNotEmpty()
        val path = if (pathNode) {
            val key = (parentPath?.let { "$it." } ?: "") + name
            val i = counters.getOrDefault(key, 0)
            counters[key] = i + 1
            "$key[$i]".also { here = it }
        } else null
        if (n.ns == XfaNs.TEMPLATE && n.name == "field") {
            val value = valueText(n.child("value"))
            when (uiKind(n)) {
                "checkButton" -> { val (on, off) = checkValues(n); out.add(XfaItem("field", path, n, if ((value.takeUnless { it.isNullOrEmpty() } ?: "off") == on) on else off, null)) }
                "choiceList" -> out.add(XfaItem("field", path, n, choiceValue(n, value.orEmpty()), null))
                "button" -> out.add(XfaItem("field", path, n, null, collapse(valueText(n.child("caption")?.child("value")).orEmpty())))
                // pdf.js's text of a field without an input: empty for these, as their HTML has no text.
                "signature", "imageEdit" -> out.add(XfaItem("field", path, n, null, ""))
                "barcode" -> out.add(XfaItem("field", path, n, null, null))
                else -> out.add(XfaItem("field", path, n, value.orEmpty(), null))
            }
            return
        }
        if (n.ns == XfaNs.TEMPLATE && n.name == "draw") {
            out.add(XfaItem("draw", path, n, null, collapse(valueText(n.child("value")).orEmpty())))
            return
        }
        // A page area's content is drawn on the page, outside the subforms around its pageSet.
        for (c in n.children) walk(c, if (n.ns == XfaNs.TEMPLATE && n.name == "pageSet") null else here)
    }
    walk(form, null)
    return out
}

// ChoiceList.$toHTML: the lists of displayed and saved texts; with one list they are the same.
private fun choiceLists(field: XfaNode): Pair<List<String?>, List<String?>>? {
    val lists = field.children("items")
    if (lists.isEmpty()) return null
    var shown = 0
    var save = 0
    if (lists.size == 2) {
        shown = lists[0].attr("save")?.trim()?.toIntOrNull()?.takeIf { it == 1 } ?: 0
        save = 1 - shown
    }
    return itemTexts(lists[shown]) to itemTexts(lists[save])
}

// The option whose saved value is the field's value is selected, else a hidden blank one.
private fun choiceValue(field: XfaNode, value: String): String {
    val (displayed, values) = choiceLists(field) ?: return ""
    for (i in displayed.indices) if (values.getOrNull(i) == value) return values[i].takeUnless { it.isNullOrEmpty() } ?: displayed[i].orEmpty()
    return ""
}

/**
 * A choice list's options as pdf.js lists them: displayed text and saved value (the text when it has none), after a
 * hidden blank one when none is the field's value: its text is " ", and with no value attribute its value is the
 * text collapsed, "".
 */
fun xfaChoiceOptions(field: XfaNode): List<Pair<String, String>> {
    val (displayed, values) = choiceLists(field) ?: return emptyList()
    val value = valueText(field.child("value")).orEmpty()
    val options = displayed.indices.map { i -> val text = displayed[i].orEmpty(); text to (values.getOrNull(i)?.takeUnless { it.isEmpty() } ?: text) }
    return if (displayed.indices.any { values.getOrNull(it) == value }) options else listOf(" " to "") + options
}

/** A field's caption text, whitespace collapsed; null without one. */
fun xfaCaptionText(n: XfaNode): String? = n.child("caption")?.child("value")?.let { valueText(it) }?.let { collapse(it) }

/** pdf.js's ariaLabel: the assist's speak text unless empty, else its toolTip; null without either. */
fun xfaAriaLabel(n: XfaNode): String? {
    val assist = n.child("assist") ?: return null
    assist.child("speak")?.content?.takeUnless { it.isEmpty() }?.let { return it }
    return assist.child("toolTip")?.content
}

private fun collapse(s: String) = s.replace(Regex("\\s+"), " ").trim()
