package com.pagepatch.fonts

import com.pagepatch.Fixtures
import com.pagepatch.core.edit.EditOp
import com.pagepatch.core.edit.applyEdits
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.analyzeDocument
import org.junit.Assert.assertEquals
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
        // Eight families, four styles each, all free and embeddable.
        assertEquals(32, faces.size)
        assertTrue(faces.all { it.source == "bundled" && it.embeddable && it.license.free })
        assertEquals(setOf("Arimo", "Caladea", "Carlito", "Cousine", "Gelasio", "Noto Sans", "Noto Serif", "Tinos"), faces.map { it.family }.toSet())
        assertTrue(index.exists())

        // A font the user added comes first; the bundled faces come from the index, unchanged.
        File(Fixtures.root, "fonts/tinos/Tinos_700Bold.ttf").copyTo(File(user, "Mine.ttf"))
        val again = fonts(user, index).list()
        assertEquals(33, again.size)
        assertEquals("local", again[0].source)
        assertEquals(faces.map { it.toJson().stringify() }, again.drop(1).map { it.toJson().stringify() })
        assertTrue(first.bytes(faces[0]).isNotEmpty())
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
