package com.pagepatch.core.viewer

import com.pagepatch.core.Goldens
import com.pagepatch.core.model.FontCache
import com.pagepatch.core.pdf.PdfDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Search and selection against pdf.js's text items in golden/viewer. An item's box is its baseline from
 * transform[4], transform[5] over `width`, with `height` as the font size; boxes agree within TOLERANCE points.
 */
class PageTextGoldenTest {
    private val fixtures = listOf("cyrillic-subset", "turkish-subset")

    private class Item(val str: String, val x: Double, val y: Double, val width: Double, val height: Double)

    private fun items(name: String): List<Item> = Goldens.viewer(name).obj.getValue("pages").arr[0].obj.getValue("text").arr
        .map { it.obj }.filter { it.getValue("str").str.isNotEmpty() }
        .map { val t = it.getValue("transform").arr; Item(it.getValue("str").str, t[4].num, t[5].num, it.getValue("width").num, it.getValue("height").num) }

    /** pdf.js's page text: items joined, an end of line where an item has hasEOL. */
    private fun goldenText(name: String): String = Goldens.viewer(name).obj.getValue("pages").arr[0].obj.getValue("text").arr
        .joinToString("") { it.obj.getValue("str").str + if (it.obj.getValue("hasEOL").bool) "\n" else "" }

    private fun page(name: String) = PageText.extract(PdfDocument.load(Goldens.fixture(name).readBytes()), 0, FontCache())

    private fun near(what: String, expected: Double, actual: Double) =
        assertTrue("$what: expected $expected, got $actual", Math.abs(expected - actual) <= TOLERANCE)

    private fun assertBox(label: String, it: Item, q: Quad) {
        val b = q.bounds
        near("$label x0", it.x, b.x0)
        near("$label x1", it.x + it.width, b.x1)
        assertTrue("$label baseline ${it.y} outside ${b.y0}..${b.y1}", it.y in b.y0..b.y1)
        // pdf.js items carry no ascent or descent: the box only has to span about one font size.
        assertTrue("$label height ${b.y1 - b.y0} for size ${it.height}", (b.y1 - b.y0) in it.height * 0.8..it.height * 1.5)
    }

    @Test
    fun pageTextAndLinesMatchPdfJs() {
        for (name in fixtures) {
            val page = page(name)
            assertEquals(name, goldenText(name), page.text)
            val items = items(name)
            assertEquals(name, items.size, page.lines.size)
            for ((it, line) in items.zip(page.lines)) {
                assertEquals(name, it.str, page.text.substring(line.start, line.end))
                near("$name '${it.str}' x", it.x, line.origin[0])
                near("$name '${it.str}' y", it.y, line.origin[1])
                near("$name '${it.str}' width", it.width, line.width)
                near("$name '${it.str}' size", it.height, line.size)
            }
        }
    }

    @Test
    fun findReturnsTheGoldenTextAndBoxes() {
        for (name in fixtures) {
            val page = page(name)
            for (it in items(name)) {
                val hits = page.find(it.str, matchCase = true, matchDiacritics = true)
                assertEquals("$name '${it.str}'", 1, hits.size)
                assertEquals(it.str, hits[0].text)
                assertEquals(1, hits[0].quads.size)
                assertBox("$name '${it.str}'", it, hits[0].quads[0])
            }
        }
    }

    @Test
    fun selectionBetweenTwoPointsCoversTheLine() {
        for (name in fixtures) {
            val page = page(name)
            for (it in items(name)) {
                val start = page.offsetAt(it.x - 3, it.y + it.height / 3)!!
                val end = page.offsetAt(it.x + it.width + 3, it.y + it.height / 3)!!
                val sel = page.range(start, end)
                assertEquals(it.str, sel.text)
                assertBox("$name selection '${it.str}'", it, sel.quads.single())
            }
        }
    }

    @Test
    fun aLongPressSelectsTheWordUnderIt() {
        val ru = page("cyrillic-subset")
        val at = ru.text.indexOf("редактора")
        assertEquals(at until at + "редактора".length, ru.wordAt(at + 3))
        // Right after the word, before its full stop, still picks the word.
        assertEquals(at until at + "редактора".length, ru.wordAt(at + "редактора".length))
        // Between the full stop and the line break there is no word.
        assertEquals(".\n", ru.text.substring(at + 9, at + 11))
        assertTrue(ru.wordAt(at + 10).isEmpty())
    }

    @Test
    fun findIgnoresCaseAndDiacriticsByDefault() {
        val tr = page("turkish-subset")
        // Dotless ı is a letter of its own, not i with a mark, so the query keeps it.
        assertEquals(listOf("İğdır"), tr.find("igdır").map { it.text })
        assertEquals(listOf("Şişli"), tr.find("SISLI").map { it.text })
        assertTrue(tr.find("igdır", matchDiacritics = true).isEmpty())
        val ru = page("cyrillic-subset")
        assertEquals(listOf("ещё"), ru.find("еще").map { it.text })
        assertEquals(listOf("мир! Это"), ru.find("МИР!   это").map { it.text })
        // A match across a line break: the "\n" counts as white space.
        val across = ru.find("редактора. съешь")
        assertEquals(1, across.size)
        assertEquals("редактора.\nСъешь", across[0].text)
        assertEquals(2, across[0].quads.size)
    }

    private companion object {
        const val TOLERANCE = 0.01
    }
}
