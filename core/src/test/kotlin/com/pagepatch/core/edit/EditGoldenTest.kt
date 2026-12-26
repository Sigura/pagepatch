package com.pagepatch.core.edit

import com.pagepatch.core.Goldens
import com.pagepatch.core.TestFonts
import com.pagepatch.core.json.Json
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.core.pdf.PdfDocument
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** The M3 gate on golden/edits: the output bytes equal the reference's, and so do the reports, warnings and page models. */
class EditGoldenTest {
    /** The output bytes equal the reference's, embedded subsets included; the re-analysed page models are compared too. */
    private fun check(name: String) {
        val golden = Json.parse(File(Goldens.root, "golden/edits/$name.json").readText())
        val fixture = golden.obj.getValue("fixture").str
        val ops = golden.obj.getValue("ops")
        val goldenPdf = File(Goldens.root, "golden/edits/$name.pdf").readBytes()
        val r = applyEdits(File(Goldens.root, "fixtures/$fixture").readBytes(), ops.arr.map { EditOp.parse(it) }, TestFonts, now = { lastModified(goldenPdf) })
        assertNull(Goldens.firstDiff(name, Json.parse(r.toJson(fixture, ops).stringify()), golden))
        assertArrayEquals("$name.pdf", goldenPdf, r.bytes)
        fun models(b: ByteArray) = Json.parse(Json.Arr(analyzeDocument(PdfDocument.load(b)).map { it.model.toJson() }).stringify())
        assertNull(Goldens.firstDiff("$name re-analysed", models(r.bytes), models(goldenPdf)))
    }

    /** The time the reference wrote next to its stored table models (/LastModified), so the bytes can match. */
    private fun lastModified(pdf: ByteArray): Long {
        val m = Regex("/LastModified \\(D:(\\d{14})Z\\)").find(String(pdf, Charsets.ISO_8859_1)) ?: return 0
        return java.time.LocalDateTime.parse(m.groupValues[1], java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss")).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
    }

    @Test fun s1Latin() = check("s1-latin")
    @Test fun moveBox() = check("move-box")
    @Test fun deleteBox() = check("delete-box")
    @Test fun textStyle() = check("text-style")
    @Test fun s1Cyrillic() = check("s1-cyrillic")
    @Test fun s1Turkish() = check("s1-turkish")
    @Test fun s1TrueType() = check("s1-truetype")
    @Test fun s2LatinCyrillic() = check("s2-latin-cyrillic")
    @Test fun addText() = check("add-text")
    @Test fun type1CffText() = check("type1-cff-text")
    @Test fun tableInsertRow() = check("table-insert-row")
    @Test fun tableDeleteCol() = check("table-delete-col")
    @Test fun zebraRows() = check("zebra-rows")
    @Test fun imageTableLongCell() = check("image-table-long-cell")
    @Test fun scannedTableRows() = check("scanned-table-rows")
    @Test fun scannedTableRotated() = check("scanned-table-rotated")
    @Test fun scannedTableFills() = check("scanned-table-fills")
    @Test fun scannedInkWrap() = check("scanned-ink-wrap")
    @Test fun scannedShrinkCol() = check("scanned-shrink-col")
    @Test fun scannedTableDelete() = check("scanned-table-delete")
    @Test fun defineBorderless() = check("define-borderless")
    @Test fun defineBelowGrowing() = check("define-below-growing")
    @Test fun arrangePages() = check("arrange-pages")
    @Test fun pagingPush() = check("paging-push")
    @Test fun pagingNewPageCopy() = check("paging-new-page-copy")
    @Test fun pagingNewPageEmpty() = check("paging-new-page-empty")
    @Test fun pagingPageNumbersOmit() = check("paging-page-numbers-omit")
    @Test fun pagingRepeatHeader() = check("paging-repeat-header")
    @Test fun pagingScan() = check("paging-scan")
    @Test fun deskewPage() = check("deskew-page")
    @Test fun deskewTable() = check("deskew-table")
}
