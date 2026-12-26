package com.pagepatch.fonts

import com.pagepatch.Fixtures
import com.pagepatch.core.edit.EditOp
import com.pagepatch.core.edit.applyEdits
import com.pagepatch.core.fonts.FontFace
import com.pagepatch.core.fonts.UnsupportedFontException
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.analyzeDocument
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/** The bundled font set from the APK assets, user fonts ranked first, and the cached index. */
@RunWith(RobolectricTestRunner::class)
class AppFontsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val assets get() = RuntimeEnvironment.getApplication().assets

    private fun fonts(user: File, index: File, version: Long = 1) = AppFonts(assets, user, index, version) { emptyList() }

    @Test fun theBundledSetIsIndexedOnceAndRankedAfterUserFonts() {
        val user = tmp.newFolder("user")
        val index = File(tmp.root, "index/fonts.json")
        val first = fonts(user, index)
        val faces = first.list()
        // 22 families, four styles each, all free and embeddable.
        assertEquals(88, faces.size)
        assertTrue(faces.all { it.source == "bundled" && it.embeddable && it.license.free })
        val families = setOf(
            "Arimo", "Caladea", "Carlito", "Cousine", "Fira Sans", "Gelasio", "IBM Plex Sans", "Inter", "JetBrains Mono", "Lora", "Montserrat",
            "Noto Sans", "Noto Serif", "Open Sans", "PT Sans", "PT Serif", "Playfair Display", "Raleway", "Rubik", "Source Sans 3", "Source Serif 4", "Tinos",
        )
        assertEquals(families, faces.map { it.family }.toSet())
        // Every family but the Cambria and Georgia stand-ins has the Russian and Ukrainian alphabets.
        val cyrillic = (0x0410..0x044F) + listOf(0x0401, 0x0451, 0x0404, 0x0454, 0x0406, 0x0456, 0x0407, 0x0457, 0x0490, 0x0491)
        val covered = { f: FontFace -> cyrillic.all { cp -> (f.coverage.indices step 2).any { f.coverage[it] <= cp && cp <= f.coverage[it + 1] } } }
        assertEquals(families - setOf("Caladea", "Gelasio"), faces.filter(covered).map { it.family }.toSet())
        assertTrue(index.exists())

        // A font the user added comes first; the bundled faces come from the index, unchanged.
        File(Fixtures.root, "fonts/tinos/Tinos_700Bold.ttf").copyTo(File(user, "Mine.ttf"))
        val again = fonts(user, index).list()
        assertEquals(89, again.size)
        assertEquals("local", again[0].source)
        assertEquals(faces.map { it.toJson().stringify() }, again.drop(1).map { it.toJson().stringify() })
        assertTrue(first.bytes(faces[0]).isNotEmpty())
    }

    @Test fun anAddedFontIsCopiedAndRanksFirstAndAFileThatIsntAFontIsRefused() {
        val user = tmp.newFolder("user")
        val fonts = fonts(user, File(tmp.root, "fonts.json"))
        assertEquals(88, fonts.list().size)
        val bytes = File(Fixtures.root, "fonts/pt-serif/PTSerif_700Bold_Italic.ttf").readBytes()
        val added = fonts.add("My Serif.ttf", bytes)
        assertEquals(listOf("PT Serif"), added.map { it.family })
        assertArrayEquals(bytes, File(user, "My Serif.ttf").readBytes())
        val list = fonts.list()
        assertEquals(89, list.size)
        assertEquals("local", list[0].source)
        assertEquals(added[0].postscriptName, list[0].postscriptName)
        // The same name again gets a file of its own.
        fonts.add("My Serif.ttf", bytes)
        assertTrue(File(user, "My Serif (2).ttf").exists())

        val e = assertThrows(UnsupportedFontException::class.java) { fonts.add("notes.ttf", "not a font".toByteArray()) }
        assertEquals(UnsupportedFontException.Reason.UNREADABLE, e.reason)
        assertFalse(File(user, "notes.ttf").exists())
        assertEquals(90, fonts.list().size)
    }

    @Test fun anS2EditEmbedsABundledFace() {
        val original = Fixtures.bytes("latin-standard14")
        val box = analyzeDocument(loadPdf(original).doc)[0].model.textBoxes[0]
        val op = EditOp.parse(Json.parse("""{"type":"replaceText","elementId":"${box.id}","text":"Quarterly Raporu ş"}"""))
        val res = applyEdits(original, listOf(op), fonts(tmp.newFolder("user"), File(tmp.root, "fonts.json")))
        assertEquals("substitute", res.reports.single().strategy)
        assertEquals("Arimo-Bold", res.reports[0].substituteFont)
    }
}
