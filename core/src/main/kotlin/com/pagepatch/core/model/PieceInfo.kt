package com.pagepatch.core.model

import com.pagepatch.core.Color
import com.pagepatch.core.Rect
import com.pagepatch.core.json.Json
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfPage
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfString
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.getDict
import com.pagepatch.core.pdf.streamBytes

/** Port of model/pieceInfo.ts. */
private const val APP = "PDFToolkit"

/** `{ tableId, bbox, setup, pattern? }`, as applyEdits lists a page's tables. */
fun StoredTable.toJson() = Json.obj("tableId" to Json.Str(tableId), "bbox" to bbox.toJson(), "setup" to setup.toJson(), "pattern" to pattern?.toJson())

/** `D:YYYYMMDDHHmmSSZ` of `Date.toISOString()`. */
fun pdfDate(epochMillis: Long): String =
    java.time.format.DateTimeFormatter.ofPattern("'D:'yyyyMMddHHmmss'Z'").withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.ofEpochMilli(epochMillis))

/**
 * Writes (or with an empty list, removes) the page's table models. /LastModified is required next to /PieceInfo data;
 * `now` is its value (`pdfDate`).
 */
fun writeStoredTables(doc: PdfDocument, page: PdfPage, tables: List<StoredTable>, now: String, flate: (ByteArray) -> ByteArray) {
    val pieceInfo = getDict(page.node, "PieceInfo")
    if (tables.isEmpty()) {
        pieceInfo?.delete(PdfName.of(APP))
        if (pieceInfo != null && pieceInfo.keys().isEmpty()) page.node.delete(PdfName.of("PieceInfo"))
        return
    }
    val ctx = doc.context
    val date = PdfString(now)
    val text = Json.obj("version" to Json.Num(1.0), "tables" to Json.Arr(tables.map { it.toJson() })).stringify()
    // pdf-lib's typedArrayFor: one byte per UTF-16 code unit.
    val bytes = ByteArray(text.length) { text[it].code.toByte() }
    val stream = PdfRawStream(ctx.dict("Filter" to PdfName.of("FlateDecode")), flate(bytes))
    val data = ctx.dict()
    data.set("LastModified", date)
    data.set("Private", ctx.register(stream))
    val target = pieceInfo ?: ctx.dict()
    target.set(APP, data)
    if (pieceInfo == null) page.node.set("PieceInfo", target)
    page.node.set("LastModified", date)
}

class StoredTables(val tables: List<StoredTable>, val warning: String? = null)

/** Table models saved in the page's /PieceInfo, or a warning when the data is there but unreadable. */
fun readStoredTables(page: PdfPage): StoredTables {
    val priv = getDict(getDict(page.node, "PieceInfo"), APP)?.lookup("Private") ?: return StoredTables(emptyList())
    if (priv !is PdfStream) return StoredTables(emptyList(), "Stored table model (/PieceInfo) is not a stream; ignored")
    val json = try {
        // TextDecoder: UTF-8 with replacement characters, a leading BOM dropped.
        Json.parse(String(streamBytes(priv), Charsets.UTF_8).removePrefix("\uFEFF"))
    } catch (e: IllegalArgumentException) {
        return StoredTables(emptyList(), "Stored table model (/PieceInfo) is not valid JSON (${e.message}); ignored")
    }
    val tables = try {
        StoredShape.tables(json)
    } catch (e: ShapeError) {
        return StoredTables(emptyList(), "Stored table model (/PieceInfo) has an unknown shape; ignored")
    }
    return StoredTables(tables)
}

private class ShapeError : RuntimeException()

/** A table setup as TableSetupSchema reads it (a defineTable op), or null when its shape is wrong. */
fun parseTableSetup(j: Json): TableSetup? = try {
    StoredShape.setup(j, keepOrder = true)
} catch (e: ShapeError) {
    null
}

/** StoredTablesSchema's checks (zod 3): wrong types, bounds or enum values reject the whole model; unknown keys are dropped. */
private object StoredShape {
    private val SPACES = setOf("gray", "rgb", "cmyk", "other")
    private val ORIGINS = setOf("vector", "raster", "mixed")
    private val ROLES = setOf("outerTop", "headerSeparator", "bodyRow", "outerBottom", "outerLeft", "innerVertical", "outerRight")
    private val JUNCTIONS = setOf("cornerTL", "cornerTR", "cornerBL", "cornerBR", "teeTop", "teeBottom", "teeLeft", "teeRight", "cross")

    private fun fail(): Nothing = throw ShapeError()
    private fun check(ok: Boolean) { if (!ok) fail() }

    private fun obj(j: Json?): Map<String, Json> = (j as? Json.Obj)?.fields ?: fail()
    private fun arr(j: Json?, min: Int = 0, max: Int = Int.MAX_VALUE): List<Json> =
        ((j as? Json.Arr)?.items ?: fail()).also { check(it.size in min..max) }
    private fun number(j: Json?): Double = (j as? Json.Num)?.value?.takeUnless { it.isNaN() } ?: fail()
    private fun finite(j: Json?): Double = number(j).also { check(!it.isInfinite()) }
    private fun int(j: Json?, min: Int): Int = number(j).also { check(it == Math.floor(it) && !it.isInfinite() && it >= min) }.toInt()
    private fun str(j: Json?): String = (j as? Json.Str)?.value ?: fail()
    private fun bool(j: Json?): Boolean = (j as? Json.Bool)?.value ?: fail()
    private fun <T> optional(j: Json?, f: (Json) -> T): T? = if (j == null) null else f(j)
    private fun <T> nullable(j: Json?, f: (Json) -> T): T? = if (j is Json.Null) null else f(j ?: fail())

    private fun color(j: Json?): Color {
        val o = obj(j)
        val space = str(o["space"]).also { check(it in SPACES) }
        return Color(space, arr(o["values"]).map { number(it) })
    }

    private fun rect(j: Json?): Rect {
        val o = obj(j)
        return Rect(number(o["x0"]), number(o["y0"]), number(o["x1"]), number(o["y1"]))
    }

    private fun positive(j: Json?) = number(j).also { check(it > 0) }

    private val SETUP_KEYS = listOf("vertices", "spans", "borderWidth", "headerRows", "origin", "raster")
    private val RASTER_KEYS = listOf("paper", "ink", "fills", "inkBoxes")

    private fun raster(j: Json, keepOrder: Boolean): RasterLook {
        val o = obj(j)
        return RasterLook(
            paper = color(o["paper"]),
            ink = optional(o["ink"]) { color(it) },
            fills = optional(o["fills"]) { f -> arr(f, max = 500).map { row -> arr(row, max = 200).map { c -> nullable(c) { color(it) } } } },
            inkBoxes = optional(o["inkBoxes"]) { f ->
                arr(f, max = 500).map { row ->
                    arr(row, max = 200).map { c ->
                        nullable(c) {
                            val b = obj(it)
                            InkBox(number(b["x0"]), number(b["y0"]), number(b["x1"]), number(b["y1"]), positive(b["line"]), positive(b["ascent"]))
                        }
                    }
                }
            },
            keys = if (keepOrder) o.keys.filter { it in RASTER_KEYS } else null,
        )
    }

    /** `keepOrder`: the key order of `j` (an op as the reference gets it), not zod's schema order. */
    fun setup(j: Json?, keepOrder: Boolean = false): TableSetup {
        val o = obj(j)
        val vertices = arr(o["vertices"], 2, 501).map { row ->
            arr(row, 2, 201).map { v ->
                val p = obj(v)
                MeshVertex(finite(p["x"]), finite(p["y"]), bool(p["snapped"]))
            }
        }
        val spans = arr(o["spans"], max = 10_000).map { s ->
            val p = obj(s)
            CellSpan(int(p["row"], 0), int(p["col"], 0), int(p["rowSpan"], 1), int(p["colSpan"], 1))
        }
        val borderWidth = finite(o["borderWidth"]).also { check(it in 0.0..50.0) }
        val headerRows = int(o["headerRows"], 0)
        val origin = str(o["origin"]).also { check(it in ORIGINS) }
        return TableSetup(vertices, spans, borderWidth, headerRows, origin, optional(o["raster"]) { raster(it, keepOrder) }, if (keepOrder) o.keys.filter { it in SETUP_KEYS } else null)
    }

    private fun pattern(j: Json): TablePattern {
        val o = obj(j)
        val edges = LinkedHashMap<String, List<BorderStroke>>()
        for ((k, v) in obj(o["edges"])) {
            check(k in ROLES)
            edges[k] = arr(v).map { s ->
                val p = obj(s)
                BorderStroke(number(p["offset"]), number(p["width"]), color(p["color"]))
            }
        }
        val junctions = LinkedHashMap<String, Boolean>()
        for ((k, v) in obj(o["junctions"])) {
            check(k in JUNCTIONS)
            junctions[k] = bool(obj(v)["flagged"])
        }
        val zebra = nullable(o["zebra"]) { z -> arr(z).map { row -> arr(row).map { c -> nullable(c) { color(it) } } } }
        return TablePattern(edges, junctions, zebra)
    }

    fun tables(j: Json): List<StoredTable> {
        val o = obj(j)
        check(o["version"] == Json.Num(1.0))
        return arr(o["tables"]).map { t ->
            val p = obj(t)
            StoredTable(str(p["tableId"]), rect(p["bbox"]), setup(p["setup"]), optional(p["pattern"]) { pattern(it) })
        }
    }
}
