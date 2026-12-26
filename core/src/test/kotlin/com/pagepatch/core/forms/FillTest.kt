package com.pagepatch.core.forms

import com.pagepatch.core.Goldens
import com.pagepatch.core.TestFonts
import com.pagepatch.core.edit.EditOp
import com.pagepatch.core.edit.applyEdits
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The M11 gate in core: filling every field of forms.pdf gives the values pdf.js reads from its own filled copy. */
class FillTest {
    private val original = Goldens.fixture("forms").readBytes()
    private val fill = Json.parse(File(Goldens.root, "scripts/golden-cases.json").readText()).obj.getValue("forms").obj.getValue("fill").obj

    private fun op(name: String, value: Json) = EditOp.parse(Json.obj("type" to Json.Str("fillField"), "name" to Json.Str(name), "value" to value))

    private fun values(bytes: ByteArray) = readFields(loadPdf(bytes).doc).fields.associate { f -> f.name to f.toPdfJs().map { it.obj.getValue("value") } }

    @Test fun fillingEveryFieldSavesWhatPdfJsSavesAsAnIncrementalUpdate() {
        val r = applyEdits(original, fill.map { (k, v) -> op(k, v) }, TestFonts)
        assertArrayEquals(original, r.bytes.copyOf(original.size))
        assertTrue(r.bytes.size > original.size)
        val golden = Json.parse(File(Goldens.root, "golden/forms/filled.fields.json").readText()).obj.mapValues { (_, l) -> l.arr.map { it.obj.getValue("value") } }
        assertEquals(golden, values(r.bytes))
        // Noto Sans in the file is a subset made for "Київ": the new city falls back to a bundled face, and says so.
        assertEquals(listOf("city"), r.fieldFallbacks.map { it.name })
        assertTrue(r.fieldFallbacks.single().substitute, r.fieldFallbacks.single().substitute!!.startsWith("NotoSans"))
        assertTrue(r.warnings.joinToString(), r.warnings.any { it.startsWith("Field \"city\"") })
    }

    @Test fun theLastFillOfAFieldWinsAndAnEmptyListChangesNothing() {
        val r = applyEdits(original, listOf(op("name", Json.Str("First")), op("name", Json.Str("Second"))), TestFonts)
        assertEquals(listOf(Json.Str("Second")), values(r.bytes)["name"])
        assertArrayEquals(original, applyEdits(original, emptyList(), TestFonts).bytes)
    }

    @Test fun aCombFieldKeepsItsMaxLengthAndCheckBoxesToggleTheirState() {
        val r = applyEdits(original, listOf(op("code", Json.Str("ABCDEFGH")), op("agree", Json.Bool(true)), op("agree", Json.Bool(false)), op("newsletter", Json.Bool(false))), TestFonts)
        val v = values(r.bytes)
        assertEquals(listOf(Json.Str("ABCDEF")), v["code"])
        assertEquals(listOf(Json.Str("Off")), v["agree"])
        assertEquals(listOf(Json.Str("Off")), v["newsletter"])
        val widgets = readFields(loadPdf(r.bytes).doc).fields.first { it.name == "newsletter" }.widgets
        assertEquals("Off", (widgets.single().dict.lookup("AS") as com.pagepatch.core.pdf.PdfName).decodeText())
    }

    @Test fun aReadOnlyFieldOrAnUnknownOptionIsRefused() {
        for (o in listOf(op("member", Json.Str("x")), op("size", Json.Str("9")), op("color", Json.Str("Pink")), op("nope", Json.Str("x")))) {
            val e = runCatching { applyEdits(original, listOf(o), TestFonts) }.exceptionOrNull()
            assertEquals(com.pagepatch.core.PdfError.Code.INVALID_EDIT, (e as com.pagepatch.core.PdfError).code)
        }
        assertNull(runCatching { applyEdits(original, listOf(op("country", Json.Str("Narnia"))), TestFonts) }.exceptionOrNull())
    }
}
