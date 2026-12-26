package com.pagepatch.core.pixels

import com.pagepatch.core.Color
import com.pagepatch.core.Goldens
import com.pagepatch.core.Rect
import com.pagepatch.core.json.Json
import com.pagepatch.core.model.toJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

/**
 * The M6 gate for the pixel algorithms: on the pdf.js renders in golden/renders, the port gives the results the web
 * editor's rasterGrid.ts gives (golden/pixels, written by scripts/goldens/pixels.mts) within TOLERANCE.
 */
class PixelGoldenTest {
    /** Page coordinates and colour values may differ by this much (pt, or 0..1 per channel); counts must be equal. */
    private val tolerance = 1e-9
    private val scale = 4.0

    private fun matrix(view: Rect) = doubleArrayOf(scale, 0.0, 0.0, -scale, -scale * view.x0, scale * view.y1)
    private fun apply(m: DoubleArray, x: Double, y: Double) = doubleArrayOf(x * m[0] + y * m[2] + m[4], x * m[1] + y * m[3] + m[5])
    // pdf.js's Util.applyInverseTransform, as pixels.mts uses it.
    private fun applyInverse(m: DoubleArray, x: Double, y: Double): DoubleArray {
        val d = m[0] * m[3] - m[1] * m[2]
        return doubleArrayOf((x * m[3] - y * m[2] + m[2] * m[5] - m[4] * m[3]) / d, (-x * m[1] + y * m[0] + m[4] * m[1] - m[5] * m[0]) / d)
    }
    private fun toCss(m: DoubleArray, r: Rect): DoubleArray {
        val a = apply(m, r.x0, r.y0)
        val c = apply(m, r.x1, r.y1)
        return doubleArrayOf(Math.min(a[0], c[0]), Math.min(a[1], c[1]), Math.abs(c[0] - a[0]), Math.abs(c[1] - a[1]))
    }

    private class Cut(val l: Int, val t: Int, val region: Region, val toPx: (Rect) -> Rect)

    /** `rect` of the page cut from the full render, as pixels.mts cuts it. */
    private fun cut(page: Pixels, m: DoubleArray, rect: Rect): Cut {
        val css = toCss(m, rect)
        val l = Math.floor(css[0]).toInt()
        val t = Math.floor(css[1]).toInt()
        val w = Math.ceil(css[0] + css[2]).toInt() - l
        val h = Math.ceil(css[1] + css[3]).toInt() - t
        val data = IntArray(w * h)
        for (y in 0 until h) System.arraycopy(page.data, (t + y) * page.width + l, data, y * w, w)
        val toPx = { q: Rect ->
            val c = toCss(m, q)
            Rect(c[0] - l, c[1] - t, c[0] + c[2] - l, c[1] + c[3] - t)
        }
        return Cut(l, t, Region(Pixels(data, w, h)) { x, y -> applyInverse(m, l + x + 0.5, t + y + 0.5) }, toPx)
    }

    private fun rect(j: Json) = j.obj.let { Rect(it.getValue("x0").num, it.getValue("y0").num, it.getValue("x1").num, it.getValue("y1").num) }

    /** Equal as JSON, numbers within the tolerance. */
    private fun diff(path: String, a: Json, b: Json): String? {
        if (a is Json.Num && b is Json.Num) return if (Math.abs(a.value - b.value) <= tolerance) null else "$path: ${a.value} != ${b.value}"
        if (a is Json.Obj && b is Json.Obj) {
            if (a.fields.keys != b.fields.keys) return "$path: keys ${a.fields.keys} != ${b.fields.keys}"
            for ((k, v) in a.fields) diff("$path.$k", v, b.fields.getValue(k))?.let { return it }
            return null
        }
        if (a is Json.Arr && b is Json.Arr) {
            if (a.items.size != b.items.size) return "$path: length ${a.items.size} != ${b.items.size}"
            for (i in a.items.indices) diff("$path[$i]", a.items[i], b.items[i])?.let { return it }
            return null
        }
        return if (a == b) null else "$path: ${a.stringify().take(120)} != ${b.stringify().take(120)}"
    }

    private fun num(v: Double?) = v?.let { Json.Num(it) } ?: Json.Null
    private fun color(c: Color?): Json = c?.toJson() ?: Json.Null

    private fun check(render: String) {
        val golden = Json.parse(File(Goldens.root, "golden/pixels/$render.json").readText())
        val fixture = render.substringBeforeLast("-p")
        val view = rect(Json.parse(File(Goldens.root, "golden/models/$fixture.json").readText()).obj.getValue("pages").arr[0].obj.getValue("view"))
        val png = ImageIO.read(File(Goldens.root, "golden/renders/$render.png"))
        val page = Pixels(png.getRGB(0, 0, png.width, png.height, null, 0, png.width), png.width, png.height)
        val m = matrix(view)
        val whole = cut(page, m, view)
        val layout = scanLayout(whole.region, scale)
        val fields = linkedMapOf<String, Json?>(
            "threshold" to num(pageInkThreshold(page)),
            "skew" to num(detectSkew(page)),
            "layout" to (layout?.let { l -> Json.obj("lines" to Json.Arr(l.lines.map { Json.obj("y1" to Json.Num(it.y1), "y0" to Json.Num(it.y0)) }), "paper" to color(l.paper)) } ?: Json.Null),
        )
        golden.obj["lines"]?.let { g ->
            val crop = g.obj.getValue("crop").obj
            val pad = Rect(56.0, 562.0, 544.0, 704.0)
            val lines = cut(page, m, pad)
            assertEquals(crop.getValue("l").num.toInt(), lines.l)
            assertEquals(crop.getValue("t").num.toInt(), lines.t)
            val px = lines.toPx(pad)
            val minLen = Math.max(8.0, (30 * (px.x1 - px.x0)) / (pad.x1 - pad.x0))
            val found = detectLines(lines.region, minLen)
            fields["lines"] = Json.obj(
                "crop" to g.obj.getValue("crop"), "minLen" to Json.Num(minLen),
                "rulings" to Json.Arr(found.rulings.map { it.toJson() }), "junctions" to Json.Arr(found.junctions.map { it.toJson() }),
            )
        }
        golden.obj["look"]?.let { g ->
            val cells = g.obj.getValue("cells").arr.map { row -> row.arr.map { rect(it) } }
            val band = 1.5 / 2 + Math.max(1.0, 1.5 / 2)
            val look = cut(page, m, Rect(60 - band, 566 - band, 540 + band, 700 + band))
            val res = measureLook(look.region, look.toPx, cells)!!
            fields["look"] = Json.obj(
                "crop" to g.obj.getValue("crop"), "cells" to g.obj.getValue("cells"),
                "paper" to color(res.paper), "ink" to res.ink?.toJson(),
                "fills" to Json.Arr(res.fills.map { row -> Json.Arr(row.map { color(it) }) }),
                "inkBoxes" to Json.Arr(res.inkBoxes.map { row -> Json.Arr(row.map { it?.toJson() ?: Json.Null }) }),
            )
        }
        val ours = Json.obj(*fields.map { it.key to it.value }.toTypedArray())
        assertNull(diff(render, Json.parse(ours.stringify()), golden))
    }

    /** The Table tool on the scanned table: the borders found in the render give the grid the golden cases define. */
    @Test fun setupDraftOfAScannedTable() {
        val bytes = File(Goldens.root, "fixtures/scanned-table.pdf").readBytes()
        val model = com.pagepatch.core.model.analyzeDocument(com.pagepatch.core.pdf.PdfDocument.load(bytes))[0].model
        val png = ImageIO.read(File(Goldens.root, "golden/renders/scanned-table-p1.png"))
        val page = Pixels(png.getRGB(0, 0, png.width, png.height, null, 0, png.width), png.width, png.height)
        val m = matrix(model.view)
        val d = com.pagepatch.core.edit.setupDraft(model, Rect(60.0, 566.0, 540.0, 700.0), null, "t-new", { r -> cut(page, m, r).let { com.pagepatch.core.edit.RegionPixels(it.region, it.toPx) } })
        assertEquals(5, d.rows)
        assertEquals(4, d.cols)
        assertEquals(1.5, d.borderWidth, 0.0)
        val g = d.grid!!
        listOf(700.0, 670.0, 644.0, 618.0, 592.0, 566.0).zip(g.ys).forEach { (a, b) -> assertEquals(a, b, 0.5) }
        listOf(60.0, 200.0, 330.0, 450.0, 540.0).zip(g.xs).forEach { (a, b) -> assertEquals(a, b, 0.5) }
    }

    @Test fun scanned() = check("scanned-p1")
    @Test fun scannedTable() = check("scanned-table-p1")
    @Test fun scannedTableRotated() = check("scanned-table-rotated-p1")
    @Test fun scannedTableSkewed() = check("scanned-table-skewed-p1")
    @Test fun pagedScan() = check("paged-scan-p1")
    @Test fun pagedScanJpeg() = check("paged-scan-jpeg-p1")
}
