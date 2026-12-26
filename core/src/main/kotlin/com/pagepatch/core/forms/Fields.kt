package com.pagepatch.core.forms

import com.pagepatch.core.json.Json
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.PdfString

enum class FieldType(val pdfJs: String) { TEXT("text"), CHECKBOX("checkbox"), RADIO("radiobutton"), COMBO("combobox"), LIST("listbox") }

/** One option of a combo or list box: what is stored in /V, and what is shown. */
class ChoiceItem(val exportValue: String, val displayValue: String)

/** A widget annotation of a field: where it is drawn, and for a check box or radio button the name of its "on" state. */
class Widget(val ref: PdfRef?, val dict: PdfDict, val pageIndex: Int, val rect: DoubleArray, val onState: String?)

/**
 * A terminal AcroForm field with its inherited entries resolved. `value` is the text, the selected option, or
 * the state name of a check box or radio group ("Off" when none); `values` the selection of a list box.
 */
class FormField(
    val name: String,
    val type: FieldType,
    /** The field dictionary that holds /V (the widget itself when they are merged). */
    val dict: PdfDict,
    val ref: PdfRef?,
    val value: String?,
    val values: List<String>,
    val defaultValue: String?,
    val flags: Int,
    val maxLength: Int,
    val items: List<ChoiceItem>,
    val defaultAppearance: String?,
    val quadding: Int,
    val widgets: List<Widget>,
) {
    val readOnly get() = flags and READ_ONLY != 0
    val required get() = flags and REQUIRED != 0
    val multiline get() = type == FieldType.TEXT && flags and MULTILINE != 0
    val password get() = type == FieldType.TEXT && flags and PASSWORD != 0
    /** As pdf.js has it: a comb needs a /MaxLen and a plain single-line field. */
    val comb get() = type == FieldType.TEXT && flags and COMB != 0 && !multiline && !password && flags and FILE_SELECT == 0 && maxLength != 0
    /** A combo box that also takes a typed value. */
    val editableChoice get() = type == FieldType.COMBO && flags and EDIT != 0
    val multiSelect get() = type == FieldType.LIST && flags and MULTI_SELECT != 0

    /** The entries pdf.js's `getFieldObjects` gives for each widget of the field, that this app reads too. */
    fun toPdfJs(): List<Json> = widgets.map { w ->
        val common = arrayOf(
            "editable" to Json.Bool(!readOnly),
            "name" to Json.Str(name),
            "rect" to Json.Arr(w.rect.map { Json.Num(it) }),
            "type" to Json.Str(type.pdfJs),
        )
        when (type) {
            FieldType.TEXT -> Json.obj(
                "value" to Json.Str(value.orEmpty()), "defaultValue" to Json.Str(defaultValue.orEmpty()),
                "multiline" to Json.Bool(multiline), "charLimit" to Json.Num(maxLength.toDouble()), "comb" to Json.Bool(comb), *common,
            )
            FieldType.CHECKBOX, FieldType.RADIO -> Json.obj(
                "value" to Json.Str(value ?: OFF), "defaultValue" to Json.Str(defaultValue ?: OFF), "exportValues" to Json.Str(w.onState.orEmpty()), *common,
            )
            FieldType.COMBO, FieldType.LIST -> Json.obj(
                "value" to (if (values.size == 1) Json.Str(values[0]) else Json.Arr(values.map { Json.Str(it) })),
                "defaultValue" to (defaultValue?.let { Json.Str(it) } ?: Json.Null), *common,
                "numItems" to Json.Num(values.size.toDouble()), "multipleSelection" to Json.Bool(multiSelect),
                "items" to Json.Arr(items.map { Json.obj("exportValue" to Json.Str(it.exportValue), "displayValue" to Json.Str(it.displayValue)) }),
            )
        }
    }

    companion object {
        const val OFF = "Off"
        const val READ_ONLY = 1
        const val REQUIRED = 1 shl 1
        const val MULTILINE = 1 shl 12
        const val PASSWORD = 1 shl 13
        const val RADIO_FLAG = 1 shl 15
        const val PUSHBUTTON = 1 shl 16
        const val COMBO_FLAG = 1 shl 17
        const val EDIT = 1 shl 18
        const val FILE_SELECT = 1 shl 20
        const val MULTI_SELECT = 1 shl 21
        const val COMB = 1 shl 24
    }
}

/**
 * What the reader leaves out, so a report can say so: push buttons, signature fields, scripts, XFA. `xfaOnly`: a
 * dynamic XFA form, with no AcroForm widget to fill and the form only in the XFA template.
 */
class FormInfo(val fields: List<FormField>, val skipped: List<String>, val scripted: List<String>, val xfa: Boolean, val xfaOnly: Boolean = false)

/** The fillable fields of the document's AcroForm, in the file's order (the /Fields tree, depth first). */
fun readFields(doc: PdfDocument): FormInfo {
    val ctx = doc.context
    val form = doc.catalog.lookup("AcroForm") as? PdfDict ?: return FormInfo(emptyList(), emptyList(), emptyList(), false)
    val pageOf = HashMap<PdfRef, Int>()
    doc.pages().forEachIndexed { i, p -> (p.node.lookup("Annots") as? PdfArray)?.items?.forEach { if (it is PdfRef) pageOf[it] = i } }
    val pageRefs = doc.pages().map { it.ref }
    val formDa = text(form.lookup("DA"))
    val formQ = (form.lookup("Q") as? PdfNumber)?.value?.toInt() ?: 0
    val out = ArrayList<FormField>()
    val skipped = ArrayList<String>()
    val scripted = ArrayList<String>()
    val seen = HashSet<PdfObject>()

    fun widget(ref: PdfRef?, d: PdfDict): Widget? {
        val r = (d.lookup("Rect") as? PdfArray)?.let { a -> DoubleArray(4) { (a.lookup(it) as? PdfNumber)?.value ?: 0.0 } } ?: return null
        val rect = doubleArrayOf(minOf(r[0], r[2]), minOf(r[1], r[3]), maxOf(r[0], r[2]), maxOf(r[1], r[3]))
        val page = ref?.let { pageOf[it] } ?: (d.get("P") as? PdfRef)?.let { pageRefs.indexOf(it) }?.takeIf { it >= 0 } ?: return null
        val normal = ((d.lookup("AP") as? PdfDict)?.lookup("N") as? PdfDict)
        val on = normal?.keys()?.map { it.decodeText() }?.firstOrNull { it != FormField.OFF }
        return Widget(ref, d, page, rect, on)
    }

    fun visit(obj: PdfObject?, parentName: String?, inherited: Map<String, PdfObject>) {
        val ref = obj as? PdfRef
        val d = ctx.lookup(obj) as? PdfDict ?: return
        if (!seen.add(d)) return
        val partial = text(d.lookup("T"))
        val name = listOfNotNull(parentName, partial).joinToString(".").ifEmpty { null }
        val here = HashMap(inherited)
        for (k in INHERITED) d.get(k)?.let { here[k] = it }
        val kids = (d.lookup("Kids") as? PdfArray)?.items.orEmpty()
        // Kids with their own /T are fields; kids without are this field's widgets.
        val fieldKids = kids.filter { (ctx.lookup(it) as? PdfDict)?.has(PdfName.of("T")) == true }
        if (fieldKids.isNotEmpty()) {
            for (k in fieldKids) visit(k, name, here)
            return
        }
        name ?: return
        if ((d.lookup("AA") as? PdfDict) != null || kids.any { ((ctx.lookup(it) as? PdfDict)?.lookup("AA") as? PdfDict) != null }) scripted.add(name)
        val flags = (ctx.lookup(here["Ff"]) as? PdfNumber)?.value?.toInt() ?: 0
        val ft = (ctx.lookup(here["FT"]) as? PdfName)?.decodeText()
        val type = when (ft) {
            "Tx" -> FieldType.TEXT
            "Btn" -> when {
                flags and FormField.PUSHBUTTON != 0 -> null
                flags and FormField.RADIO_FLAG != 0 -> FieldType.RADIO
                else -> FieldType.CHECKBOX
            }
            "Ch" -> if (flags and FormField.COMBO_FLAG != 0) FieldType.COMBO else FieldType.LIST
            else -> null
        }
        if (type == null) { skipped.add(name); return }
        val widgets = (if (kids.isEmpty()) listOf(ref to d) else kids.map { (it as? PdfRef) to ctx.lookup(it) as? PdfDict })
            .mapNotNull { (r, w) -> w?.let { widget(r, it) } }
        val v = ctx.lookup(here["V"])
        val values = when (v) {
            is PdfArray -> v.items.mapNotNull { text(ctx.lookup(it)) }
            null -> emptyList()
            else -> listOfNotNull(text(v))
        }
        val items = (ctx.lookup(here["Opt"]) as? PdfArray)?.items.orEmpty().mapNotNull { o ->
            when (val e = ctx.lookup(o)) {
                is PdfArray -> if (e.size() >= 2) ChoiceItem(text(e.lookup(0)).orEmpty(), text(e.lookup(1)).orEmpty()) else null
                else -> text(e)?.let { ChoiceItem(it, it) }
            }
        }
        out.add(
            FormField(
                name, type, d, ref,
                value = values.firstOrNull(), values = values,
                defaultValue = ctx.lookup(here["DV"])?.let { text(it) },
                flags = flags,
                maxLength = (ctx.lookup(here["MaxLen"]) as? PdfNumber)?.value?.toInt() ?: 0,
                items = items,
                defaultAppearance = text(ctx.lookup(here["DA"])) ?: formDa,
                quadding = (ctx.lookup(here["Q"]) as? PdfNumber)?.value?.toInt() ?: formQ,
                widgets = widgets,
            ),
        )
    }

    for (f in (form.lookup("Fields") as? PdfArray)?.items.orEmpty()) visit(f, null, emptyMap())
    val xfa = form.lookup("XFA")
    val template = when (xfa) {
        is PdfArray -> (0 until xfa.size() - 1 step 2).any { text(xfa.lookup(it)) == "template" }
        else -> xfa is PdfStream
    }
    return FormInfo(out, skipped, scripted, xfa != null, xfaOnly = template && out.none { it.widgets.isNotEmpty() })
}

private val INHERITED = listOf("FT", "Ff", "V", "DV", "DA", "Q", "MaxLen", "Opt")

internal fun text(o: PdfObject?): String? = when (o) {
    is PdfString -> o.decodeText()
    is PdfHexString -> o.decodeText()
    is PdfName -> o.decodeText()
    else -> null
}

/** The widget of a fillable field under a point of a page (user space), `slop` points around it for small ones. */
fun widgetAt(fields: List<FormField>, pageIndex: Int, x: Double, y: Double, slop: Double): Pair<FormField, Widget>? {
    var best: Pair<FormField, Widget>? = null
    var bestDist = Double.MAX_VALUE
    for (f in fields) for (w in f.widgets) {
        if (w.pageIndex != pageIndex) continue
        val r = w.rect
        val dx = maxOf(r[0] - x, 0.0, x - r[2])
        val dy = maxOf(r[1] - y, 0.0, y - r[3])
        val d = maxOf(dx, dy)
        if (d <= slop && d < bestDist) { best = f to w; bestDist = d }
    }
    return best
}

/** Tab order: the next (or previous) fillable field in the file's order after `name`, wrapping; read-only fields are skipped. */
fun stepField(fields: List<FormField>, name: String?, back: Boolean): FormField? {
    val list = fields.filter { !it.readOnly && it.widgets.isNotEmpty() }
    if (list.isEmpty()) return null
    val i = list.indexOfFirst { it.name == name }
    if (i < 0) return if (back) list.last() else list.first()
    return list[(i + (if (back) -1 else 1) + list.size) % list.size]
}

/** The op that fills a field: text, true/false for a check box, a state name for a radio button, a choice or a list of them. */
fun fillOp(name: String, value: Json): Json = Json.obj("type" to Json.Str("fillField"), "name" to Json.Str(name), "value" to value)
