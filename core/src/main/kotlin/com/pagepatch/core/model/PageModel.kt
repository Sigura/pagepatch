package com.pagepatch.core.model

import com.pagepatch.core.Color
import com.pagepatch.core.Matrix
import com.pagepatch.core.Rect
import com.pagepatch.core.json.Json

/**
 * The page model of shared/model.ts and the table types of shared/tableMesh.ts. `toJson` writes the keys
 * in the order the reference engine builds its objects, so the JSON matches golden/models.
 */
fun num(v: Double) = Json.Num(v)
fun num(v: Int) = Json.Num(v.toDouble())
fun nums(v: List<Double>) = Json.Arr(v.map { Json.Num(it) })
fun nums(v: DoubleArray) = Json.Arr(v.map { Json.Num(it) })
fun Rect.toJson() = Json.obj("x0" to num(x0), "y0" to num(y0), "x1" to num(x1), "y1" to num(y1))
fun Color.toJson() = Json.obj("space" to Json.Str(space), "values" to nums(values))
fun Color?.toJsonOrNull(): Json = this?.toJson() ?: Json.Null

/** `{ space, values }` copy of a colour, as the reference engine's `color()` helper makes it. */
fun plainColor(c: Color) = Color(c.space, c.values)

data class ContentRef(val streamId: String, val opStart: Int, val opEnd: Int) {
    fun toJson() = Json.obj("streamId" to Json.Str(streamId), "opStart" to num(opStart), "opEnd" to num(opEnd))
}

class TextRun(
    val id: String,
    val pageIndex: Int,
    val text: String,
    val bbox: Rect,
    val fontRef: String,
    val fontName: String,
    val fontSize: Double,
    val color: Color,
    val matrix: Matrix,
    val charSpacing: Double,
    val wordSpacing: Double,
    val horizontalScale: Double,
    val decodable: Boolean,
    val contentStreamRef: ContentRef,
) {
    fun toJson() = Json.obj(
        "id" to Json.Str(id), "pageIndex" to num(pageIndex), "text" to Json.Str(text), "bbox" to bbox.toJson(),
        "fontRef" to Json.Str(fontRef), "fontName" to Json.Str(fontName), "fontSize" to num(fontSize), "color" to color.toJson(),
        "matrix" to nums(matrix), "charSpacing" to num(charSpacing), "wordSpacing" to num(wordSpacing),
        "horizontalScale" to num(horizontalScale), "decodable" to Json.Bool(decodable), "contentStreamRef" to contentStreamRef.toJson(),
    )
}

class TextBox(val id: String, val runs: List<TextRun>, val bbox: Rect, val lineHeight: Double, val align: String, val text: String) {
    fun toJson() = Json.obj(
        "id" to Json.Str(id), "runs" to Json.Arr(runs.map { it.toJson() }), "bbox" to bbox.toJson(),
        "lineHeight" to num(lineHeight), "align" to Json.Str(align), "text" to Json.Str(text),
    )
}

class BorderStyle(val width: Double, val color: Color) {
    fun toJson() = Json.obj("width" to num(width), "color" to color.toJson())
}

class Row(val index: Int, val y0: Double, val y1: Double)
class Col(val index: Int, val x0: Double, val x1: Double)

class MinSize(val width: Double, val height: Double)

class Cell(
    val row: Int,
    val col: Int,
    val bbox: Rect,
    val text: String,
    val runIds: List<String>,
    val fill: Color?,
    val rowSpan: Int? = null,
    val colSpan: Int? = null,
    val covered: Boolean? = null,
    val runBoxes: List<Rect>? = null,
    val images: List<Rect>? = null,
    val minSize: MinSize? = null,
) {
    // Key order of buildTable's object literal: runBoxes, then images/minSize, then the spans.
    fun toJson() = Json.obj(
        "row" to num(row), "col" to num(col), "bbox" to bbox.toJson(), "text" to Json.Str(text),
        "runIds" to Json.Arr(runIds.map { Json.Str(it) }), "fill" to fill.toJsonOrNull(),
        "covered" to covered?.let { Json.Bool(it) },
        "runBoxes" to runBoxes?.let { l -> Json.Arr(l.map { it.toJson() }) },
        "images" to images?.let { l -> Json.Arr(l.map { it.toJson() }) },
        "minSize" to minSize?.let { Json.obj("width" to num(it.width), "height" to num(it.height)) },
        "rowSpan" to rowSpan?.let { num(it) }, "colSpan" to colSpan?.let { num(it) },
    )
}

class BorderStroke(val offset: Double, val width: Double, val color: Color) {
    fun toJson() = Json.obj("offset" to num(offset), "width" to num(width), "color" to color.toJson())
}

/** Roles and junction types keep their first-seen order, like the reference's object records. */
class TablePattern(
    val edges: LinkedHashMap<String, List<BorderStroke>>,
    val junctions: LinkedHashMap<String, Boolean>,
    val zebra: List<List<Color?>>?,
) {
    fun toJson() = Json.obj(
        "edges" to Json.Obj(LinkedHashMap(edges.mapValues { (_, v) -> Json.Arr(v.map { it.toJson() }) })),
        "junctions" to Json.Obj(LinkedHashMap(junctions.mapValues { (_, v) -> Json.obj("flagged" to Json.Bool(v)) })),
        "zebra" to (zebra?.let { z -> Json.Arr(z.map { row -> Json.Arr(row.map { it.toJsonOrNull() }) }) } ?: Json.Null),
    )
}

class Table(
    val id: String,
    val pageIndex: Int,
    val bbox: Rect,
    val rows: List<Row>,
    val cols: List<Col>,
    val cells: List<Cell>,
    val borderStyle: BorderStyle?,
    val bordered: Boolean,
    val confidence: Double,
    val setup: TableSetup? = null,
    var pattern: TablePattern? = null,
) {
    fun toJson() = Json.obj(
        "id" to Json.Str(id), "pageIndex" to num(pageIndex), "bbox" to bbox.toJson(),
        "rows" to Json.Arr(rows.map { Json.obj("index" to num(it.index), "y0" to num(it.y0), "y1" to num(it.y1)) }),
        "cols" to Json.Arr(cols.map { Json.obj("index" to num(it.index), "x0" to num(it.x0), "x1" to num(it.x1)) }),
        "cells" to Json.Arr(cells.map { it.toJson() }),
        "borderStyle" to (borderStyle?.toJson() ?: Json.Null), "bordered" to Json.Bool(bordered), "confidence" to num(confidence),
        "setup" to setup?.toJson(), "pattern" to pattern?.toJson(),
    )
}

class Background(val bbox: Rect, val color: Color?) {
    fun toJson() = Json.obj("bbox" to bbox.toJson(), "color" to color.toJsonOrNull())
}

class Ruling(val dir: Char, val pos: Double, val a: Double, val b: Double, val width: Double) {
    fun toJson() = Json.obj("dir" to Json.Str(dir.toString()), "pos" to num(pos), "a" to num(a), "b" to num(b), "width" to num(width))
}

data class Point(val x: Double, val y: Double) {
    fun toJson() = Json.obj("x" to num(x), "y" to num(y))
}

class PageModel(
    val pageIndex: Int,
    val width: Double,
    val height: Double,
    val rotate: Double,
    val view: Rect,
    val textBoxes: List<TextBox>,
    val tables: List<Table>,
    val backgrounds: List<Background>,
    val rulings: List<Ruling>,
    val junctions: List<Point>,
    val editable: Boolean,
    val warnings: List<String>,
    /** Page added by the flow after the last original page. */
    val added: Boolean? = null,
    /** Areas holding content that flowed in from earlier pages. */
    val flowIn: List<Rect>? = null,
    /** Where the content in flowIn comes from: page `src`, its band y0..y1 (this page's coordinates) drawn shifted by `dy`. */
    val flowFrom: List<FlowFrom>? = null,
) {
    fun toJson() = Json.obj(
        "pageIndex" to num(pageIndex), "width" to num(width), "height" to num(height), "rotate" to num(rotate),
        "view" to view.toJson(), "textBoxes" to Json.Arr(textBoxes.map { it.toJson() }), "tables" to Json.Arr(tables.map { it.toJson() }),
        "backgrounds" to Json.Arr(backgrounds.map { it.toJson() }), "rulings" to Json.Arr(rulings.map { it.toJson() }),
        "junctions" to Json.Arr(junctions.map { it.toJson() }), "editable" to Json.Bool(editable),
        "warnings" to Json.Arr(warnings.map { Json.Str(it) }),
        "added" to added?.let { Json.Bool(it) },
        // The reference builds these as {x0, x1, y0, y1}.
        "flowIn" to flowIn?.let { l -> Json.Arr(l.map { Json.obj("x0" to num(it.x0), "x1" to num(it.x1), "y0" to num(it.y0), "y1" to num(it.y1)) }) },
        "flowFrom" to flowFrom?.let { l -> Json.Arr(l.map { Json.obj("src" to num(it.src), "y0" to num(it.y0), "y1" to num(it.y1), "dy" to num(it.dy)) }) },
    )
}

class FlowFrom(val src: Int, val y0: Double, val y1: Double, val dy: Double)
