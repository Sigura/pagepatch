package com.pagepatch.desktop

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import org.jetbrains.compose.resources.stringResource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.DragData
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.ui.draganddrop.dragData
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import com.pagepatch.App
import com.pagepatch.LocalLicencesDialog
import com.pagepatch.launcher.LicencesDialog
import com.pagepatch.launcher.Notice
import com.pagepatch.launcher.notices
import com.pagepatch.launcher.resourceText
import com.pagepatch.ui.res.*
import com.pagepatch.DropHint
import com.pagepatch.AppState
import com.pagepatch.Screen
import com.pagepatch.Source
import com.pagepatch.core.fonts.FontFace
import com.pagepatch.document.DocumentOpener
import com.pagepatch.document.UriAccess
import com.pagepatch.document.Workspaces
import com.pagepatch.editor.SignatureStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.Executors

/** Files on disk: a "URI" here is the file's absolute path. */
object LocalFiles : UriAccess {
    override fun size(uri: String): Long? = File(uri).takeIf { it.isFile }?.length()
    override fun openInput(uri: String): InputStream = File(uri).inputStream()
    override fun openOutput(uri: String): OutputStream = File(uri).outputStream()
}

/** A source for a file on disk. */
fun sourceOf(file: File) = Source(file.absolutePath, file.name)

/** The system's file dialog for files to open with one of `extensions`; empty when it is cancelled. */
private fun pickFiles(multiple: Boolean, vararg extensions: String): List<File> {
    val dialog = FileDialog(null as Frame?, "PagePatch", FileDialog.LOAD)
    dialog.isMultipleMode = multiple
    dialog.setFilenameFilter { _, name -> extensions.any { name.endsWith(".$it", ignoreCase = true) } }
    dialog.isVisible = true
    return dialog.files.orEmpty().toList()
}

/**
 * The system's file dialog for where to write `suggested`; null when it is cancelled. A name typed without the
 * suggested extension gets it, as on Android; when a file already has that name, the dialog asks again with it, so
 * the overwrite is confirmed there.
 */
private fun pickTarget(suggested: String, directory: String? = null): File? {
    val dialog = FileDialog(null as Frame?, "PagePatch", FileDialog.SAVE)
    dialog.directory = directory
    dialog.file = suggested
    dialog.isVisible = true
    val name = dialog.file ?: return null
    val extension = suggested.substringAfterLast('.', "")
    if (extension.isEmpty() || name.endsWith(".$extension", ignoreCase = true)) return File(dialog.directory, name)
    val named = File(dialog.directory, "$name.$extension")
    return if (named.exists()) pickTarget(named.name, dialog.directory) else named
}

/** The dialog's file, read off the main thread; null when it can't be read. */
private suspend fun readPicked(file: File): ByteArray? = kotlinx.coroutines.withContext(Dispatchers.IO) {
    try {
        file.readBytes()
    } catch (e: java.io.IOException) {
        com.pagepatch.logWarning("Can't read $file", e)
        null
    }
}

/** Open…: a PDF from the file dialog. */
fun openFromDialog(app: AppState) {
    pickFiles(false, "pdf").firstOrNull()?.let { app.open(sourceOf(it)) }
}

/** Merge & Pages…: PDFs from the file dialog, for a new merge or `adding` to the open one. */
fun mergeFromDialog(app: AppState, adding: Boolean = false) {
    val files = pickFiles(true, "pdf").takeIf { it.isNotEmpty() } ?: return
    if (adding) app.addToMerge(files.map(::sourceOf)) else app.openMerge(files.map(::sourceOf), 0)
}

/** Opens a link in the system's browser, after the viewer's OK; the app itself makes no network request. */
private fun openUrl(url: String) {
    try {
        java.awt.Desktop.getDesktop().browse(java.net.URI(url))
    } catch (e: java.io.IOException) {
        // No browser: nothing opens, as on Android.
        com.pagepatch.logWarning("Can't open $url", e)
    } catch (e: UnsupportedOperationException) {
        com.pagepatch.logWarning("This desktop can't open links: $url", e)
    } catch (e: java.net.URISyntaxException) {
        com.pagepatch.logWarning("Not a link: $url", e)
    }
}

/** A font file as a Compose family, for the font picker's samples. */
private fun familyOf(face: FontFace): FontFamily? = File(face.file).takeIf { it.isFile }?.let { FontFamily(Font(it)) }

/** `$XDG_DATA_HOME/pagepatch`, by default `~/.local/share/pagepatch`: the recent list, workspaces, signatures and added fonts. */
fun dataDir(): File {
    // The tests keep their data in the build folder.
    System.getProperty("pagepatch.data")?.let { return File(it) }
    val data = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: (System.getProperty("user.home") + "/.local/share")
    return File(data, "pagepatch")
}

/**
 * The app's state as on Android, with the desktop's files, dialogs and renderer. Core reads on one thread and the
 * renderer draws on another; results come back to `scope`, the window's.
 */
fun desktopApp(scope: CoroutineScope, dir: File): AppState {
    val core = Executors.newSingleThreadExecutor { Thread(it, "pagepatch-core").apply { isDaemon = true } }.asCoroutineDispatcher()
    val render = Executors.newSingleThreadExecutor { Thread(it, "pagepatch-render").apply { isDaemon = true } }.asCoroutineDispatcher()
    lateinit var app: AppState
    app = AppState(
        recent = RecentStore(dir),
        opener = DocumentOpener(Files.createTempDirectory("pagepatch").toFile().apply { deleteOnExit() }, ::SkiaPageRenderer, InProcessGuard),
        files = LocalFiles,
        workspaces = Workspaces(File(dir, "workspaces")),
        fonts = desktopFonts,
        typeface = ::familyOf,
        scope = scope,
        io = Dispatchers.IO,
        core = core,
        render = render,
        requestSaveAs = { name -> pickTarget(name).let { app.saveAs(it?.absolutePath, it?.name) } },
        requestExport = { name, _ -> pickTarget(name).let { app.exportTo(it?.absolutePath, it?.name) } },
        imageDecoder = SkiaImageDecoder,
        signatureStore = SignatureStore(File(dir, "signatures")),
        requestPrint = { _, job ->
            printPdf(job) { scope.launch { (app.screen as? Screen.Viewer)?.state?.say(Res.string.print_failed) } }
        },
        requestFontFile = {
            pickFiles(false, "ttf", "otf", "ttc", "otc").firstOrNull()?.let { file -> scope.launch { app.fontFilePicked(file.name, readPicked(file)) } }
        },
        addFont = desktopFonts::add,
        requestSignatureImage = {
            pickFiles(false, "png", "gif", "jpg", "jpeg").firstOrNull()?.let { file -> scope.launch { app.signatureImagePicked(readPicked(file)) } }
        },
        requestSavePage = { name -> pickTarget(name).let { app.savePageTo(it?.absolutePath, it?.name) } },
    )
    return app
}

/** The bundled Java runtime's licence, from the runtime's own legal/ folder; null when it has none. */
private fun javaRuntimeLicence(): String? {
    val dir = File(System.getProperty("java.home"), "legal/java.base")
    val parts = listOf("LICENSE", "ASSEMBLY_EXCEPTION", "ADDITIONAL_LICENSE_INFO").map { File(dir, it) }.filter { it.isFile }
    return parts.takeIf { it.isNotEmpty() }?.joinToString("\n\n") { it.readText() }
}

/** The shared licence screen with the Linux app's own parts: Compose and Kotlin, Skia, the Java runtime. */
@Composable
internal fun DesktopLicences(onClose: () -> Unit) {
    val version = System.getProperty("jpackage.app-version") ?: "dev"
    LicencesDialog(version, {
        val runtime = javaRuntimeLicence()
        notices(desktopFonts, listOfNotNull(
            Notice("Compose Multiplatform, Skiko, Kotlin, kotlinx.coroutines", Res.string.licence_androidx, resourceText("licence_apache_2_0.txt")),
            Notice("Skia, Google", Res.string.licence_skia, resourceText("licence_skia.txt")),
            runtime?.let { text -> Notice("OpenJDK ${System.getProperty("java.version")}", Res.string.licence_openjdk) { text } },
        ))
    }, onClose)
}

/** Light or dark as the desktop is, with the licence screen. */
@Composable
fun DesktopTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        CompositionLocalProvider(LocalLicencesDialog provides { onClose -> DesktopLicences(onClose) }) {
            Surface(content = content)
        }
    }
}

/**
 * The PDFs among dropped, pasted or command-line files, as paths or `file:` URIs (what a file manager hands over).
 * Other files are left out, as on Android.
 */
fun pdfFiles(items: List<String>): List<File> = items.mapNotNull { item ->
    val file = if (item.startsWith("file:")) {
        try {
            File(java.net.URI(item))
        } catch (e: IllegalArgumentException) {
            return@mapNotNull null
        } catch (e: java.net.URISyntaxException) {
            return@mapNotNull null
        }
    } else File(item)
    file.takeIf { it.extension.equals("pdf", ignoreCase = true) }
}

/** Ctrl+V with files copied in a file manager; false when the clipboard holds no PDF, so text fields get the paste. */
private fun pasteFiles(app: AppState): Boolean {
    val clipboard = java.awt.Toolkit.getDefaultToolkit().systemClipboard
    val files = try {
        if (!clipboard.isDataFlavorAvailable(java.awt.datatransfer.DataFlavor.javaFileListFlavor)) return false
        (clipboard.getData(java.awt.datatransfer.DataFlavor.javaFileListFlavor) as List<*>).filterIsInstance<File>()
    } catch (e: java.awt.datatransfer.UnsupportedFlavorException) {
        return false
    } catch (e: java.io.IOException) {
        com.pagepatch.logWarning("Can't read the clipboard", e)
        return false
    } catch (e: IllegalStateException) {
        // Another app holds the clipboard right now.
        return false
    }
    val pdfs = pdfFiles(files.map { it.absolutePath })
    if (pdfs.isEmpty()) return false
    app.receive(pdfs.map(::sourceOf))
    return true
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun DesktopContent(app: AppState) {
    val clipboard = LocalClipboardManager.current
    var dropping by remember { mutableStateOf(false) }
    val drop = remember {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) { dropping = true }
            override fun onExited(event: DragAndDropEvent) { dropping = false }
            override fun onEnded(event: DragAndDropEvent) { dropping = false }
            override fun onDrop(event: DragAndDropEvent): Boolean {
                dropping = false
                val files = (event.dragData() as? DragData.FilesList)?.readFiles().orEmpty()
                val pdfs = pdfFiles(files)
                if (pdfs.isEmpty()) return false
                app.receive(pdfs.map(::sourceOf))
                return true
            }
        }
    }
    Box(
        Modifier.fillMaxSize()
            .dragAndDropTarget(shouldStartDragAndDrop = { it.dragData() is DragData.FilesList }, target = drop)
            .onPreviewKeyEvent { e -> e.type == KeyEventType.KeyDown && e.isCtrlPressed && e.key == Key.V && pasteFiles(app) },
    ) {
        App(
            app,
            onOpenPicker = { openFromDialog(app) },
            onOpenUrl = ::openUrl,
            onCopy = { clipboard.setText(AnnotatedString(it)) },
            onMergePicker = { mergeFromDialog(app) },
            onAddToMerge = { mergeFromDialog(app, adding = true) },
        )
        if (dropping) DropHint()
    }
}

fun main(args: Array<String>) {
    // A file manager's "Open with" passes one or more files; several open in Merge & Pages, as on Android.
    val given = pdfFiles(args.toList())
    val dir = dataDir()
    val prefs = loadWindowPrefs(dir)?.let { placeOnScreens(it, screenBounds()) }
    application {
        val scope = rememberCoroutineScope()
        val app = remember { desktopApp(scope, dir) }
        LaunchedEffect(Unit) { if (given.isNotEmpty()) app.receive(given.map(::sourceOf)) }
        val window = rememberWindowState(
            placement = if (prefs?.maximized == true) WindowPlacement.Maximized else WindowPlacement.Floating,
            position = if (prefs?.x != null && prefs.y != null) WindowPosition(prefs.x.dp, prefs.y.dp) else WindowPosition.PlatformDefault,
            width = (prefs?.width ?: 1100).dp,
            height = (prefs?.height ?: 800).dp,
        )
        var licences by remember { mutableStateOf(false) }
        fun quit() {
            val pos = window.position
            saveWindowPrefs(dir, WindowPrefs(
                window.size.width.value.toInt(), window.size.height.value.toInt(),
                if (pos.isSpecified) pos.x.value.toInt() else null, if (pos.isSpecified) pos.y.value.toInt() else null,
                window.placement == WindowPlacement.Maximized,
            ))
            app.release(finishing = true)
            exitApplication()
        }
        Window(
            onCloseRequest = ::quit,
            state = window,
            title = windowTitle(app, stringResource(Res.string.app_name), stringResource(Res.string.merge_title)),
        ) {
            DesktopMenuBar(app, MenuActions(
                open = { openFromDialog(app) },
                merge = { mergeFromDialog(app) },
                licences = { licences = true },
                quit = ::quit,
            ))
            DesktopTheme {
                DesktopContent(app)
                if (licences) DesktopLicences { licences = false }
            }
        }
    }
}

/** The screens' bounds (x, y, width, height); none without a display. */
private fun screenBounds(): List<IntArray> {
    val env = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
    if (java.awt.GraphicsEnvironment.isHeadless()) return emptyList()
    return env.screenDevices.map { d -> d.defaultConfiguration.bounds.let { intArrayOf(it.x, it.y, it.width, it.height) } }
}
