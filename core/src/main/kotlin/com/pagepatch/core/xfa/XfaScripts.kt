package com.pagepatch.core.xfa

import java.util.IdentityHashMap

/** A field whose validate script failed: its name in the in-memory form, its caption, and the form's message for it. */
class XfaInvalid(val name: String, val caption: String?, val message: String?)

/**
 * What the form's scripts did: the final value of every field or exclGroup a script set, the fields that fail their
 * validate scripts, and the scripts that stopped with an error.
 */
class XfaScriptRun(val values: Map<XfaNode, String>, val invalid: List<XfaInvalid>, val warnings: List<String>)

private const val CALCULATE_PASSES = 10
private val FORMCALC_TYPES = setOf("", "application/x-formcalc")
private val NAMED = setOf("area", "draw", "exclGroup", "field", "subform", "subformSet", "pageSet", "pageArea", "contentArea")
private val VALUE_PROPERTIES = setOf("rawValue", "value", "formattedValue")
private val NUMBER_CONTENT = setOf("integer", "decimal", "float", "boolean")

/** A script runs here when it is FormCalc and a calculate, a validate or an initialize event of a dynamic XFA form. */
fun XfaScript.runsHere(dynamicXfa: Boolean) =
    dynamicXfa && language == "FormCalc" && (trigger == "calculate" || trigger == "validate" || trigger == "initialize")

private fun formCalc(holder: XfaNode?): String? {
    val s = holder?.child("script") ?: return null
    if (s.attr("contentType").orEmpty() !in FORMCALC_TYPES) return null
    return s.text().takeUnless { it.isBlank() }
}

/**
 * Runs the FormCalc scripts of a bound dynamic XFA form on its form nodes: the initialize events (when
 * [initialize]), then the [fills] (form node → value, as [xfaFormFills] gives them), then every calculate script
 * again until no value changes (at most 10 passes), then the validate scripts and validate pictures of the fields
 * that have a value.
 * JavaScript and other events don't run. [names] gives a field's name in the in-memory form.
 */
fun runXfaScripts(form: XfaForm, fills: Map<XfaNode, String>, initialize: Boolean, names: (XfaNode) -> String?): XfaScriptRun {
    val warnings = ArrayList<String>()
    val touched = IdentityHashMap<XfaNode, Unit>()
    val calculates = ArrayList<Pair<XfaNode, String>>()
    val validates = ArrayList<Pair<XfaNode, String>>()
    val pictureTests = ArrayList<XfaNode>()
    val inits = ArrayList<Pair<XfaNode, String>>()
    fun walk(n: XfaNode) {
        if (n.ns == XfaNs.TEMPLATE && n.name in NAMED) {
            formCalc(n.child("calculate"))?.let { calculates.add(n to it) }
            formCalc(n.child("validate"))?.let { validates.add(n to it) }
            if (n.name == "field" && xfaPictures(n).validate != null) pictureTests.add(n)
            for (e in n.children("event")) if (e.attr("activity") == "initialize") formCalc(e)?.let { inits.add(n to it) }
        }
        if (n.ns == XfaNs.TEMPLATE && n.name in setOf("field", "draw")) return
        for (c in n.children) walk(c)
    }
    walk(form.form)

    fun run(owner: XfaNode, src: String, what: String): Fc? = try {
        FormCalc(XfaHost(form, owner) { touched[it] = Unit }).run(src)
    } catch (e: FormCalcError) {
        warnings.add("The $what script of ${owner.attr("name") ?: owner.name} stopped: ${e.message}")
        null
    }

    if (initialize) for ((owner, src) in inits) run(owner, src, "initialize")
    for ((node, v) in fills) setValue(node, v)
    var stable = false
    for (pass in 0 until CALCULATE_PASSES) {
        var changed = false
        for ((owner, src) in calculates) {
            val v = run(owner, src, "calculate") ?: continue
            val text = fcText(v)
            if (owner.name == "field" || owner.name == "exclGroup") {
                if (rawText(owner) != text) { setValue(owner, text); changed = true }
                touched[owner] = Unit
            }
        }
        if (!changed) { stable = true; break }
    }
    if (!stable) warnings.add("The calculations didn't settle after $CALCULATE_PASSES passes")

    val invalid = ArrayList<XfaInvalid>()
    fun fail(owner: XfaNode, test: String) {
        val name = names(owner) ?: return
        if (invalid.any { it.name == name }) return
        val message = owner.child("validate")?.child("message")?.children("text")?.firstOrNull { it.attr("name") == test }?.text()?.trim()
        val caption = valueText(owner.child("caption")?.child("value"))?.trim()?.takeUnless { it.isEmpty() }
        invalid.add(XfaInvalid(name, caption, message?.takeUnless { it.isEmpty() }))
    }
    for ((owner, src) in validates) {
        if (owner.name != "field" || rawText(owner).isEmpty()) continue
        val v = run(owner, src, "validate") ?: continue
        if (v != Fc.Null && fcNum(v) == 0.0) fail(owner, "scriptTest")
    }
    // The validate picture: a value that it can't format fails.
    for (owner in pictureTests) if (!xfaPassesPicture(owner, rawText(owner), form.locales)) fail(owner, "formatTest")
    val values = IdentityHashMap<XfaNode, String>()
    for (n in touched.keys) values[n] = rawText(n)
    return XfaScriptRun(values, invalid, warnings)
}

/** A field's or exclGroup's value as written, untrimmed of nothing but its own content; "" without one. */
private fun rawText(n: XfaNode): String {
    val field = if (n.name == "exclGroup") n.children("field").firstOrNull() ?: return "" else n
    val v = field.child("value") ?: return ""
    v.child("exData")?.let { return it.text() }
    return v.children.firstOrNull()?.content.orEmpty()
}

private class XfaHost(private val form: XfaForm, private val owner: XfaNode, private val onSet: (XfaNode) -> Unit) : FcHost {
    override val locales get() = form.locales
    override val locale get() = xfaLocaleOf(owner)

    override fun resolve(steps: List<FcStep>): List<FcNode> {
        val first = steps[0]
        var nodes: List<XfaNode>
        var dataSide = false
        when (first.name) {
            "$" -> nodes = listOf(owner)
            "\$form" -> nodes = listOf(form.form)
            "\$data" -> { nodes = listOf(form.doc.data); dataSide = true }
            "\$record" -> { nodes = listOfNotNull(form.doc.data.children.firstOrNull()); dataSide = true }
            else -> {
                if (first.name.startsWith("$") || first.name == "!" || first.name == "xfa") throw FormCalcError("\"${first.name}\" isn't supported")
                nodes = emptyList()
                var scope: XfaNode? = owner
                while (scope != null && nodes.isEmpty()) {
                    nodes = pick(named(scope, first.name, false), first)
                    scope = scope.parent
                }
            }
        }
        if (first.name.startsWith("$") && (first.index != null || first.all)) throw FormCalcError("\"${first.name}\" can't take an index")
        for (step in steps.drop(1)) {
            if (step.name in VALUE_PROPERTIES && step == steps.last() && !dataSide) return nodes.map { node(it, dataSide, step.name == "formattedValue") }
            nodes = nodes.flatMap { n ->
                pick(when (step.kind) {
                    FcStepKind.CHILD -> if (dataSide) n.children(step.name) else named(n, step.name, false)
                    FcStepKind.DESCENDANT -> if (dataSide) descendants(n).filter { it.name == step.name } else named(n, step.name, true)
                    FcStepKind.CLASS -> n.children.filter { it.name == step.name }
                }, step)
            }
            if (nodes.isEmpty()) throw FormCalcError("\"${steps.joinToString(".") { it.name }}\" names nothing")
        }
        return nodes.map { node(it, dataSide) }
    }

    private fun pick(found: List<XfaNode>, step: FcStep): List<XfaNode> = when {
        step.all -> found
        else -> listOfNotNull(found.getOrNull(step.index ?: 0))
    }

    // Named template children, looking through unnamed containers (they're transparent to references).
    private fun named(n: XfaNode, name: String, deep: Boolean): List<XfaNode> {
        val out = ArrayList<XfaNode>()
        fun walk(x: XfaNode) {
            for (c in x.children) {
                if (c.ns != XfaNs.TEMPLATE || c.name !in NAMED) continue
                val cn = c.attr("name").orEmpty()
                if (cn == name) out.add(c)
                if (deep || cn.isEmpty()) walk(c)
            }
        }
        walk(n)
        return out
    }

    private fun descendants(n: XfaNode): List<XfaNode> = n.children.flatMap { listOf(it) + descendants(it) }

    // formattedValue reads the value through the field's display picture and sets it through its edit picture.
    private fun node(n: XfaNode, dataSide: Boolean, formatted: Boolean = false): FcNode = object : FcNode {
        override fun get(): Fc = when {
            dataSide -> n.dataValueText()?.let { Fc.Str(it) } ?: Fc.Null
            formatted && n.name == "field" -> rawText(n).takeUnless { it.isEmpty() }?.let { Fc.Str(xfaDisplayText(n, it, form.locales)) } ?: Fc.Null
            else -> value(n)
        }
        override fun set(v: Fc) {
            if (dataSide || (n.name != "field" && n.name != "exclGroup")) throw FormCalcError("Only a field's value can be set")
            setValue(n, if (formatted && n.name == "field") xfaInputValue(n, fcText(v), form.locales) else fcText(v))
            onSet(n)
        }
    }

    private fun value(n: XfaNode): Fc {
        if (n.name != "field" && n.name != "exclGroup" && n.name != "draw") return Fc.Null
        val text = rawText(n)
        if (text.isEmpty()) return Fc.Null
        val field = if (n.name == "exclGroup") n.children("field").firstOrNull() else n
        val numeric = field?.child("value")?.children?.firstOrNull()?.name in NUMBER_CONTENT || (n.name == "field" && uiKind(n) in setOf("numericEdit", "checkButton"))
        return if (numeric) text.trim().toDoubleOrNull()?.let { Fc.Num(it) } ?: Fc.Str(text) else Fc.Str(text)
    }
}

/** The fields and exclGroups of the bound form whose value a FormCalc calculate script sets: the user can't type into them. */
fun calculatedFields(form: XfaForm): Set<XfaNode> {
    val out = HashSet<XfaNode>()
    fun walk(n: XfaNode) {
        if (n.ns == XfaNs.TEMPLATE && (n.name == "field" || n.name == "exclGroup") && formCalc(n.child("calculate")) != null) out.add(n)
        for (c in n.children) walk(c)
    }
    walk(form.form)
    return out
}
