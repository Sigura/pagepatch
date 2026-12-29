package com.pagepatch

import com.pagepatch.ui.res.*
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.pagepatch.crash.CrashActivity
import com.pagepatch.crash.CrashHandler
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.core.content.FileProvider
import android.view.DragEvent
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.isShiftPressed
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import androidx.compose.ui.input.key.type
import com.pagepatch.document.isPdf
import com.pagepatch.document.DocumentOpener
import com.pagepatch.document.Incoming
import com.pagepatch.document.UriAccess
import com.pagepatch.document.Workspaces
import com.pagepatch.document.parseIntent
import com.pagepatch.fonts.AppFonts
import com.pagepatch.recent.RecentFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private val scope: CoroutineScope = MainScope()
    private val coreThread: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "pagepatch-core") }
    private val renderThread: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "pagepatch-render") }
    lateinit var app: AppState
        private set

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) openPicked(uri)
    }

    private val createDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        if (uri == null) app.saveAs(null, null) else {
            keepGrant(uri, write = true)
            named(listOf(uri)) { app.saveAs(uri.toString(), it[0]) }
        }
    }

    private val exportPdf = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        if (uri == null) app.exportTo(null, null) else {
            keepGrant(uri, write = true)
            named(listOf(uri)) { app.exportTo(uri.toString(), it[0]) }
        }
    }

    private val savePage = registerForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        if (uri == null) app.savePageTo(null, null) else named(listOf(uri)) { app.savePageTo(uri.toString(), it[0]) }
    }

    private val exportZip = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) app.exportTo(null, null) else named(listOf(uri)) { app.exportTo(uri.toString(), it[0]) }
    }

    /** A PNG, GIF or JPEG signature for the Sign tool, read whole (they are small) off the main thread. */
    private val signaturePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { it.readBytes() }
                } catch (e: IOException) {
                    null
                }
            }
            app.signatureImagePicked(bytes)
        }
    }

    private val fontPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        scope.launch {
            val (name, bytes) = withContext(Dispatchers.IO) {
                val name = try {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                } catch (e: IllegalArgumentException) {
                    null
                }
                val bytes = try {
                    contentResolver.openInputStream(uri)?.use { it.readBytes() }
                } catch (e: IOException) {
                    null
                }
                name to bytes
            }
            app.fontFilePicked(name, bytes)
        }
    }

    /** PDFs for Merge & Pages: a new merge from the launcher, or more files for the open one. */
    private var addingToMerge = false
    private val mergePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        uris.forEach { keepGrant(it, write = false) }
        val adding = addingToMerge
        named(uris) { names ->
            val sources = uris.mapIndexed { i, u -> Source(u.toString(), names[i]) }
            if (adding) app.addToMerge(sources) else app.openMerge(sources, 0)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A crash the screen couldn't show (the app was in the background) is shown now. A file sent with it goes
        // along, and the crash screen opens it when it's closed.
        if (CrashHandler.hasPending(this)) {
            startActivity(CrashActivity.passOn(intent, this, CrashActivity::class.java))
            finish()
            return
        }
        enableEdgeToEdge()
        val application = application as PagepatchApp
        val fonts = AppFonts(assets, File(filesDir, "fonts"), File(filesDir, "font-index.json"), appVersion())
        app = AppState(
            recent = RecentFiles(getSharedPreferences("recent", MODE_PRIVATE), ::grantedUris, thumbDir = File(filesDir, "thumbnails")),
            opener = DocumentOpener(File(cacheDir, "documents"), application::renderer, com.pagepatch.crash.PdfGuard),
            files = ContentUris(),
            workspaces = Workspaces(File(filesDir, "workspaces")),
            fonts = fonts,
            typeface = { face -> fonts.typeface(face)?.let { androidx.compose.ui.text.font.FontFamily(it) } },
            scope = scope,
            io = Dispatchers.IO,
            core = coreThread.asCoroutineDispatcher(),
            render = renderThread.asCoroutineDispatcher(),
            requestSaveAs = { name -> createDocument.launch(name) },
            requestExport = { name, zip -> if (zip) exportZip.launch(name) else exportPdf.launch(name) },
            share = ::shareFile,
            shareDir = File(cacheDir, "share"),
            imageDecoder = com.pagepatch.render.BitmapImageDecoder,
            requestPrint = { name, job ->
                val adapter = com.pagepatch.print.PdfPrintAdapter(job.name, job.bytes, job.pageCount, scope, coreThread.asCoroutineDispatcher(), Dispatchers.IO)
                getSystemService(android.print.PrintManager::class.java)?.print(name, adapter, null)
            },
            signatureStore = com.pagepatch.editor.SignatureStore(File(filesDir, "signatures")),
            requestSignatureImage = { signaturePicker.launch(arrayOf("image/png", "image/gif", "image/jpeg")) },
            // Providers label fonts inconsistently, often as octet-stream; the file itself is checked when it's added.
            requestFontFile = { fontPicker.launch(arrayOf("font/*", "application/x-font-ttf", "application/x-font-otf", "application/vnd.ms-opentype", "application/font-sfnt", "application/octet-stream")) },
            addFont = fonts::add,
            onRecentChanged = ::recentShortcuts,
            requestSavePage = { name -> savePage.launch(name) },
            leave = ::finish,
        )
        val restore = savedInstanceState?.getString(KEY_WORKSPACE)
        if (restore != null) {
            app.returnToSender = savedInstanceState.getBoolean(KEY_RETURN_TO_SENDER)
            app.restore(restore)
        } else handle(intent)
        setContent {
            AppTheme {
                var dropping by remember { mutableStateOf(false) }
                val drop = remember {
                    object : DragAndDropTarget {
                        override fun onEntered(event: DragAndDropEvent) { dropping = true }
                        override fun onExited(event: DragAndDropEvent) { dropping = false }
                        override fun onEnded(event: DragAndDropEvent) { dropping = false }
                        override fun onDrop(event: DragAndDropEvent): Boolean {
                            dropping = false
                            return dropped(event.toAndroidDragEvent())
                        }
                    }
                }
                Surface(
                    Modifier.fillMaxSize()
                        .dragAndDropTarget(shouldStartDragAndDrop = { e -> e.mimeTypes().any { it == "application/pdf" || it == "application/octet-stream" || it == "*/*" } }, target = drop)
                        .onPreviewKeyEvent { e -> e.type == KeyEventType.KeyDown && e.isCtrlPressed && e.key == Key.V && paste() }
                        // After the screens: edit mode and text fields keep their own Ctrl+S and Ctrl+W.
                        .onKeyEvent { e -> e.type == KeyEventType.KeyDown && e.isCtrlPressed && !e.isShiftPressed && shortcut(e.key) },
                ) {
                    App(
                        app, onOpenPicker = { picker.launch(arrayOf("application/pdf")) }, onOpenUrl = ::openUrl, onCopy = ::copy,
                        onMergePicker = { addingToMerge = false; mergePicker.launch(arrayOf("application/pdf")) },
                        onAddToMerge = { addingToMerge = true; mergePicker.launch(arrayOf("application/pdf")) },
                    )
                    if (dropping) DropHint()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::app.isInitialized) return
        app.savePosition()
        app.workspaceId?.let { outState.putString(KEY_WORKSPACE, it) }
        outState.putBoolean(KEY_RETURN_TO_SENDER, app.returnToSender)
    }

    override fun onStop() {
        super.onStop()
        if (!::app.isInitialized) return
        app.savePosition()
    }

    override fun onDestroy() {
        if (::app.isInitialized) app.release(isFinishing)
        scope.cancel()
        coreThread.shutdown()
        renderThread.shutdown()
        super.onDestroy()
    }

    private fun handle(intent: Intent?) {
        when (val incoming = intent?.let { parseIntent(it, ::typeOf) }) {
            null -> {}
            is Incoming.Open -> {
                app.returnToSender = !intent.getBooleanExtra(EXTRA_OWN_SHORTCUT, false)
                keepGrant(incoming.uri, incoming.writable)
                named(listOf(incoming.uri)) { app.open(Source(incoming.uri.toString(), it[0], incoming.mode)) }
            }
            is Incoming.Merge -> {
                app.returnToSender = true
                named(incoming.uris) { names -> app.openMerge(incoming.uris.mapIndexed { i, u -> Source(u.toString(), names[i]) }, incoming.skipped) }
            }
            Incoming.PickFile -> {
                app.returnToSender = false
                picker.launch(arrayOf("application/pdf"))
            }
            Incoming.PickForMerge -> {
                app.returnToSender = false
                addingToMerge = false
                mergePicker.launch(arrayOf("application/pdf"))
            }
        }
    }

    /** Ctrl+O, Ctrl+S and Ctrl+W, as the Linux app's File menu has them; false for other keys. */
    private fun shortcut(key: Key): Boolean {
        val viewer = app.screen is Screen.Viewer
        when {
            key == Key.O -> picker.launch(arrayOf("application/pdf"))
            key == Key.S && viewer && app.unsaved && !app.writing -> app.save()
            key == Key.W && (viewer || app.screen is Screen.Merge) -> app.closeViewer()
            else -> return false
        }
        return true
    }

    /** Lists the shortcuts in the system's keyboard shortcuts screen (Meta+/). */
    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        fun ctrl(label: Int, key: Int) = KeyboardShortcutInfo(getString(label), key, KeyEvent.META_CTRL_ON)
        data.add(KeyboardShortcutGroup(getString(R.string.app_name), listOf(
            ctrl(R.string.shortcut_open_file, KeyEvent.KEYCODE_O),
            ctrl(R.string.key_save, KeyEvent.KEYCODE_S),
            ctrl(R.string.key_print, KeyEvent.KEYCODE_P),
            ctrl(R.string.key_find, KeyEvent.KEYCODE_F),
            ctrl(R.string.key_go_to_page, KeyEvent.KEYCODE_G),
            ctrl(R.string.key_undo, KeyEvent.KEYCODE_Z),
            ctrl(R.string.close, KeyEvent.KEYCODE_W),
        )))
    }

    /** The app icon's long-press menu lists the last two files that can still be opened, after Open file and Merge & Pages. */
    private fun recentShortcuts(recent: List<com.pagepatch.recent.RecentFile>) {
        val shortcuts = recent.filter { it.available }.take(2).mapIndexed { i, r ->
            androidx.core.content.pm.ShortcutInfoCompat.Builder(this, "recent-$i")
                .setShortLabel(r.name)
                .setIcon(androidx.core.graphics.drawable.IconCompat.createWithResource(this, R.drawable.ic_shortcut_file))
                .setIntent(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(r.uri), "application/pdf").setClass(this, MainActivity::class.java).putExtra(EXTRA_OWN_SHORTCUT, true))
                .build()
        }
        androidx.core.content.pm.ShortcutManagerCompat.setDynamicShortcuts(this, shortcuts)
    }

    /** PDFs dragged onto the window from another app (DeX, desktop windowing, split screen). */
    private fun dropped(event: DragEvent): Boolean {
        val clip = event.clipData ?: return false
        // Without this the other app's content URIs can't be read.
        requestDragAndDropPermissions(event)
        return receive(clip)
    }

    /** Ctrl+V with PDFs on the clipboard (copied in a file manager); a text clipboard is left to text fields. */
    fun paste(): Boolean {
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip ?: return false
        return receive(clip)
    }

    private fun receive(clip: ClipData): Boolean {
        val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        val described = (0 until clip.description.mimeTypeCount).map { clip.description.getMimeType(it) }
        // The clip's own types (often text/uri-list) only count when they say PDF; otherwise the path decides.
        val pdfs = uris.filter { isPdf(typeOf(it) ?: described.firstOrNull { d -> d == "application/pdf" }, it) }
        if (pdfs.isEmpty()) return false
        named(pdfs) { names -> app.receive(pdfs.mapIndexed { i, u -> Source(u.toString(), names[i]) }) }
        return true
    }

    private fun openPicked(uri: Uri) {
        keepGrant(uri, write = true)
        named(listOf(uri)) { app.open(Source(uri.toString(), it[0])) }
    }

    /** The files' names, asked of their providers off the main thread (each is a query), then `then` on it. */
    private fun named(uris: List<Uri>, then: (List<String>) -> Unit) {
        scope.launch { then(withContext(Dispatchers.IO) { uris.map(::displayName) }) }
    }

    /** Keeps the grant across restarts when the provider allows it; otherwise the file opens now and its recent entry lapses. */
    private fun keepGrant(uri: Uri, write: Boolean) {
        if (uri.scheme != "content") return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or (if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0))
        } catch (_: SecurityException) {
            // Most shared URIs carry a one-time grant, which can't be persisted.
        }
    }

    // A replayed intent can carry a URI whose grant has lapsed: the provider then throws SecurityException, and the
    // open that follows shows the file as unreadable.
    private fun displayName(uri: Uri): String {
        if (uri.scheme == "content") {
            try {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) return c.getString(0)
                }
            } catch (e: SecurityException) {
                logWarning("No access to the name of $uri", e)
            } catch (e: IllegalArgumentException) {
                logWarning("No name for $uri", e)
            }
        }
        return uri.lastPathSegment ?: uri.toString()
    }

    private fun typeOf(uri: Uri): String? = try {
        contentResolver.getType(uri)
    } catch (e: SecurityException) {
        logWarning("No access to the type of $uri", e)
        null
    }

    private inner class ContentUris : UriAccess {
        override fun size(uri: String): Long? {
            val u = Uri.parse(uri)
            if (u.scheme == "file") return u.path?.let { File(it).length() }
            return contentResolver.query(u, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
            }
        }

        override fun openInput(uri: String) = contentResolver.openInputStream(Uri.parse(uri)) ?: throw IOException("The provider returned no data")

        override fun openOutput(uri: String) = contentResolver.openOutputStream(Uri.parse(uri), "wt") ?: throw IOException("The provider gave nothing to write to")
    }

    private fun shareFile(file: File, name: String) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND).setType(if (file.extension == "png") "image/png" else "application/pdf").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, getString(R.string.share_with)))
    }

    @Suppress("DEPRECATION")
    private fun appVersion(): Long {
        val info = packageManager.getPackageInfo(packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    private fun grantedUris(): Set<String> =
        contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri.toString() }.toSet()

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_app_for_link, Toast.LENGTH_SHORT).show()
        }
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
        // Android 13 and later confirm a copy themselves.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    private companion object {
        const val KEY_WORKSPACE = "workspace"
        const val KEY_RETURN_TO_SENDER = "returnToSender"
        /** On the recent-file shortcuts: the user started the app themselves, so Back from the file shows the launcher. */
        const val EXTRA_OWN_SHORTCUT = "com.pagepatch.extra.OWN_SHORTCUT"
    }
}

/** Light or dark as the system is, in the wallpaper's colours on Android 12 and later; with the licence screen. */
@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = androidx.compose.ui.platform.LocalContext.current
    val colors = when {
        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S ->
            if (dark) androidx.compose.material3.dynamicDarkColorScheme(context) else androidx.compose.material3.dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors) {
        androidx.compose.runtime.CompositionLocalProvider(LocalLicencesDialog provides { onClose -> AndroidLicences(onClose) }, content = content)
    }
}

/** The shared licence screen with the app's version, the bundled fonts from the assets and AndroidX. */
@Composable
private fun AndroidLicences(onClose: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val version = androidx.compose.runtime.remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    val fonts = androidx.compose.runtime.remember { AppFonts(context.assets, File(context.filesDir, "fonts"), File(context.filesDir, "font-index.json"), 0) }
    com.pagepatch.launcher.LicencesDialog(version, {
        com.pagepatch.launcher.notices(fonts, listOf(
            com.pagepatch.launcher.Notice(
                "AndroidX, Jetpack Compose, Kotlin, kotlinx.coroutines",
                Res.string.licence_androidx,
                com.pagepatch.launcher.resourceText("licence_apache_2_0.txt"),
            ),
        ))
    }, onClose)
}
