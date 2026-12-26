package com.pagepatch.crash

import android.content.Intent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.pagepatch.MainActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CrashTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val context = RuntimeEnvironment.getApplication()
    private val before = Thread.getDefaultUncaughtExceptionHandler()

    @After
    fun restoreHandler() {
        Thread.setDefaultUncaughtExceptionHandler(before)
    }

    @Test
    fun anUncaughtExceptionLeavesAReportAndTheNextStartShowsIt() {
        var exited = false
        CrashHandler.install(context) { exited = true }
        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), IllegalStateException("boom in the editor"))
        assertTrue(exited)
        assertTrue(CrashHandler.hasPending(context))
        assertEquals(CrashActivity::class.java.name, shadowOf(context).nextStartedActivity.component!!.className)

        // The screen couldn't open (the app was in the background): the next start opens it instead of the launcher.
        val main = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertTrue(main.isFinishing)
        assertEquals(CrashActivity::class.java.name, shadowOf(main).nextStartedActivity.component!!.className)

        Robolectric.buildActivity(CrashActivity::class.java).setup()
        rule.onNodeWithText("java.lang.IllegalStateException: boom in the editor").assertExists()
        rule.onNodeWithTag("crash-report").assertExists()
        assertFalse("seen once, a normal start opens the app again", CrashHandler.hasPending(context))
    }

    @Test
    fun aFileSentWhileACrashIsPendingGoesThroughTheCrashScreenAndOpensOnClose() {
        File(context.filesDir, "crash_pending.txt").writeText("PagePatch\n\njava.lang.IllegalStateException: boom")
        val uri = android.net.Uri.parse("content://files.example/doc.pdf")
        val sent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val main = Robolectric.buildActivity(MainActivity::class.java, sent).setup().get()
        assertTrue(main.isFinishing)
        val toCrash = shadowOf(main).nextStartedActivity
        assertEquals(CrashActivity::class.java.name, toCrash.component!!.className)
        assertEquals(uri, toCrash.data)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, toCrash.flags)

        Robolectric.buildActivity(CrashActivity::class.java, toCrash).setup()
        rule.onNodeWithText("Close and open the file").assertExists()
        val back = CrashActivity.passOn(toCrash, context, MainActivity::class.java)
        assertEquals(MainActivity::class.java.name, back.component!!.className)
        assertEquals(Intent.ACTION_VIEW, back.action)
        assertEquals(uri, back.data)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, back.flags)
        // A launcher start carries nothing on.
        assertEquals(null, CrashActivity.passOn(Intent(Intent.ACTION_MAIN), context, MainActivity::class.java).data)
    }

    private fun marker(dir: File, n: Int, key: String) = File(dir, "pdf_guard/$n-1.open").apply { parentFile!!.mkdirs(); writeText(key) }

    @Test
    fun aFileOpenAtANativeCrashIsListedAndForgottenOnTryAgain() {
        val dir = java.nio.file.Files.createTempDirectory("guard").toFile()
        marker(dir, 1, "a")
        PdfGuard.init(dir, lastExitNativeCrash = true)
        assertTrue(PdfGuard.isCrashed("a"))
        assertTrue("markers are read once", File(dir, "pdf_guard").listFiles { f -> f.name.endsWith(".open") }!!.isEmpty())
        // Kept across starts, until "Try again".
        PdfGuard.init(dir, lastExitNativeCrash = false)
        assertTrue(PdfGuard.isCrashed("a"))
        PdfGuard.forget("a")
        PdfGuard.init(dir, lastExitNativeCrash = false)
        assertFalse(PdfGuard.isCrashed("a"))
        // A render that returns leaves no marker.
        assertEquals(7, PdfGuard.guard("b") { 7 })
        PdfGuard.init(dir, lastExitNativeCrash = true)
        assertFalse(PdfGuard.isCrashed("b"))
        dir.deleteRecursively()
    }

    @Test
    fun markersLeftByAKillOrAJavaCrashBlameNoFile() {
        val dir = java.nio.file.Files.createTempDirectory("guard").toFile()
        marker(dir, 1, "a")
        PdfGuard.init(dir, lastExitNativeCrash = false)
        assertFalse(PdfGuard.isCrashed("a"))
        PdfGuard.init(dir, lastExitNativeCrash = null)
        marker(dir, 2, "b")
        CrashHandler.install(context) {}
        Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), IllegalStateException("boom"))
        CrashHandler.takeReport(context)
        PdfGuard.init(dir, lastExitNativeCrash = true)
        assertFalse(PdfGuard.isCrashed("b"))
        dir.deleteRecursively()
    }

    @Test
    fun withSeveralFilesOpenEachIsASuspectUntilASecondCrash() {
        val dir = java.nio.file.Files.createTempDirectory("guard").toFile()
        marker(dir, 1, "a")
        marker(dir, 2, "b")
        PdfGuard.init(dir, lastExitNativeCrash = true)
        assertFalse(PdfGuard.isCrashed("a") || PdfGuard.isCrashed("b"))
        marker(dir, 3, "a")
        marker(dir, 4, "c")
        PdfGuard.init(dir, lastExitNativeCrash = true)
        assertTrue(PdfGuard.isCrashed("a"))
        assertFalse(PdfGuard.isCrashed("b") || PdfGuard.isCrashed("c"))
        dir.deleteRecursively()
    }

    @Test
    fun clearingCachesKeepsTheUnsavedEdits() {
        val workspace = File(context.filesDir, "workspaces/w1/state.json").apply { parentFile!!.mkdirs(); writeText("{}") }
        val index = File(context.filesDir, "font-index.json").apply { writeText("{}") }
        val thumb = File(context.filesDir, "thumbnails/a.png").apply { parentFile!!.mkdirs(); writeText("x") }
        val cached = File(context.cacheDir, "share/doc.pdf").apply { parentFile!!.mkdirs(); writeText("x") }
        CrashHandler.clearCaches(context)
        assertFalse(index.exists())
        assertFalse(thumb.exists())
        assertFalse(cached.exists())
        assertTrue(workspace.exists())
    }
}
