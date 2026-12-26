package com.pagepatch.editor

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipe
import com.github.takahirom.roborazzi.captureRoboImage
import com.pagepatch.App
import com.pagepatch.AppState
import com.pagepatch.AppTheme
import com.pagepatch.FakeFiles
import com.pagepatch.FakeOpener
import com.pagepatch.Fixtures
import com.pagepatch.Screen
import com.pagepatch.Source
import com.pagepatch.assertAccessible
import com.pagepatch.core.forms.placedSignatures
import com.pagepatch.core.forms.readFields
import com.pagepatch.core.forms.signatureFields
import com.pagepatch.core.loadPdf
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.recent.RecentFiles
import com.pagepatch.render.BitmapImageDecoder
import com.pagepatch.testApp
import com.pagepatch.viewer.ViewerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files

/** The M12 gate in the app: signature.pdf signed by touch at 360×800 dp (drawn and picked), flattened, saved. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
@OptIn(ExperimentalTestApi::class)
class SignatureUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val files = FakeFiles()
    private val uri = "content://test/signature"
    private val original = Fixtures.bytes("signature")
    private val store = SignatureStore(Files.createTempDirectory("signatures").toFile())
    private var picks = 0

    private fun editing(): AppState {
        files.writable.add(uri)
        val recent = RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-sign", Context.MODE_PRIVATE), { setOf(uri) })
        val app = testApp(
            FakeOpener(bars = false), files, recent, scope = CoroutineScope(Dispatchers.Unconfined),
            signatureStore = store, requestSignatureImage = { picks++ }, imageDecoder = BitmapImageDecoder,
        )
        app.open(Source(uri, "signature.pdf", writable = true))
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.onNodeWithTag("edit").performClick()
        rule.waitUntil(5_000) { app.pages != null && app.signatureFields.isNotEmpty() }
        rule.waitForIdle()
        return app
    }

    private val AppState.viewer: ViewerState get() = (screen as Screen.Viewer).state

    /** Viewport point of a point in user space, scrolled into view first. */
    private fun AppState.at(pageIndex: Int, x: Double, y: Double): Offset {
        rule.runOnIdle { viewer.reveal(pageIndex, com.pagepatch.core.Rect(x - 1, y - 1, x + 1, y + 1)) }
        rule.waitForIdle()
        return viewer.toViewport(pageIndex, x, y).let { Offset(it[0].toFloat(), it[1].toFloat()) }
    }

    private fun tap(p: Offset) {
        rule.onNodeWithTag("pages").performTouchInput { click(p) }
        rule.mainClock.advanceTimeBy(500)
        rule.waitForIdle()
    }

    private fun applied(app: AppState, ops: Int) {
        rule.waitUntil(5_000) { app.history.ops.size == ops && !app.busy }
        rule.waitForIdle()
    }

    private fun save(app: AppState): ByteArray {
        rule.waitUntil(5_000) { !app.busy }
        rule.onNodeWithTag("save").performClick()
        rule.waitUntil(5_000) { !app.unsaved }
        return files.content.getValue(uri)
    }

    private fun capture(name: String) = rule.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")

    /** Two strokes across the pad, as a finger draws them. */
    private fun drawOnThePad() {
        rule.onNodeWithTag("signature-pad").performTouchInput {
            swipe(Offset(width * 0.1f, height * 0.6f), Offset(width * 0.45f, height * 0.3f), 300)
        }
        rule.onNodeWithTag("signature-pad").performTouchInput {
            swipe(Offset(width * 0.5f, height * 0.7f), Offset(width * 0.9f, height * 0.4f), 300)
        }
        rule.waitForIdle()
    }

    private fun xObjects(bytes: ByteArray): PdfDict = loadPdf(bytes).doc.page(0).node.resources()!!.lookup("XObject") as PdfDict

    @Test
    fun drawIntoTheFieldPickAnImageForThePageFlattenUndoAndSave() {
        val app = editing()
        rule.onNodeWithTag("tool-sign").performScrollTo().performClick()
        rule.onNodeWithTag("sheet:sign").assertExists()
        assertAccessible(rule, "Sign sheet 360×800")
        drawOnThePad()
        assertEquals(2, app.editor.signing.strokes.size)
        capture("sign-pad-360x800")
        rule.onNodeWithTag("signature-use").performClick()
        rule.onNodeWithTag("sheet:sign").assertDoesNotExist()

        val f = app.signatureFields.single()
        tap(app.at(f.pageIndex, (f.rect[0] + f.rect[2]) / 2, (f.rect[1] + f.rect[3]) / 2))
        applied(app, 1)
        assertEquals("signature", app.history.ops[0].obj.getValue("field").str)
        rule.waitUntil(5_000) { app.signatureFields.single().hasAppearance }

        // The picker's answer: the fixture's PNG with its transparency.
        // The placing hint's snackbar covers the tool bar until it times out, as the other edit-mode hints do.
        rule.mainClock.advanceTimeBy(6_000)
        rule.waitForIdle()
        rule.onNodeWithTag("tool-sign").performScrollTo().performClick()
        rule.onNodeWithTag("tool-sign").performScrollTo().performClick()
        rule.onNodeWithTag("signature-pick").performClick()
        assertEquals(1, picks)
        rule.runOnIdle { app.signatureImagePicked(File(Fixtures.root, "fixtures/signature.png").readBytes(), "png") }
        rule.waitForIdle()
        tap(app.at(0, 300.0, 150.0))
        applied(app, 2)
        // The switch is on by default: the picked image goes in with its paper made transparent.
        assertEquals(true, (app.history.ops[1].obj.getValue("image").obj["whiteToTransparent"] as? com.pagepatch.core.json.Json.Bool)?.value)
        val placed = placedSignatures(app.history.ops).single()
        assertEquals(0, placed.pageIndex)
        assertEquals(150.0, placed.rect.x1 - placed.rect.x0, 0.2)
        assertEquals(50.0, placed.rect.y1 - placed.rect.y0, 0.2)
        rule.onNodeWithTag("signature:${placed.id}").assertExists()
        capture("sign-placed-360x800")
        assertAccessible(rule, "placed signature 360×800")

        // Both are kept for next time, newest first.
        rule.runOnIdle { app.refreshSavedSignatures() }
        rule.waitUntil(5_000) { app.savedSignatures.size == 2 }
        assertTrue(app.savedSignatures[0].signature.obj.containsKey("image"))

        rule.onNodeWithTag("edit-more").performClick()
        rule.onNodeWithTag("edit-flatten").performClick()
        rule.onNodeWithTag("flatten-confirm").performClick()
        applied(app, 3)
        rule.waitUntil(5_000) { app.signatureFields.isEmpty() && app.fields.isEmpty() }
        rule.onNodeWithTag("undo").performClick()
        applied(app, 2)
        rule.waitUntil(5_000) { app.signatureFields.isNotEmpty() }

        val saved = save(app)
        assertArrayEquals(original, saved.copyOf(original.size))
        val doc = loadPdf(saved).doc
        val sig = signatureFields(doc).single()
        assertTrue(sig.hasAppearance)
        val widget = (doc.page(0).node.lookup("Annots") as com.pagepatch.core.pdf.PdfArray).items.map { doc.context.lookup(it) as PdfDict }.first { it.lookup("FT")?.toString() == "/Sig" }
        assertNull(widget.lookup("V"))
        val image = xObjects(saved).keys().map { xObjects(saved).lookup(it) }.filterIsInstance<PdfRawStream>().single()
        assertNotNull(image.dict.lookup("SMask"))
        assertEquals(listOf("tenant"), readFields(doc).fields.map { it.name })
    }

    @Test
    fun aPlacedSignatureMovesByADragAndGoesWithDelete() {
        val app = editing()
        rule.onNodeWithTag("tool-sign").performScrollTo().performClick()
        drawOnThePad()
        rule.onNodeWithTag("signature-use").performClick()
        tap(app.at(0, 300.0, 150.0))
        applied(app, 1)
        val before = placedSignatures(app.history.ops).single()
        rule.onNodeWithTag("signature:${before.id}").performTouchInput { swipe(center, center + Offset(0f, -120f), 300) }
        applied(app, 2)
        val after = placedSignatures(app.history.ops).single()
        assertEquals(before.rect.x0, after.rect.x0, 0.5)
        assertTrue("${before.rect.y0} → ${after.rect.y0}", after.rect.y0 > before.rect.y0 + 10)
        assertEquals("Move signature", com.pagepatch.core.edit.describeOp(app.history.ops[1], "signature", app.history.ops.take(1)))
        rule.onRoot().performKeyInput { pressKey(Key.Delete) }
        applied(app, 3)
        assertTrue(placedSignatures(app.history.ops).isEmpty())
        rule.onAllNodesWithTag("signature:${before.id}").fetchSemanticsNodes().let { assertTrue(it.isEmpty()) }
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun theSignSheetAtTheSideAt1280() {
        val app = editing()
        store.save(com.pagepatch.core.json.Json.obj("image" to com.pagepatch.core.json.Json.obj(
            "format" to com.pagepatch.core.json.Json.Str("gif"),
            "data" to com.pagepatch.core.json.Json.Str(java.util.Base64.getEncoder().encodeToString(File(Fixtures.root, "fixtures/signature.gif").readBytes())),
        )), 1)
        rule.onNodeWithTag("tool-sign").performScrollTo().performClick()
        rule.waitUntil(5_000) { app.savedSignatures.size == 1 }
        rule.onNodeWithTag("sheet:sign").assertExists()
        drawOnThePad()
        capture("sign-1280x800")
        assertAccessible(rule, "Sign sheet 1280×800")
        rule.onNodeWithTag("signature-white").performClick()
        assertEquals(false, app.editor.signing.whiteToTransparent)
        rule.onNodeWithTag("signature-saved:${app.savedSignatures[0].id}").performClick()
        val f = app.signatureFields.single()
        tap(app.at(f.pageIndex, (f.rect[0] + f.rect[2]) / 2, (f.rect[1] + f.rect[3]) / 2))
        applied(app, 1)
        assertEquals("gif", app.history.ops[0].obj.getValue("image").obj.getValue("format").str)
        rule.waitUntil(5_000) { app.signatureFields.single().hasAppearance }
    }
}
