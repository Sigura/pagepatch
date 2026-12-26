package com.pagepatch.core.edit

import com.pagepatch.core.Color
import com.pagepatch.core.Rect
import com.pagepatch.core.PdfError
import com.pagepatch.core.json.Json
import com.pagepatch.core.model.TableDefinition
import com.pagepatch.core.model.parseTableSetup

/**
 * The edit operations of shared/ops.ts. `background` keeps the three states of the reference: absent (not
 * set), `null` (no fill) and a colour.
 */
sealed class EditOp {
    class ReplaceText(val elementId: String, val text: String, val overflow: String?) : EditOp()
    class AddTextBox(
        val id: String,
        val pageIndex: Int,
        val bbox: Rect,
        val text: String,
        val fontSize: Double,
        val fontFamily: String?,
        val color: Color?,
        val background: Background,
    ) : EditOp()
    class DeleteElement(val elementId: String) : EditOp()
    class MoveElement(val elementId: String, val dx: Double, val dy: Double, val width: Double?, val height: Double?, val background: Background) : EditOp()
    class SetTextStyle(val elementId: String, val color: Color?, val align: String?, val lineSpacing: Double?, val background: Background) : EditOp()
    class TableInsertRow(val tableId: String, val index: Int, val above: Boolean) : EditOp()
    class TableDeleteRow(val tableId: String, val index: Int) : EditOp()
    /** `shrink`: when the wider table would leave the page, the other columns narrow (else the op is rejected). */
    class TableInsertCol(val tableId: String, val index: Int, val left: Boolean, val shrink: Boolean) : EditOp()
    class TableDeleteCol(val tableId: String, val index: Int) : EditOp()
    class SetCellText(
        val tableId: String,
        val row: Int,
        val col: Int,
        val text: String,
        val fontFamily: String?,
        val fontSize: Double?,
        val color: Color?,
        val background: Background,
    ) : EditOp()
    /** Table setup confirmed in the Table tool, in original-page coordinates. */
    class DefineTable(val pageIndex: Int, val definition: TableDefinition) : EditOp()
    class ResizeTable(val tableId: String, val rowHeights: List<Double>?, val colWidths: List<Double>?) : EditOp()
    /**
     * Output arrangement (the last one wins): `order` lists edit page indices with a rotation to add; `blanks` are
     * appended to the edit document from the original page count on, an empty page or a copy of an earlier page.
     */
    class ArrangePages(val order: List<ArrangedPage>, val blanks: List<Blank>) : EditOp()
    class ArrangedPage(val page: Int, val rotate: Int?)
    sealed class Blank {
        class Empty(val width: Double, val height: Double) : Blank()
        class Copy(val page: Int) : Blank()
    }
    /** How the flow adds pages past the last one: `copy` repeats its header and footer bands, `empty` doesn't. */
    class SetPageFlow(val newPages: String, val pageNumbers: String?) : EditOp()
    class TableContinuation(val tableId: String, val repeatHeader: Boolean) : EditOp()
    /** Ink lines (y ranges outside tables, top first) and paper colour of a scanned page, in original coordinates. */
    class ScanLayout(val pageIndex: Int, val lines: List<Pair<Double, Double>>, val paper: Color) : EditOp()
    /** Rotates a tilted scan by `angle` degrees about the crop box centre over a `paper` fill; applied before analysis. */
    class DeskewPage(val pageIndex: Int, val angle: Double, val paper: Color) : EditOp()
    /** An AcroForm field's new value: text, a check box's on/off, a radio button's state, a choice or a list of choices. Not in the web editor. */
    class FillField(val name: String, val value: Json) : EditOp()
    /**
     * M12: a drawn (`ink`) or picked (`image`) signature in a signature field (`field`) or at `rect` on a page. The last op
     * of an `id` wins. Not in the web editor.
     */
    class PlaceSignature(
        val id: String, val field: String?, val pageIndex: Int?, val rect: Rect?,
        val ink: com.pagepatch.core.forms.SignatureInk?, val image: com.pagepatch.core.forms.SignatureImage?,
    ) : EditOp()
    class RemoveSignature(val id: String) : EditOp()
    /** Every form field burnt into its page's content and removed. */
    object FlattenForm : EditOp()
    class Other(val type: String) : EditOp()

    sealed class Background {
        object Unset : Background()
        object None : Background()
        class Fill(val color: Color) : Background()
    }

    companion object {
        fun parse(j: Json): EditOp {
            val o = j.obj
            fun str(k: String) = o.getValue(k).str
            fun strOrNull(k: String) = (o[k] as? Json.Str)?.value
            fun numOrNull(k: String) = (o[k] as? Json.Num)?.value
            fun int(k: String) = o.getValue(k).num.toInt()
            fun color(v: Json?) = (v as? Json.Obj)?.let { c -> Color(c.obj.getValue("space").str, c.obj.getValue("values").arr.map { it.num }) }
            fun background(): Background = when (val v = o["background"]) {
                null -> Background.Unset
                Json.Null -> Background.None
                else -> Background.Fill(color(v)!!)
            }
            return when (val type = str("type")) {
                "replaceText" -> ReplaceText(str("elementId"), str("text"), strOrNull("overflow"))
                "fillField" -> FillField(str("name"), o.getValue("value"))
                "placeSignature" -> {
                    val r = (o["rect"] as? Json.Obj)?.obj
                    val ink = (o["ink"] as? Json.Obj)?.obj?.let { k ->
                        com.pagepatch.core.forms.SignatureInk(
                            k.getValue("width").num, k.getValue("height").num, k.getValue("lineWidth").num,
                            k.getValue("color").arr.map { it.num }, k.getValue("strokes").arr.map { s -> s.arr.map { it.num } },
                        )
                    }
                    val image = (o["image"] as? Json.Obj)?.obj?.let { m ->
                        com.pagepatch.core.forms.SignatureImage(
                            m.getValue("format").str, java.util.Base64.getDecoder().decode(m.getValue("data").str), (m["whiteToTransparent"] as? Json.Bool)?.value == true,
                        )
                    }
                    val id = str("id")
                    if ((ink == null) == (image == null)) throw PdfError(PdfError.Code.INVALID_EDIT, "placeSignature $id needs either ink or an image")
                    if (strOrNull("field") == null && (r == null || o["pageIndex"] == null)) throw PdfError(PdfError.Code.INVALID_EDIT, "placeSignature $id needs a field or a page and a rect")
                    if (ink != null && (ink.width <= 0 || ink.height <= 0 || ink.color.size != 3 || ink.strokes.any { it.size < 2 || it.size % 2 != 0 })) {
                        throw PdfError(PdfError.Code.INVALID_EDIT, "placeSignature $id: the ink has an unknown shape")
                    }
                    PlaceSignature(
                        id, strOrNull("field"), (o["pageIndex"] as? Json.Num)?.value?.toInt(),
                        r?.let { Rect(it.getValue("x0").num, it.getValue("y0").num, it.getValue("x1").num, it.getValue("y1").num) }, ink, image,
                    )
                }
                "removeSignature" -> RemoveSignature(str("id"))
                "flattenForm" -> FlattenForm
                "addTextBox" -> {
                    val b = o.getValue("bbox").obj
                    AddTextBox(
                        str("id"), o.getValue("pageIndex").num.toInt(),
                        Rect(b.getValue("x0").num, b.getValue("y0").num, b.getValue("x1").num, b.getValue("y1").num),
                        str("text"), o.getValue("fontSize").num, strOrNull("fontFamily"), color(o["color"]), background(),
                    )
                }
                "deleteElement" -> DeleteElement(str("elementId"))
                "moveElement" -> MoveElement(str("elementId"), o.getValue("dx").num, o.getValue("dy").num, numOrNull("width"), numOrNull("height"), background())
                "setTextStyle" -> SetTextStyle(str("elementId"), color(o["color"]), strOrNull("align"), numOrNull("lineSpacing"), background())
                "tableInsertRow" -> TableInsertRow(str("tableId"), int("index"), str("position") == "above")
                "tableDeleteRow" -> TableDeleteRow(str("tableId"), int("index"))
                "tableInsertCol" -> TableInsertCol(str("tableId"), int("index"), str("position") == "left", strOrNull("fit") == "shrink")
                "tableDeleteCol" -> TableDeleteCol(str("tableId"), int("index"))
                "setCellText" -> SetCellText(str("tableId"), int("row"), int("col"), str("text"), strOrNull("fontFamily"), numOrNull("fontSize"), color(o["color"]), background())
                "defineTable" -> {
                    val setup = parseTableSetup(j) ?: throw PdfError(PdfError.Code.INVALID_EDIT, "defineTable ${str("tableId")}: the setup has an unknown shape")
                    DefineTable(int("pageIndex"), TableDefinition(str("tableId"), setup))
                }
                "resizeTable" -> ResizeTable(str("tableId"), (o["rowHeights"] as? Json.Arr)?.items?.map { it.num }, (o["colWidths"] as? Json.Arr)?.items?.map { it.num })
                "arrangePages" -> ArrangePages(
                    o.getValue("order").arr.map { e -> ArrangedPage(e.obj.getValue("page").num.toInt(), (e.obj["rotate"] as? Json.Num)?.value?.toInt()) },
                    o.getValue("blanks").arr.map { b ->
                        val c = b.obj["copy"]
                        if (c != null) Blank.Copy(c.num.toInt()) else Blank.Empty(b.obj.getValue("width").num, b.obj.getValue("height").num)
                    },
                )
                "setPageFlow" -> SetPageFlow(str("newPages"), strOrNull("pageNumbers"))
                "tableContinuation" -> TableContinuation(str("tableId"), (o.getValue("repeatHeader") as Json.Bool).value)
                "scanLayout" -> ScanLayout(int("pageIndex"), o.getValue("lines").arr.map { it.obj.getValue("y0").num to it.obj.getValue("y1").num }, color(o["paper"])!!)
                "deskewPage" -> DeskewPage(int("pageIndex"), o.getValue("angle").num, color(o["paper"])!!)
                else -> Other(type)
            }
        }
    }
}

/** shared's displayOrder: the arrangement's pages (those below `base`), then pages added by the flow. */
fun displayOrder(arrange: EditOp.ArrangePages?, pageCount: Int, base: Int): List<Int> {
    val all = (0 until pageCount).toList()
    if (arrange == null) return all
    return arrange.order.map { it.page }.filter { it < base } + all.drop(base)
}
