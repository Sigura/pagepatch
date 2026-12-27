package com.pagepatch.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.pagepatch.UiText
import com.pagepatch.document.DocumentOpener
import com.pagepatch.document.OpenResult
import com.pagepatch.launcher.DamagedScreen
import com.pagepatch.launcher.LauncherScreen
import com.pagepatch.launcher.OpeningScreen
import com.pagepatch.launcher.PasswordDialog
import com.pagepatch.recent.RecentFile
import com.pagepatch.ui.res.Res
import com.pagepatch.ui.res.error_unreadable
import com.pagepatch.viewer.FindBar
import com.pagepatch.viewer.Pages
import com.pagepatch.viewer.Panel
import com.pagepatch.viewer.ScrollHandle
import com.pagepatch.viewer.SelectionBar
import com.pagepatch.viewer.SelectionHandles
import com.pagepatch.viewer.SidePanel
import com.pagepatch.viewer.ViewerDialogs
import com.pagepatch.viewer.ViewerState
import com.pagepatch.viewer.ViewerTopBar
import com.pagepatch.viewer.handleKey
import com.pagepatch.viewer.wideWindow
import com.pagepatch.editor.expandedWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import androidx.compose.ui.graphics.asSkiaBitmap
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.math.roundToInt

sealed interface Screen {
    data object Launcher : Screen
    class Opening(val name: String) : Screen
    class Password(val file: File, val wrong: Boolean) : Screen
    class Damaged(val name: String, val reason: UiText) : Screen
    class Viewer(val file: File, val state: ViewerState) : Screen
}

/**
 * The desktop app: the launcher's recent files, then one document in the viewer. Core reads on one thread and the
 * renderer draws on another, as on Android; results come back to `scope`, the window's.
 */
class DesktopApp(private val scope: CoroutineScope, private val store: RecentStore) {
    private val core = Executors.newSingleThreadExecutor { Thread(it, "pagepatch-core").apply { isDaemon = true } }.asCoroutineDispatcher()
    private val render = Executors.newSingleThreadExecutor { Thread(it, "pagepatch-render").apply { isDaemon = true } }.asCoroutineDispatcher()
    private val opener = DocumentOpener(Files.createTempDirectory("pagepatch").toFile().apply { deleteOnExit() }, ::SkiaPageRenderer, InProcessGuard)

    var screen by mutableStateOf<Screen>(Screen.Launcher)
        private set
    var recent by mutableStateOf(store.list())
        private set
    private var opening: Job? = null

    fun open(file: File, password: String? = null) {
        closeViewer()
        screen = Screen.Opening(file.name)
        opening = scope.launch {
            val bytes = try {
                withContext(Dispatchers.IO) { file.readBytes() }
            } catch (e: IOException) {
                screen = Screen.Damaged(file.name, UiText.of(e.message, Res.string.error_unreadable))
                return@launch
            }
            // A file core can't read opens as the renderer shows it, view only, as on Android.
            val result = withContext(core) { opener.open(file.name, bytes, password, viewOnly = true) }
            screen = when (result) {
                OpenResult.NeedsPassword -> Screen.Password(file, wrong = false)
                OpenResult.WrongPassword -> Screen.Password(file, wrong = true)
                is OpenResult.Damaged -> Screen.Damaged(file.name, result.reason)
                is OpenResult.CrashedBefore -> Screen.Damaged(file.name, UiText.raw(""))
                is OpenResult.Opened -> {
                    val doc = result.document
                    val path = file.absolutePath
                    println("pagepatch: ${file.name} has ${doc.pageCount} pages")
                    val last = store.find(path)
                    store.opened(path, file.name, System.currentTimeMillis(), doc.pageCount)
                    recent = store.list()
                    saveThumbnail(path, doc)
                    val v = ViewerState(doc, scope, core, render, last?.lastPage ?: 0, last?.zoom ?: 1.0, last?.bookmarks.orEmpty()) { store.setBookmarks(path, it) }
                    doc.viewOnly?.let { v.say(it) }
                    Screen.Viewer(file, v)
                }
            }
        }
    }

    /** Page 1 for the recent list, drawn on the render thread and kept as a PNG. */
    private fun saveThumbnail(path: String, doc: com.pagepatch.document.ViewerDocument) {
        scope.launch {
            val png = withContext(render) {
                val g = doc.geometry.firstOrNull()
                if (g == null || doc.isClosed || g.width <= 0.0) return@withContext null
                val h = (THUMB_WIDTH * g.height / g.width).roundToInt().coerceIn(1, 4 * THUMB_WIDTH)
                com.pagepatch.render.renderOrNull("The recent-files thumbnail") {
                    val page = doc.renderer.render(0, THUMB_WIDTH, h).asSkiaBitmap()
                    Image.makeFromBitmap(page).encodeToData(EncodedImageFormat.PNG)?.bytes
                }
            } ?: return@launch
            withContext(Dispatchers.IO) { store.saveThumbnail(path, png) }
            recent = store.list()
        }
    }

    fun submitPassword(password: String) {
        val s = screen as? Screen.Password ?: return
        open(s.file, password)
    }

    fun cancelOpening() {
        opening?.cancel()
        screen = Screen.Launcher
    }

    /** Back to the launcher; the page and zoom are kept for the next time the file opens. */
    fun closeViewer() {
        opening?.cancel()
        val s = screen as? Screen.Viewer
        if (s != null) {
            store.savePosition(s.file.absolutePath, s.state.position, s.state.zoom)
            s.state.close()
            recent = store.list()
        }
        screen = Screen.Launcher
    }

    fun thumbnailOf(entry: RecentFile): File? = store.thumbnail(entry.uri)

    fun remove(entry: RecentFile) {
        store.remove(entry.uri)
        recent = store.list()
    }

    fun clearRecent() {
        store.clear()
        recent = store.list()
    }

    private companion object {
        const val THUMB_WIDTH = 192
    }
}

/** The system's file dialog for one PDF; null when it is cancelled. */
private fun pickPdf(): File? {
    val dialog = FileDialog(null as Frame?, "PagePatch", FileDialog.LOAD)
    dialog.setFilenameFilter { _, name -> name.endsWith(".pdf", ignoreCase = true) }
    dialog.isVisible = true
    val name = dialog.file ?: return null
    return File(dialog.directory, name)
}

/** Opens a link in the system's browser, after the viewer's OK; the app itself makes no network request. */
private fun openUrl(url: String) {
    try {
        java.awt.Desktop.getDesktop().browse(java.net.URI(url))
    } catch (e: IOException) {
        // No browser: nothing opens, as on Android.
        com.pagepatch.logWarning("Can't open $url", e)
    } catch (e: UnsupportedOperationException) {
        com.pagepatch.logWarning("This desktop can't open links: $url", e)
    } catch (e: java.net.URISyntaxException) {
        com.pagepatch.logWarning("Not a link: $url", e)
    }
}

@Composable
private fun DesktopViewer(state: ViewerState, onClose: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val onCopy: (String) -> Unit = { clipboard.setText(AnnotatedString(it)) }
    val focus = remember { FocusRequester() }
    val snackbar = remember { SnackbarHostState() }
    val wide = expandedWindow
    LaunchedEffect(wide) { if (!wide) state.showTwoPages(false) }
    val messageText = state.message?.let { stringResource(it) }
    LaunchedEffect(messageText) {
        if (messageText != null) {
            snackbar.showSnackbar(messageText)
            state.dismissMessage()
        }
    }
    var focused by remember { mutableStateOf(true) }
    LaunchedEffect(focused) { if (!focused) focus.requestFocus() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    var barsHeight by remember { mutableStateOf(0) }
    Box(
        Modifier
            .fillMaxSize()
            .background(if (state.night) Color(0xFF202020) else Color(0xFFE0E0E0))
            .onFocusChanged { focused = it.hasFocus }
            .focusRequester(focus)
            .focusable()
            .semantics { contentDescription = state.document.name }
            .onPreviewKeyEvent { e -> e.type == KeyEventType.KeyDown && handleKey(state, e.key, e.isCtrlPressed, e.isShiftPressed, onCopy) {} },
    ) {
        Row(Modifier.fillMaxSize()) {
            if (wideWindow && state.panel != Panel.NONE) SidePanel(state, Modifier.width(320.dp).fillMaxHeight())
            Box(Modifier.weight(1f).fillMaxHeight()) {
                Pages(state, null)
                SelectionHandles(state)
                ScrollHandle(state, if (state.showBars) barsHeight else 0, Modifier.align(Alignment.CenterEnd))
            }
        }
        Column(Modifier.fillMaxWidth().align(Alignment.TopCenter).onSizeChanged { barsHeight = it.height }) {
            if (state.showBars) ViewerTopBar(state, onClose, unsaved = false, writing = false, onSave = {}, onShare = null, onPrint = null, onEdit = null, onSharePage = null)
            if (state.findOpen) FindBar(state)
        }
        if (state.selection != null) SelectionBar(state, onCopy, Modifier.align(Alignment.BottomCenter))
        if (!wideWindow && state.panel != Panel.NONE) SidePanel(state, Modifier.fillMaxSize())
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
    ViewerDialogs(state, onCopy, ::openUrl)
}

@Composable
fun DesktopContent(app: DesktopApp) {
    when (val s = app.screen) {
        Screen.Launcher -> LauncherScreen(
            app.recent,
            onOpenPicker = { pickPdf()?.let(app::open) },
            onOpenRecent = { app.open(File(it.uri)) },
            onRemove = app::remove,
            thumbnail = { app.thumbnailOf(it) },
            onMerge = null,
            onClearRecent = app::clearRecent,
        )
        is Screen.Opening -> OpeningScreen(s.name, null, app::cancelOpening)
        is Screen.Password -> PasswordDialog(s.file.name, s.wrong, app::submitPassword, app::closeViewer)
        is Screen.Damaged -> DamagedScreen(s.name, s.reason.text(), app::closeViewer)
        is Screen.Viewer -> DesktopViewer(s.state, app::closeViewer)
    }
}

/** Light or dark as the desktop is. */
@Composable
fun DesktopTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Surface(content = content)
    }
}

fun main(args: Array<String>) {
    val first = args.firstOrNull()?.let { File(it) }
    application {
        val scope = rememberCoroutineScope()
        val app = remember { DesktopApp(scope, RecentStore(RecentStore.defaultDir())) }
        LaunchedEffect(Unit) { first?.let(app::open) }
        val title = (app.screen as? Screen.Viewer)?.file?.name?.let { "$it — PagePatch" } ?: "PagePatch"
        Window(
            onCloseRequest = { app.closeViewer(); exitApplication() },
            state = rememberWindowState(width = 1100.dp, height = 800.dp),
            title = title,
            onPreviewKeyEvent = { e ->
                // Ctrl+O opens a file from any screen; Ctrl+W closes the one shown.
                when {
                    e.type != KeyEventType.KeyDown || !e.isCtrlPressed -> false
                    e.key == Key.O -> { pickPdf()?.let(app::open); true }
                    e.key == Key.W && app.screen is Screen.Viewer -> { app.closeViewer(); true }
                    else -> false
                }
            },
        ) {
            DesktopTheme { DesktopContent(app) }
        }
    }
}
