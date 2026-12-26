package com.pagepatch.core.viewer

import com.pagepatch.core.Goldens
import com.pagepatch.core.json.Json
import com.pagepatch.core.pdf.PdfDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Page labels, the outline and links equal pdf.js's in golden/viewer for every fixture. */
class NavigationGoldenTest {
    private fun num(v: Double?) = if (v == null) Json.Null else Json.Num(v)

    private fun outlineJson(items: List<OutlineItem>): Json = Json.Arr(items.map {
        Json.obj("title" to Json.Str(it.title), "pageIndex" to num(it.target.dest?.pageIndex?.toDouble()), "url" to (it.target.url?.let(Json::Str) ?: Json.Null), "items" to outlineJson(it.items))
    })

    private fun actual(nav: Navigation, pageCount: Int): Json = Json.obj(
        "numPages" to Json.Num(pageCount.toDouble()),
        "pageLabels" to (nav.pageLabels?.let { l -> Json.Arr(l.map(Json::Str)) } ?: Json.Null),
        // viewer.mjs writes a missing outline as [].
        "outline" to outlineJson(nav.outline.orEmpty()),
        "pages" to Json.Arr((0 until pageCount).map { i ->
            Json.obj("pageIndex" to Json.Num(i.toDouble()), "links" to Json.Arr(nav.links(i).map { l ->
                Json.obj("rect" to Json.Arr(l.rect.map(Json::Num)), "url" to (l.target.url?.let(Json::Str) ?: Json.Null), "pageIndex" to num(l.target.dest?.pageIndex?.toDouble()))
            }))
        }),
    )

    /** The golden without what this port does not produce yet: the pdf.js version and the text items. */
    private fun expected(name: String): Json {
        val g = Goldens.viewer(name).obj
        return Json.obj(
            "numPages" to g.getValue("numPages"),
            "pageLabels" to g.getValue("pageLabels"),
            "outline" to g.getValue("outline"),
            "pages" to Json.Arr(g.getValue("pages").arr.map { p -> Json.obj("pageIndex" to p.obj.getValue("pageIndex"), "links" to p.obj.getValue("links")) }),
        )
    }

    @Test
    fun navigationMatchesGoldens() {
        val failures = ArrayList<String>()
        for (f in Goldens.fixtures()) {
            val name = f.nameWithoutExtension
            val doc = PdfDocument.load(f.readBytes())
            val diff = Goldens.firstDiff(name, Json.parse(actual(Navigation(doc), doc.pages().size).stringify()), expected(name))
            println("$name: ${diff ?: "ok"}")
            if (diff != null) failures.add(diff)
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun merged300HasItsOutline() {
        val nav = Navigation(PdfDocument.load(Goldens.fixture("merged-300").readBytes()))
        fun count(items: List<OutlineItem>): Int = items.sumOf { 1 + count(it.items) }
        assertEquals(185, count(nav.outline!!))
        assertTrue(nav.outline!!.all { it.target.dest != null })
    }

    @Test
    fun labelledHasRomanAndPrefixedLabels() {
        val nav = Navigation(PdfDocument.load(Goldens.fixture("labelled").readBytes()))
        assertEquals(listOf("i", "ii", "A-1", "A-2"), nav.pageLabels)
    }
}
