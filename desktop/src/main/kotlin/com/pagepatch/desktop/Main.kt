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
import androidx.compose.ui.window.rememberWindowState
import com.pagepatch.App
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

/** The system's file dialog for where to write `suggested`; null when it is cancelled. */
private fun pickTarget(suggested: String): File? {
    val dialog = FileDialog(null as Frame?, "PagePatch", FileDialog.SAVE)
    dialog.file = suggested
    dialog.isVisible = true
    val name = dialog.file ?: return null
    return File(dialog.directory, name)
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

/** `$XDG_DATA_HOME/pagepatch`, by default `~/.local/share/pagepatch`: the recent list, workspaces and signatures. */
fun dataDir(): File {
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
        requestSignatureImage = {
            pickFiles(false, "png", "gif", "jpg", "jpeg").firstOrNull()?.let { file ->
                val format = when (file.extension.lowercase()) {
                    "png" -> "png"
                    "gif" -> "gif"
                    else -> "jpeg"
                }
                app.signatureImagePicked(file.readBytes(), format)
            }
        },
    )
    return app
}

/** Light or dark as the desktop is. */
@Composable
fun DesktopTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
        Surface(content = content)
    }
}

@Composable
fun DesktopContent(app: AppState) {
    val clipboard = LocalClipboardManager.current
    App(
        app,
        onOpenPicker = { pickFiles(false, "pdf").firstOrNull()?.let { app.open(sourceOf(it)) } },
        onOpenUrl = ::openUrl,
        onCopy = { clipboard.setText(AnnotatedString(it)) },
        onMergePicker = { pickFiles(true, "pdf").takeIf { it.isNotEmpty() }?.let { files -> app.openMerge(files.map(::sourceOf), 0) } },
        onAddToMerge = { pickFiles(true, "pdf").takeIf { it.isNotEmpty() }?.let { files -> app.addToMerge(files.map(::sourceOf)) } },
    )
}

fun main(args: Array<String>) {
    val first = args.firstOrNull()?.let { File(it) }
    application {
        val scope = rememberCoroutineScope()
        val app = remember { desktopApp(scope, dataDir()) }
        LaunchedEffect(Unit) { first?.let { app.open(sourceOf(it)) } }
        val title = (app.screen as? Screen.Viewer)?.state?.document?.name?.let { "$it — PagePatch" } ?: "PagePatch"
        Window(
            onCloseRequest = { app.release(finishing = true); exitApplication() },
            state = rememberWindowState(width = 1100.dp, height = 800.dp),
            title = title,
            onPreviewKeyEvent = { e ->
                // Ctrl+O opens a file from any screen; Ctrl+W closes the one shown.
                when {
                    e.type != KeyEventType.KeyDown || !e.isCtrlPressed -> false
                    e.key == Key.O -> { pickFiles(false, "pdf").firstOrNull()?.let { app.open(sourceOf(it)) }; true }
                    e.key == Key.W && app.screen is Screen.Viewer -> { app.closeViewer(); true }
                    else -> false
                }
            },
        ) {
            DesktopTheme { DesktopContent(app) }
        }
    }
}
