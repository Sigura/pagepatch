package com.pagepatch.viewer

import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performMultiModalInput
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.input.key.Key
import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.captureRoboImage
import com.pagepatch.App
import com.pagepatch.AppState
import com.pagepatch.AppTheme
import com.pagepatch.document.OpenResult
import com.pagepatch.FakeFiles
import com.pagepatch.FakeOpener
import com.pagepatch.Screen
import com.pagepatch.Source
import com.pagepatch.testApp
import com.pagepatch.recent.RecentFiles
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performScrollToIndex
import java.nio.file.Files
import com.pagepatch.document.Workspaces
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.core.json.Json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The viewer and launcher screens driven by touch, on fixtures with a fake renderer, at 360×800 dp unless a
 * test says otherwise. Screenshots go to app/build/outputs/roborazzi/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
class ViewerUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val files = FakeOpener()
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    private fun show(name: String): ViewerState {
        val v = ViewerState(files.open(name), scope, Dispatchers.Unconfined, Dispatchers.Unconfined)
        rule.setContent { AppTheme { ViewerScreen(v, onClose = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.waitForIdle()
        return v
    }

    private fun app(granted: Set<String>): AppState =
        testApp(files, FakeFiles(), RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-ui", Context.MODE_PRIVATE), { granted }), scope = scope)

    private fun capture(name: String) = rule.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")

    /** A tap in the gap left of the page, where there is no link. */
    private fun tapBeside() {
        rule.onNodeWithTag("pages").performTouchInput { click(Offset(2f, centerY)) }
        // A single tap counts once the double-tap timeout has passed.
        rule.mainClock.advanceTimeBy(500)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun fitPageShowsAWholePageAndFitWidthAndPropertiesAreInTheMenu() {
        val v = show("cyrillic-subset")
        rule.onNodeWithTag("viewer-more").performClick()
        rule.onNodeWithTag("menu-fit-page").performClick()
        rule.waitForIdle()
        assertTrue("a portrait page in a landscape window fits below zoom 1: ${v.zoom}", v.zoom < 1.0)
        assertTrue(v.layout.height(v.currentPage) <= v.viewportHeight)
        rule.onNodeWithTag("viewer-more").performClick()
        rule.onNodeWithTag("menu-fit-width").performClick()
        rule.waitForIdle()
        assertEquals(1.0, v.zoom, 1e-9)
        rule.onNodeWithTag("viewer-more").performClick()
        rule.onNodeWithTag("menu-properties").performClick()
        rule.onNodeWithTag("properties").assertExists()
        // The name is in the top bar too: look in the dialog.
        // The file's /Title is its name too.
        assertEquals(2, rule.onAllNodes(hasText("cyrillic-subset") and hasAnyAncestor(hasTestTag("properties"))).fetchSemanticsNodes().size)
        rule.onNode(hasText("PDF version") and hasAnyAncestor(hasTestTag("properties"))).assertExists()
        capture("viewer-properties-1280x800")
    }

    @Test
    fun aViewOnlyFileHasNoFindOrPrintAndSaysWhy() {
        val opened = FakeOpener(rendererPages = 2).opener.open("broken.pdf", "hello, not a PDF".toByteArray(), null, viewOnly = true)
        val v = ViewerState((opened as OpenResult.Opened).document, scope, Dispatchers.Unconfined, Dispatchers.Unconfined)
        v.say(v.document.viewOnly!!)
        rule.setContent { AppTheme { ViewerScreen(v, onClose = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.onNodeWithText("This file is damaged", substring = true).assertExists()
        rule.onNodeWithTag("find").assertDoesNotExist()
        rule.onNodeWithTag("viewer-more").performClick()
        rule.onNodeWithTag("menu-print").assertDoesNotExist()
        capture("viewer-view-only-360x800")
    }

    @Test
    fun aPageThatCantBeRenderedSaysSo() {
        val failing = FakeOpener(fail = mapOf(0 to IllegalStateException("bad page")))
        val v = ViewerState(failing.open("cyrillic-subset"), scope, Dispatchers.Unconfined, Dispatchers.Unconfined)
        rule.setContent { AppTheme { ViewerScreen(v, onClose = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.waitForIdle()
        assertEquals(PageFailure.UNREADABLE, v.failedPages[0])
        capture("viewer-page-unreadable-360x800")
    }

    @Test
    fun barsBroughtBackByAnEdgeSwipeHideAgainByThemselves() {
        val v = show("cyrillic-subset")
        tapBeside()
        rule.onNodeWithTag("top-bar").assertDoesNotExist()
        // The swipe itself is the system's; the state hears of it from the insets.
        rule.runOnIdle { v.systemBarsRevealed() }
        rule.onNodeWithTag("top-bar").assertExists()
        rule.mainClock.advanceTimeBy(BARS_AUTO_HIDE_MS - 500)
        rule.onNodeWithTag("top-bar").assertExists()
        rule.mainClock.advanceTimeBy(1000)
        rule.onNodeWithTag("top-bar").assertDoesNotExist()
    }

    @Test
    fun aTapHidesTheBarsAndFindKeepsThem() {
        show("cyrillic-subset")
        rule.onNodeWithTag("top-bar").assertExists()
        tapBeside()
        rule.onNodeWithTag("top-bar").assertDoesNotExist()
        tapBeside()
        rule.onNodeWithTag("top-bar").assertExists()
        rule.onNodeWithContentDescription("Find").performClick()
        rule.onNodeWithTag("find-bar").assertExists()
        tapBeside()
        rule.onNodeWithTag("top-bar").assertExists()
    }

    @Test
    fun findSelectsAMatchWithHandles() {
        val v = show("cyrillic-subset")
        rule.onNodeWithContentDescription("Find").performClick()
        rule.onNodeWithTag("find-field").performTextInput("редактора")
        rule.onNodeWithTag("find-field").performImeAction()
        assertNotNull(v.hit)
        rule.waitUntil(5_000) { v.matchCount != null }
        rule.onNodeWithTag("find-count", useUnmergedTree = true).assertTextContains("1 of ${v.matchCount!!.total}")
        rule.onNodeWithText("Select").performClick()
        rule.onNodeWithTag("selection-start").assertExists()
        rule.onNodeWithTag("selection-end").assertExists()
        assertEquals("редактора", v.selectedText)
        capture("viewer-selection-360x800")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun twoPagesSideBySideOnAWideWindow() {
        val v = show("merged-300")
        v.goToPage(10)
        rule.onNodeWithTag("viewer-more").performClick()
        rule.onNodeWithTag("menu-two-pages").performClick()
        rule.waitForIdle()
        assertTrue(v.twoPages)
        assertEquals(2, v.layout.columns)
        assertEquals("pages 10 and 11 share a row", v.layout.top(10), v.layout.top(11), 1e-9)
        assertEquals("page 10's row is at the top", v.layout.scrollFor(10), v.scrollY, 1e-6)
        capture("viewer-two-pages-1280x800")
        rule.onNodeWithTag("viewer-more").performClick()
        rule.onNodeWithText("One page at a time").performClick()
        rule.waitForIdle()
        assertEquals(1, v.layout.columns)
    }

    @Test
    fun aBookmarkedPageIsListedAndGoneTo() {
        val v = show("merged-300")
        v.goToPage(41)
        rule.waitForIdle()
        rule.onNodeWithTag("viewer-more").performClick()
        rule.onNodeWithTag("menu-bookmarks").assertDoesNotExist()
        rule.onNodeWithText("Bookmark this page").performClick()
        assertEquals(listOf(41), v.bookmarks)
        v.goToPage(0)
        rule.waitForIdle()
        rule.onNodeWithTag("viewer-more").performClick()
        rule.onNodeWithTag("menu-bookmarks").performClick()
        rule.onNodeWithTag("bookmarks").assertExists()
        capture("viewer-bookmarks-360x800")
        rule.onNodeWithTag("bookmark:41").performClick()
        rule.waitForIdle()
        assertEquals(41, v.currentPage)
        // On a phone the panel covers the pages, so it closes once a bookmark is chosen.
        rule.onNodeWithTag("bookmarks").assertDoesNotExist()
        rule.onNodeWithTag("viewer-more").performClick()
        rule.onNodeWithText("Remove bookmark").performClick()
        assertTrue(v.bookmarks.isEmpty())
    }

    @Test
    fun aPhoneHasNoTwoPageView() {
        show("merged-300")
        rule.onNodeWithTag("viewer-more").performClick()
        rule.onNodeWithTag("menu-two-pages").assertDoesNotExist()
    }

    @Test
    fun theScreenStaysOnWhileAFileIsShown() {
        val v = ViewerState(files.open("cyrillic-subset"), scope, Dispatchers.Unconfined, Dispatchers.Unconfined)
        var view: android.view.View? = null
        var shown by mutableStateOf(true)
        rule.setContent {
            view = androidx.compose.ui.platform.LocalView.current
            AppTheme { if (shown) ViewerScreen(v, onClose = {}, onOpenUrl = {}, onCopy = {}) }
        }
        rule.waitForIdle()
        assertTrue(view!!.keepScreenOn)
        shown = false
        rule.waitForIdle()
        assertFalse("the launcher lets the screen sleep", view!!.keepScreenOn)
    }

    @Test
    fun theScrollHandleIsAbsentForOnePage() {
        show("cyrillic-subset")
        rule.onNodeWithTag("scroll-handle").assertDoesNotExist()
    }

    @Test
    fun draggingTheScrollHandleShowsTheBubbleAndLandsOnItsPage() {
        val v = show("merged-300")
        rule.onNodeWithTag("scroll-handle").performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(0f, 100f)) }
        }
        assertTrue(v.handleDragging)
        val shown = v.indicator
        val page = v.currentPage
        assertTrue("page $page", page > 0)
        rule.onNode(hasTestTag("page-bubble") and hasAnyDescendant(hasText(shown))).assertExists()
        rule.onNodeWithTag("scroll-handle").performTouchInput { up() }
        assertFalse(v.handleDragging)
        assertEquals(page, v.currentPage)
        rule.onNodeWithTag("page-indicator", useUnmergedTree = true).assert(hasText(shown))
    }

    @Test
    fun nightReadingSwitchesFromTheMenu() {
        val v = show("image-table")
        rule.onNodeWithContentDescription("More").performClick()
        rule.onNodeWithText("Night reading").performClick()
        assertTrue(v.night)
        assertTrue(v.bitmaps[0]!!.night)
        capture("viewer-night-image-table-360x800")
        rule.onNodeWithContentDescription("More").performClick()
        rule.onNodeWithText("Night reading").performClick()
        assertFalse(v.night)
    }

    @Test
    // Under Robolectric, typing into a dialog's text field never settles at 360×800 or 411×891 (any density),
    // while Robolectric's default 320×470 and 1280×800 do, so the dialog tests run on the wide window.
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun goToPageTakesALabel() {
        val v = show("labelled")
        rule.onNodeWithTag("page-indicator", useUnmergedTree = true).performClick()
        rule.onNodeWithTag("go-to-page-field").performTextInput("A-1")
        rule.onNodeWithText("Go").performClick()
        assertEquals(2, v.currentPage)
        rule.onNodeWithTag("page-indicator", useUnmergedTree = true).assert(hasText("A-1"))
    }

    @Test
    fun theOutlineOpensFromTheMenuAndGoesToItsPage() {
        val v = show("links")
        rule.onNodeWithContentDescription("More").performClick()
        rule.onNodeWithText("Outline").performClick()
        rule.onNodeWithTag("outline").assertExists()
        rule.onNodeWithText("Chapter 3").performClick()
        // On a compact window the panel closes once an entry is chosen.
        rule.onNodeWithTag("outline").assertDoesNotExist()
        assertEquals(2, v.currentPage)
    }

    @Test
    // Under Robolectric, typing into a dialog's text field never settles at 360×800 or 411×891 (any density),
    // while Robolectric's default 320×470 and 1280×800 do, so the dialog tests run on the wide window.
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun thePasswordPromptOpensAnEncryptedFile() {
        val app = app(emptySet())
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        app.open(Source("content://test/encrypted/cyrillic-subset", "secret.pdf"))
        rule.onNodeWithTag("password-field").assertIsFocused()
        rule.onNodeWithTag("password-field").performTextInput("wrong")
        // Done on the keyboard submits, as Open does.
        rule.onNodeWithTag("password-field").performImeAction()
        rule.onNodeWithText("The password is incorrect.").assertExists()
        rule.onNodeWithContentDescription("Show password").performClick()
        rule.onNodeWithContentDescription("Hide password").assertExists()
        rule.onNodeWithTag("password-field").performTextClearance()
        rule.onNodeWithTag("password-field").performTextInput("secret")
        rule.onNodeWithText("Open").performClick()
        assertTrue(app.screen is Screen.Viewer)
        rule.onNodeWithTag("top-bar").assertExists()
    }

    @Test
    fun launcherWithRecentFiles() {
        val app = app(setOf("content://test/labelled"))
        val recent = RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-ui", Context.MODE_PRIVATE), { emptySet() })
        recent.opened("content://test/links", "links.pdf", 1)
        recent.opened("content://test/labelled", "labelled.pdf", 2)
        app.refreshRecent()
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.onNodeWithText("labelled.pdf").assertExists()
        // Every row, available or not, can be removed and says when it was last opened.
        assertEquals(2, rule.onAllNodesWithContentDescription("Remove from list").fetchSemanticsNodes().size)
        rule.onNodeWithText("Page 1 · opened", substring = true).assertExists()
        capture("launcher-360x800")
        rule.onNodeWithTag("remove:labelled.pdf").performClick()
        rule.onNodeWithText("labelled.pdf").assertDoesNotExist()
    }

    @Test
    fun clearRecentFilesAsksFirstAndEmptiesTheList() {
        val app = app(emptySet())
        val recent = RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-ui", Context.MODE_PRIVATE), { emptySet() })
        recent.opened("content://test/links", "links.pdf", 1)
        recent.opened("content://test/labelled", "labelled.pdf", 2)
        app.refreshRecent()
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.onNodeWithTag("launcher-more").performClick()
        rule.onNodeWithTag("clear-recent").performClick()
        rule.onNodeWithTag("clear-recent-dialog").assertExists()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("links.pdf").assertExists()
        rule.onNodeWithTag("launcher-more").performClick()
        rule.onNodeWithTag("clear-recent").performClick()
        rule.onNodeWithTag("clear-recent-confirm").performClick()
        rule.onNodeWithText("links.pdf").assertDoesNotExist()
        rule.onNodeWithText("labelled.pdf").assertDoesNotExist()
        assertTrue(recent.list().isEmpty())
        // Nothing left to clear: the menu leaves it out.
        rule.onNodeWithTag("launcher-more").performClick()
        rule.onNodeWithTag("clear-recent").assertDoesNotExist()
    }

    @Test
    fun launcherOffersUnsavedChangesAndShowsThumbnails() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("recent-ui-thumbs", Context.MODE_PRIVATE)
        val recent = RecentFiles(prefs, { setOf("content://test/merged-300", "content://test/latin-standard14") }, thumbDir = Files.createTempDirectory("thumbs").toFile())
        val workspaces = Workspaces(Files.createTempDirectory("ws").toFile())
        val first = testApp(files, FakeFiles(), recent, workspaces, scope = scope)
        first.open(Source("content://test/merged-300", "merged-300.pdf"))
        first.closeViewer()
        first.open(Source("content://test/latin-standard14", "latin-standard14.pdf"))
        val box = analyzeDocument((first.screen as Screen.Viewer).state.document.doc)[0].model.textBoxes[0]
        first.edit(Json.parse("""{"type":"replaceText","elementId":"${box.id}","text":"Annual Report 2026"}"""))
        first.release(finishing = true)

        val app = testApp(files, FakeFiles(), recent, workspaces, scope = scope)
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.onNodeWithTag("recover:latin-standard14.pdf").assertExists()
        rule.onNodeWithText("1 change not saved", useUnmergedTree = true).assertExists()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("thumb:merged-300.pdf", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("301 p.", useUnmergedTree = true).assertExists()
        capture("launcher-unsaved-360x800")
        rule.onNodeWithText("Restore").performClick()
        assertTrue(app.unsaved)
        assertTrue(app.screen is Screen.Viewer)
    }

    @Test
    fun emptyLauncher() {
        rule.setContent { AppTheme { App(app(emptySet()), onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.onNodeWithTag("no-recent").assertExists()
    }

    @Test
    fun theLicenceScreenListsTheBundledFontsAndTheCodeWithTheirTexts() {
        rule.setContent { AppTheme { App(app(emptySet()), onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.onNodeWithTag("launcher-more").performClick()
        rule.onNodeWithTag("licences").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("licence:Arimo").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("about-version").assertTextContains("PagePatch 0.1", substring = true)
        val families = listOf(
            "Arimo", "Caladea", "Carlito", "Cousine", "Fira Sans", "Gelasio", "IBM Plex Sans", "Inter", "JetBrains Mono", "Lora", "Montserrat",
            "Noto Sans", "Noto Serif", "Open Sans", "PT Sans", "PT Serif", "Playfair Display", "Raleway", "Rubik", "Source Sans 3", "Source Serif 4", "Tinos",
        )
        val list = rule.onNodeWithTag("licences-list")
        for (family in families) list.performScrollToNode(hasTestTag("licence:$family"))
        list.performScrollToNode(hasTestTag("licence:pdf-lib 1.17.1"))
        list.performScrollToIndex(0)
        capture("licences-360x800")
        rule.onNodeWithTag("licence:Arimo").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("SIL Open Font License", substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("licence-text").assert(hasText("The Arimo Project Authors", substring = true))
        rule.onNodeWithTag("licences-back").performClick()
        rule.onNodeWithTag("licences-list").performScrollToNode(hasTestTag("licence:PDF.js 5.4.624, Mozilla Foundation"))
        rule.onNodeWithTag("licence:PDF.js 5.4.624, Mozilla Foundation").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Apache License", substring = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("licences-back").performClick()
        rule.onNodeWithTag("licences-back").performClick()
        rule.onNodeWithTag("licences-screen").assertDoesNotExist()
    }

    @Test
    fun ctrlPAndTheMenuPrint() {
        val v = ViewerState(files.open("labelled"), scope, Dispatchers.Unconfined, Dispatchers.Unconfined)
        var prints = 0
        rule.setContent { AppTheme { ViewerScreen(v, onClose = {}, onOpenUrl = {}, onCopy = {}, onPrint = { prints++ }) } }
        rule.waitForIdle()
        rule.onRoot().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.P) } }
        assertEquals(1, prints)
        rule.onNodeWithTag("viewer-more").performClick()
        rule.onNodeWithTag("menu-print").performClick()
        assertEquals(2, prints)
    }

    @Test
    fun viewerCompact() {
        show("merged-300")
        capture("viewer-360x800")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun viewerExpandedWithTheOutlineAtTheSide() {
        val v = show("merged-300")
        v.openPanel(Panel.OUTLINE)
        rule.waitForIdle()
        rule.onNodeWithTag("side-panel").assertExists()
        rule.onNodeWithTag("pages").assertExists()
        capture("viewer-outline-1280x800")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun launcherExpanded() {
        val app = app(setOf("content://test/labelled"))
        RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-ui", Context.MODE_PRIVATE), { emptySet() })
            .opened("content://test/labelled", "labelled.pdf", 2)
        app.refreshRecent()
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        capture("launcher-1280x800")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun theMouseWheelScrollsAndCtrlWheelZoomsAroundThePointer() {
        val v = show("labelled")
        rule.onNodeWithTag("pages").performMouseInput { moveTo(center); scroll(3f) }
        rule.waitForIdle()
        assertTrue("the wheel scrolls", v.scrollY > 0)
        rule.onNodeWithTag("pages").performMultiModalInput {
            key { keyDown(Key.CtrlLeft) }
            mouse { moveTo(center); scroll(-2f) }
            key { keyUp(Key.CtrlLeft) }
        }
        rule.waitForIdle()
        assertEquals(1.1 * 1.1, v.zoom, 1e-9)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun aRightClickOpensTheMenuWithCopyFindAndGoTo() {
        val v = show("cyrillic-subset")
        rule.onNodeWithTag("pages").performMouseInput { rightClick(Offset(2f, centerY)) }
        rule.waitForIdle()
        rule.onNodeWithTag("viewer-menu").assertExists()
        rule.onNodeWithTag("menu-copy").assertIsNotEnabled()
        rule.onNodeWithTag("menu-go-to").performClick()
        rule.waitForIdle()
        assertTrue(v.goToPageOpen)
        assertEquals(null, v.contextMenu)
    }
}
