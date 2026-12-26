package com.pagepatch.crash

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
