package com.pagepatch

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.document.Mode
import com.pagepatch.document.WorkspaceState
import com.pagepatch.document.Workspaces
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** The saving rules of the brief, through the real activity and its ContentResolver. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = TestApp::class)
class SavingTest {
    private val context = RuntimeEnvironment.getApplication()
    private val resolver = shadowOf(context.contentResolver)
    private val workspaces = File(context.filesDir, "workspaces")

    /** What each URI holds: reads serve it, writes replace it. */
    private val files = HashMap<String, ByteArray>()
    /** The next write to a URI breaks after this many bytes. */
    private val failAfter = HashMap<String, Int>()

    private fun serve(path: String, bytes: ByteArray): Uri {
        val u = Uri.parse("content://test.files/$path")
        files[u.toString()] = bytes
        resolver.registerInputStreamSupplier(u) { files.getValue(u.toString()).inputStream() }
        resolver.registerOutputStreamSupplier(u) { writer(u.toString()) }
        return u
    }

    private fun writer(uri: String): OutputStream {
        val limit = failAfter.remove(uri)
        files[uri] = ByteArray(0)
        return object : OutputStream() {
            val buf = ByteArrayOutputStream()
            override fun write(b: Int) {
                if (limit != null && buf.size() >= limit) throw IOException("The provider stopped after $limit bytes")
                buf.write(b)
                files[uri] = buf.toByteArray()
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                for (i in off until off + len) write(b[i].toInt())
            }
        }
    }

    private fun intent(uri: Uri, writable: Boolean): Intent {
        val i = Intent(Intent.ACTION_EDIT).setDataAndType(uri, "application/pdf")
        i.component = ComponentName(context, MainActivity::class.java)
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or (if (writable) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0))
        return i
    }

    private fun viewer(a: MainActivity): Screen.Viewer {
        waitUntil("the viewer") { a.app.screen is Screen.Viewer }
        return a.app.screen as Screen.Viewer
    }

    private fun replaceFirstBox(fixture: String, text: String): Json {
        val box = analyzeDocument(loadPdf(Fixtures.bytes(fixture)).doc)[0].model.textBoxes[0]
        return Json.parse("""{"type":"replaceText","elementId":"${box.id}","text":"$text"}""")
    }

    private fun edit(a: MainActivity, op: Json) {
        val before = a.app.ops.size
        val shown = viewer(a).state.document
        a.app.edit(op)
        // The viewer stays and shows the edited bytes in place of the old ones.
        waitUntil("the edit") { a.app.ops.size == before + 1 && !a.app.busy && (a.app.screen as? Screen.Viewer)?.state?.document !== shown }
    }

    private fun privateCopies() = workspaces.listFiles().orEmpty().filter { it.isDirectory }

    @Test fun aReadOnlyUriIsSavedThroughTheCreateDocumentDialog() {
        val original = Fixtures.bytes("latin-standard14")
        val uri = serve("mail/Report.pdf", original)
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent(uri, writable = false)).setup()
        val a = controller.get()
        edit(a, replaceFirstBox("latin-standard14", "Annual Report 2026"))
        assertTrue(a.app.unsaved)
        a.app.save()
        val asked = shadowOf(a).nextStartedActivityForResult
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, asked.intent.action)
        assertEquals("Report-edited.pdf", asked.intent.getStringExtra(Intent.EXTRA_TITLE))
        // The source is left alone.
        assertArrayEquals(original, files.getValue(uri.toString()))

        val target = serve("docs/Report-edited.pdf", ByteArray(0))
        shadowOf(a).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(target))
        waitUntil("the save") { !a.app.unsaved }
        val saved = files.getValue(target.toString())
        assertEquals("Annual Report 2026", analyzeDocument(loadPdf(saved).doc)[0].model.textBoxes[0].text)
        assertArrayEquals(original, saved.copyOf(original.size))
        assertTrue("the private copy is gone after the save", privateCopies().isEmpty())
    }

    @Test fun aWritableUriIsNeverOverwrittenAndTheNewFileGetsItsBytesBackWhenALaterWriteFailsHalfWay() {
        val original = Fixtures.bytes("latin-standard14")
        val uri = serve("files/Report.pdf", original)
        val a = Robolectric.buildActivity(MainActivity::class.java, intent(uri, writable = true)).setup().get()
        edit(a, replaceFirstBox("latin-standard14", "Annual Report 2026"))

        // A write grant doesn't matter: the first Save asks for a new file.
        a.app.save()
        val asked = shadowOf(a).nextStartedActivityForResult
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, asked.intent.action)
        assertEquals("Report-edited.pdf", asked.intent.getStringExtra(Intent.EXTRA_TITLE))
        a.app.save()
        assertNull("a second Save while the dialog is open asks nothing more", shadowOf(a).nextStartedActivityForResult)
        val target = serve("files/Report-edited.pdf", ByteArray(0))
        shadowOf(a).receiveResult(asked.intent, Activity.RESULT_OK, Intent().setData(target))
        waitUntil("the save") { !a.app.unsaved }
        assertArrayEquals("the source is left alone", original, files.getValue(uri.toString()))
        val first = files.getValue(target.toString())
        assertEquals("Report-edited.pdf", a.app.savedName)

        // Later saves overwrite the new file; one that breaks half-way puts its bytes back.
        // The saved file is the document now: its boxes are found again in its own bytes.
        val box = analyzeDocument(loadPdf(first).doc)[0].model.textBoxes[0]
        edit(a, Json.parse("""{"type":"replaceText","elementId":"${box.id}","text":"Annual Report 2027"}"""))
        failAfter[target.toString()] = 1000
        a.app.save()
        waitUntil("the failed save") { a.app.saveFailure != null }
        val failure = a.app.saveFailure!!
        assertTrue(failure.restored)
        assertTrue(failure.reason, failure.reason.contains("stopped after 1000 bytes"))
        assertArrayEquals("the new file's bytes are back", first, files.getValue(target.toString()))
        assertTrue(a.app.unsaved)
        assertEquals("the edits wait in the private copy", 1, privateCopies().size)

        a.app.dismissSaveFailure()
        a.app.save()
        waitUntil("the save") { !a.app.unsaved }
        assertNull(shadowOf(a).nextStartedActivityForResult)
        val saved = files.getValue(target.toString())
        assertEquals("Annual Report 2027", analyzeDocument(loadPdf(saved).doc)[0].model.textBoxes[0].text)
        assertArrayEquals(original, files.getValue(uri.toString()))
        assertTrue(privateCopies().isEmpty())
    }

    private fun checkRestored(a: MainActivity, ops: List<Json>, page: Int, zoom: Double) {
        val v = viewer(a)
        assertEquals(Mode.EDIT, v.mode)
        assertEquals(ops.map { it.stringify() }, a.app.ops.map { it.stringify() })
        assertTrue(a.app.unsaved)
        assertEquals(page, v.state.position)
        assertEquals(zoom, v.state.zoom, 0.0)
        assertTrue("the viewer shows the edited file", v.state.document.text.page(0).text.contains("Merged edit"))
    }

    @Test fun pendingEditsSurviveRecreationAndProcessDeath() {
        val uri = serve("files/merged.pdf", Fixtures.bytes("merged-300"))
        val launch = intent(uri, writable = false)
        val controller = Robolectric.buildActivity(MainActivity::class.java, launch).setup()
        val a = controller.get()
        val op = replaceFirstBox("merged-300", "Merged edit")
        edit(a, op)
        val v = viewer(a).state
        v.setViewport(1080.0, 2400.0)
        v.goToPage(40)
        v.setZoom(1.5)
        val page = v.position

        controller.recreate()
        checkRestored(controller.get(), listOf(op), page, 1.5)

        // Process death: only the saved instance state and app storage are left for a new activity.
        val saved = Bundle()
        controller.saveInstanceState(saved).pause().stop().destroy()
        val again: ActivityController<MainActivity> = Robolectric.buildActivity(MainActivity::class.java, launch).setup(saved)
        checkRestored(again.get(), listOf(op), page, 1.5)
    }

    @Test fun theDocumentModePageAndZoomSurviveRecreationAtFiveWindowSizes() {
        val uri = serve("files/merged.pdf", Fixtures.bytes("merged-300"))
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent(uri, writable = false)).setup()
        val v = viewer(controller.get()).state
        v.setViewport(1080.0, 2400.0)
        v.goToPage(40)
        v.setZoom(1.5)
        val page = v.position
        // A phone upright and on its side, a foldable's inner screen, a tablet, and a desktop window (DeX, Chromebook).
        for ((w, h) in listOf(360 to 800, 800 to 360, 673 to 841, 1024 to 768, 1920 to 1080)) {
            RuntimeEnvironment.setQualifiers("w${w}dp-h${h}dp")
            controller.recreate()
            val r = viewer(controller.get())
            assertEquals(w, controller.get().resources.configuration.screenWidthDp)
            assertEquals("${w}x$h", uri.toString(), r.uri)
            assertEquals("${w}x$h", Mode.EDIT, r.mode)
            assertEquals("${w}x$h", "merged.pdf", r.state.document.name)
            assertEquals("${w}x$h", page, r.state.position)
            assertEquals("${w}x$h", 1.5, r.state.zoom, 0.0)
        }
    }

    @Test fun discardDeletesThePrivateCopyAndAnOldCopyGoesAtStart() {
        val old = Workspaces(workspaces)
        val id = old.newId()
        old.write(WorkspaceState(id, "content://gone/x.pdf", "x.pdf", false, Mode.EDIT, emptyList(), 3, 0, 1.0, System.currentTimeMillis() - AppState.WORKSPACE_TTL_MS - 60_000))
        old.copyOf(id).writeBytes(Fixtures.bytes("labelled"))
        val fresh = old.newId()
        old.write(WorkspaceState(fresh, "content://kept/y.pdf", "y.pdf", false, Mode.EDIT, emptyList(), 1, 0, 1.0, System.currentTimeMillis() - 60_000))
        old.copyOf(fresh).writeBytes(Fixtures.bytes("labelled"))

        val uri = serve("files/Report.pdf", Fixtures.bytes("latin-standard14"))
        val a = Robolectric.buildActivity(MainActivity::class.java, intent(uri, writable = true)).setup().get()
        edit(a, replaceFirstBox("latin-standard14", "Discarded"))
        assertFalse("a copy older than the TTL is deleted at start", File(workspaces, id).exists())
        assertTrue("a recent one stays", File(workspaces, fresh).exists())
        assertEquals(2, privateCopies().size)

        a.app.closeViewer()
        assertTrue(a.app.confirm is Pending.Close)
        a.app.confirmDiscard()
        assertEquals(Screen.Launcher, a.app.screen)
        // The copy is deleted on the IO thread.
        waitUntil("the discard") { privateCopies().size == 1 }
        assertEquals(listOf(fresh), privateCopies().map { it.name })
        assertArrayEquals(Fixtures.bytes("latin-standard14"), files.getValue(uri.toString()))
    }
}
