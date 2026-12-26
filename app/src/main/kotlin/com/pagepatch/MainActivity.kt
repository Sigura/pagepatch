package com.pagepatch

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
import androidx.compose.foundation.background
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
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
        if (uri != null) keepGrant(uri, write = true)
        app.saveAs(uri?.toString(), uri?.let(::displayName))
    }

    private val exportPdf = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        if (uri != null) keepGrant(uri, write = true)
        app.exportTo(uri?.toString(), uri?.let(::displayName))
    }

    private val exportZip = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        app.exportTo(uri?.toString(), uri?.let(::displayName))
    }

    /** A PNG, GIF or JPEG signature for the Sign tool, read whole (they are small) off the main thread. */
    private val signaturePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        scope.launch {
            val format = when (typeOf(uri)) {
                "image/png" -> "png"
                "image/gif" -> "gif"
                "image/jpeg" -> "jpeg"
                else -> null
            }
            val bytes = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openInputStream(uri)?.use { it.readBytes() }
                } catch (e: IOException) {
                    null
                }
            }
            app.signatureImagePicked(bytes, format)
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
        val sources = uris.map { Source(it.toString(), displayName(it)) }
        if (addingToMerge) app.addToMerge(sources) else app.openMerge(sources, 0)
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
            opener = DocumentOpener(File(cacheDir, "documents"), application::renderer),
            files = ContentUris(),
            workspaces = Workspaces(File(filesDir, "workspaces")),
            fonts = fonts,
            typeface = fonts::typeface,
            scope = scope,
            io = Dispatchers.IO,
            core = coreThread.asCoroutineDispatcher(),
            render = renderThread.asCoroutineDispatcher(),
            requestSaveAs = { name -> createDocument.launch(name) },
            requestExport = { name, zip -> if (zip) exportZip.launch(name) else exportPdf.launch(name) },
            share = ::shareFile,
            shareDir = File(cacheDir, "share"),
            imageDecoder = com.pagepatch.render.BitmapImageDecoder,
            requestPrint = { name, adapter -> getSystemService(android.print.PrintManager::class.java)?.print(name, adapter, null) },
            signatureStore = com.pagepatch.editor.SignatureStore(File(filesDir, "signatures")),
            requestSignatureImage = { signaturePicker.launch(arrayOf("image/png", "image/gif", "image/jpeg")) },
            // Providers label fonts inconsistently, often as octet-stream; the file itself is checked when it's added.
            requestFontFile = { fontPicker.launch(arrayOf("font/*", "application/x-font-ttf", "application/x-font-otf", "application/vnd.ms-opentype", "application/font-sfnt", "application/octet-stream")) },
            addFont = fonts::add,
        )
        val restore = savedInstanceState?.getString(KEY_WORKSPACE)
        if (restore != null) app.restore(restore) else handle(intent)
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
                        .onPreviewKeyEvent { e -> e.type == KeyEventType.KeyDown && e.isCtrlPressed && e.key == Key.V && paste() },
                ) {
                    App(
                        app, onOpenPicker = { picker.launch(arrayOf("application/pdf")) }, onOpenUrl = ::openUrl, onCopy = ::copy,
                        onMergePicker = { addingToMerge = false; mergePicker.launch(arrayOf("application/pdf")) },
                        onAddToMerge = { addingToMerge = true; mergePicker.launch(arrayOf("application/pdf")) },
                    )
                    if (dropping) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)).testTag("drop-target"), contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.drop_to_open), style = MaterialTheme.typography.titleLarge)
                        }
                    }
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
                keepGrant(incoming.uri, incoming.writable)
                app.open(Source(incoming.uri.toString(), displayName(incoming.uri), incoming.mode, incoming.writable))
            }
            is Incoming.Merge -> app.openMerge(incoming.uris.map { Source(it.toString(), displayName(it)) }, incoming.skipped)
        }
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
        app.receive(pdfs.map { Source(it.toString(), displayName(it)) })
        return true
    }

    private fun openPicked(uri: Uri) {
        keepGrant(uri, write = true)
        app.open(Source(uri.toString(), displayName(uri)))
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
                android.util.Log.w("PagePatch", "No access to the name of $uri", e)
            } catch (e: IllegalArgumentException) {
                android.util.Log.w("PagePatch", "No name for $uri", e)
            }
        }
        return uri.lastPathSegment ?: uri.toString()
    }

    private fun typeOf(uri: Uri): String? = try {
        contentResolver.getType(uri)
    } catch (e: SecurityException) {
        android.util.Log.w("PagePatch", "No access to the type of $uri", e)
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

        override fun canWrite(uri: String): Boolean {
            val u = Uri.parse(uri)
            if (u.scheme == "file") return u.path?.let { File(it).canWrite() } == true
            // A temporary grant comes with the intent's flags (Source.writable); a lasting one is persisted.
            return contentResolver.persistedUriPermissions.any { it.uri == u && it.isWritePermission }
        }
    }

    private fun shareFile(file: File, name: String) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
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
    }
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(), content = content)
}
