package com.pagepatch.core.xfa

import com.pagepatch.core.Goldens
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

/** M13 step 1: the template bound to its data gives every field the value, and every draw the text, pdf.js shows. */
class XfaBindTest {
    companion object {
        /** M16: values that differ from pdf.js's because pdf.js ignores pictures. `due`'s data picture reads its data, 15.04.2026, as a date. */
        val NOT_PDFJS = mapOf("pictures[0].page1[0].due[0]" to "2026-04-15")
    }

    private val fixtures = Json.parse(File(Goldens.root, "scripts/golden-cases.json").readText()).obj.getValue("xfaLayout").obj.getValue("fixtures").arr.map { it.str }

    /** Named items as path → shown value (or text); a page-area draw repeats on every page with the same one. Unnamed draws as their texts in order. */
    private fun golden(fixture: String): Pair<Map<String, String?>, List<String?>> {
        val pages = Json.parse(File(Goldens.root, "golden/xfa-layout/${fixture.removeSuffix(".pdf")}.json").readText()).obj.getValue("pages").arr
        val named = LinkedHashMap<String, String?>()
        val unnamed = ArrayList<String?>()
        for (p in pages) for (it in p.obj.getValue("items").arr) {
            val o = it.obj
            val path = (o["path"] as? Json.Str)?.value
            val shown = NOT_PDFJS[path] ?: (o["value"] ?: o["text"])?.let { v -> (v as? Json.Str)?.value }
            if (path == null) unnamed.add(shown) else {
                if (path in named) assertEquals("$fixture $path", named[path], shown)
                named[path] = shown
            }
        }
        return named to unnamed
    }

    @Test fun theScriptsOfTheTemplateAreListedByLanguageAndTrigger() {
        fun scripts(name: String) = xfaScripts(parseXfa(xfaPackets(loadPdf(Goldens.fixture(name).readBytes()).doc)!!)!!).map { "${it.language} ${it.trigger} ${it.owner}" }
        assertEquals(listOf("FormCalc calculate total"), scripts("xfa-flow"))
        assertEquals(listOf("FormCalc validate age", "FormCalc initialize address", "JavaScript click send"), scripts("xfa-position"))
        for (f in listOf("xfa-table", "xfa-rich", "xfa-dynamic", "xfa-hybrid")) assertEquals(f, emptyList<String>(), scripts(f))
    }

    /** M15: a setProperty with an attribute target sets the attribute from the data, which pdf.js's HTML doesn't show. */
    @Test fun setPropertySetsAnAttributeFromTheData() {
        val form = loadXfaForm(loadPdf(Goldens.fixture("xfa-extras").readBytes()).doc)!!
        assertEquals(emptyList<String>(), form.warnings)
        val member = formItems(form.form).single { it.path == "extras[0].page1[0].member[0]" }.node
        assertEquals("right", member.child("para")!!.attr("hAlign"))
        assertEquals("Member name", xfaCaptionText(member))
    }

    @Test fun boundValuesAndTextsAreWhatPdfJsShows() {
        for (f in fixtures) {
            val form = loadXfaForm(loadPdf(Goldens.fixture(f.removeSuffix(".pdf")).readBytes()).doc)
            assertNotNull(f, form)
            assertEquals(f, emptyList<String>(), form!!.warnings)
            val items = formItems(form.form)
            val (named, unnamed) = golden(f)
            val ours = items.filter { it.path != null }.associate { it.path!! to (it.value ?: it.text) }
            val diff = (named.keys + ours.keys).filter { named[it] != ours[it] || it !in named || it !in ours }.map { "$it: pdf.js ${if (it in named) named[it] else "-"}, ours ${if (it in ours) ours[it] else "-"}" }
            assertEquals(f, emptyList<String>(), diff)
            assertEquals(f, unnamed, items.filter { it.path == null }.map { it.value ?: it.text })
        }
    }
}
