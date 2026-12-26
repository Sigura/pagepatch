package com.pagepatch.core.model

import com.pagepatch.core.Goldens
import com.pagepatch.core.pdf.PdfDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Port of model.test.ts. Its defineTable test needs applyEdits and comes with the edits (M3). */
class ModelTest {
    private fun boxesOf(name: String, page: Int = 0) = analyzeDocument(PdfDocument.load(Goldens.fixture(name).readBytes()))[page]

    @Test
    fun groupsStandard14TextIntoParagraphsWithOpMapping() {
        val p = boxesOf("latin-standard14")
        assertEquals(
            listOf(
                "Quarterly Report",
                "The quick brown fox jumps over the lazy dog.\nSales grew by 12% compared to last year.\nAll figures are in thousands of euros.",
                "Times Roman paragraph: café, naïve, résumé.\nSecond line of the serif paragraph.",
            ),
            p.model.textBoxes.map { it.text },
        )
        val run = p.model.textBoxes[0].runs[0]
        assertEquals("Helvetica-Bold", run.fontName)
        assertEquals("page:0", run.contentStreamRef.streamId)
        assertTrue(Regex("^(Tj|TJ)$").matches(p.interp.streams["page:0"]!!.content.ops[run.contentStreamRef.opStart].op))
    }

    @Test
    fun decodesSubsetType0FontsThroughToUnicode() {
        assertEquals("Привет, мир! Это проверка редактора.\nСъешь же ещё этих мягких французских булок.", boxesOf("cyrillic-subset").model.textBoxes[1].text)
        assertEquals("Şişli'de ılık bir gün geçirdik.\nİğdır, Çanakkale ve Muğla şehirleri.", boxesOf("turkish-subset").model.textBoxes[1].text)
    }

    @Test
    fun handlesSimpleTrueTypeWithWinAnsiQuoteTjAndTc() {
        val p = boxesOf("simple-truetype")
        assertEquals("First line of a paragraph with two show operators.\nSecond line via the quote operator.Kerned TJ array", p.model.textBoxes[1].text)
        val blue = p.model.textBoxes[2].runs[0]
        assertEquals("rgb", blue.color.space)
        assertEquals(listOf(0.0, 0.0, 1.0), blue.color.values)
        assertEquals(1.0, blue.charSpacing, 0.0)
    }

    @Test
    fun marksScannedPagesAsNotEditable() {
        val p = boxesOf("scanned")
        assertFalse(p.model.editable)
        assertTrue(p.model.warnings.joinToString(",").contains("Scanned page"))
    }

    @Test
    fun extractsJunctionsAndChecksBorderBandsOnTablePdf() {
        val model = boxesOf("table").model
        val t = model.tables[0]
        val ys = listOf(t.rows[0].y1) + t.rows.map { it.y0 }
        val xs = listOf(t.cols[0].x0) + t.cols.map { it.x1 }
        // 5 row lines × 5 column lines, every crossing and corner.
        assertEquals(25, model.junctions.size)
        for (y in ys) for (x in xs) assertTrue(model.junctions.any { Math.abs(it.x - x) < 0.01 && Math.abs(it.y - y) < 0.01 })

        val mesh = meshFromGrid(ys, xs, model.junctions, 4.0)
        assertEquals(emptyList<Pair<Int, Int>>(), unsnappedVertices(mesh))
        val width = t.borderStyle!!.width
        assertEquals(0.8, width, 0.0005)
        assertTrue(bandCheck(mesh, model.rulings, width).all { it.status == "ok" })
        // A band thinner than the drawn border doesn't cover it.
        assertTrue(bandCheck(mesh, model.rulings, 0.4).all { it.status == "off" })
        // A vertex dragged 2 pt off its junction: only the four edges meeting there fail.
        val v = mesh.vertices.map { row -> row.map { it.copy() }.toMutableList() }
        v[2][2] = MeshVertex(v[2][2].x + 2, v[2][2].y - 2, false)
        val bad = bandCheck(Mesh(v, emptyList()), model.rulings, width).filter { it.status != "ok" }
        assertEquals(listOf("h2,1", "h2,2", "v1,2", "v2,2"), bad.map { "${it.dir}${it.row},${it.col}" }.sorted())
        assertTrue(bad.all { it.status == "off" })
        // Merging two cells drops the edge between them and hides no corner vertex.
        val merged = mergeCells(mesh, 3, 0, 3, 1)
        assertFalse(bandCheck(merged, model.rulings, width).any { it.dir == 'v' && it.row == 3 && it.col == 1 })
        assertEquals(emptyList<Pair<Int, Int>>(), unsnappedVertices(merged))
    }
}
