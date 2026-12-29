package com.pagepatch

import com.pagepatch.ui.res.*
import com.pagepatch.core.fonts.FontFace
import com.pagepatch.editor.EditorState
import com.pagepatch.viewer.EditMode
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.platform.testTag
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import com.pagepatch.core.PdfError
import com.pagepatch.core.edit.ApplyResult
import com.pagepatch.core.edit.EditOp
import com.pagepatch.core.edit.EditSession
import com.pagepatch.core.edit.History
import com.pagepatch.core.edit.PageArrange
import com.pagepatch.core.edit.StrategyReport
import com.pagepatch.core.fonts.FontSource
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.PageModel
import com.pagepatch.core.pdf.saveClassic
import com.pagepatch.core.xfa.runsHere
import com.pagepatch.document.DocumentOpener
import com.pagepatch.document.Mode
import com.pagepatch.document.OpenResult
import com.pagepatch.document.UriAccess
import com.pagepatch.document.ViewerDocument
import com.pagepatch.document.WorkspaceState
import com.pagepatch.document.Workspaces
import com.pagepatch.launcher.DamagedScreen
import com.pagepatch.launcher.LauncherScreen
import com.pagepatch.launcher.OpeningScreen
import com.pagepatch.launcher.PasswordDialog
import com.pagepatch.merge.MergeExport
import com.pagepatch.merge.MergeFile
import com.pagepatch.merge.MergeScreen
import com.pagepatch.merge.MergeState
import com.pagepatch.recent.RecentFile
import com.pagepatch.recent.RecentList
import com.pagepatch.viewer.Panel
import com.pagepatch.viewer.ViewerScreen
import com.pagepatch.viewer.ViewerState
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** Questions the page flow asks after an edit. `count`: ops the edit appended, which Cancel takes back. */
sealed interface FlowPrompt {
    class NewPage(val pageIndex: Int, val by: Double, val count: Int, val pageNumber: String?, val tableIds: List<String>) : FlowPrompt
    class Continuation(val pageIndex: Int, val tableIds: List<String>) : FlowPrompt
}

sealed interface Screen {
    data object Launcher : Screen
    /** Copying the file into app storage (`progress` 0..1, null when its size is unknown), then parsing it. */
    class Opening(val name: String, val progress: Float?) : Screen
    class Password(val name: String, val wrong: Boolean) : Screen
    /** `crashedKey`: the file crashed the renderer last time, and "Try again" forgets that (see PdfGuard). */
    class Damaged(val name: String, val reason: UiText, val crashedKey: String? = null) : Screen
    class Viewer(val uri: String, val state: ViewerState, val mode: Mode) : Screen
    /** Merge & Pages with private copies of the files in the order received. */
    class Merge(val files: List<MergeFile>, val skipped: Int, val state: MergeState) : Screen
}

/**
 * A file to open: from the picker, a recent entry or an intent. `writable`: a file this app has just written (a Merge
 * & Pages export), which Save may write again. A file from anywhere else is never overwritten.
 */
class Source(val uri: String, val name: String, val mode: Mode = Mode.VIEW, val writable: Boolean = false)

/** What waits for an answer to "Save changes?": leaving the document, or opening other files. */
sealed interface Pending {
    data object Close : Pending
    class Open(val source: Source) : Pending
    class Merge(val sources: List<Source>, val skipped: Int) : Pending
}

/** A document for the print dialog: its name, the bytes Save would write, and their page count. */
class PrintJob(val name: String, val bytes: ByteArray, val pageCount: Int)

/** Why a save did not happen. `restored`: the source got its original bytes back after a failed overwrite. */
class SaveFailure(val name: String, val reason: String, val restored: Boolean)

/**
 * The launcher, opening files (copy into app storage, password, damaged file), the open document with its edits,
 * saving, and Merge & Pages. Every open document has a workspace (private copy, op list, position), written
 * after each change, so it can be restored after the activity or the process is gone.
 */
class AppState(
    private val recent: RecentList,
    private val opener: DocumentOpener,
    private val files: UriAccess,
    private val workspaces: Workspaces,
    private val fonts: FontSource,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val core: CoroutineDispatcher,
    private val render: CoroutineDispatcher,
    /** Asks the user where to save (the system "create document" dialog); the answer comes to `saveAs`. */
    private val requestSaveAs: (suggestedName: String) -> Unit = {},
    /** Asks where to write a Merge & Pages export (a PDF, or a zip when `zip`); the answer comes to `exportTo`. */
    private val requestExport: (suggestedName: String, zip: Boolean) -> Unit = { _, _ -> },
    /** Sends a file to other apps; null where there is no share sheet, and Share is left out. */
    private val share: ((file: File, name: String) -> Unit)? = null,
    private val shareDir: File? = null,
    /** The recent list after each change: the app icon's shortcuts. */
    private val onRecentChanged: (List<RecentFile>) -> Unit = {},
    /** An installed face as a font family, for the font picker's samples. */
    val typeface: (FontFace) -> androidx.compose.ui.text.font.FontFamily? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
    /** JPEG data for the pieces a scanned or image table is cut into. */
    private val imageDecoder: com.pagepatch.core.edit.ImageDecoder? = null,
    /** Opens the system print dialog for a job name and the document to print; null where printing isn't offered. */
    private val requestPrint: ((jobName: String, job: PrintJob) -> Unit)? = null,
    /** Signatures kept for later (M12); none are kept without it. */
    private val signatureStore: com.pagepatch.editor.SignatureStore? = null,
    /** Opens the system picker for a PNG or JPEG signature; the answer comes to `signatureImagePicked`. */
    private val requestSignatureImage: () -> Unit = {},
    /** Opens the system picker for a font file; the answer comes to `fontFilePicked`. */
    private val requestFontFile: () -> Unit = {},
    /** Copies a picked font into the user fonts and returns its faces (`AppFonts.add`); null: fonts can't be added. */
    private val addFont: ((displayName: String, bytes: ByteArray) -> List<FontFace>)? = null,
    /** Asks where to write the page on screen as a PNG; the answer comes to `savePageTo`. Null: not offered. */
    private val requestSavePage: ((suggestedName: String) -> Unit)? = null,
    /** Hands the user back to the app that sent the file (Android: finishes the activity). */
    private val leave: () -> Unit = {},
) {
    var screen by mutableStateOf<Screen>(Screen.Launcher)
        private set
    var recentFiles by mutableStateOf(recent.list())
        private set
    /** The open document has edits that are not saved yet. */
    var unsaved by mutableStateOf(false)
        private set
    var confirm by mutableStateOf<Pending?>(null)
        private set
    var saveFailure by mutableStateOf<SaveFailure?>(null)
        private set
    /** A short message for the user, as a string resource. */
    var notice by mutableStateOf<org.jetbrains.compose.resources.StringResource?>(null)
        private set
    /** The name of the file a save has just written, for the "Saved" snackbar. */
    var savedName by mutableStateOf<String?>(null)
        private set
    /** The file came from another app: closing it goes back there, not to the launcher. */
    var returnToSender = false

    fun dismissSaved() {
        savedName = null
    }

    /** Share and Share page are offered (Android's share sheet). */
    val canShare: Boolean get() = share != null

    /** Save page as image is offered. */
    val canSavePage: Boolean get() = requestSavePage != null

    /** Print is offered (Android's print dialog). */
    val canPrint: Boolean get() = requestPrint != null

    /** Save, Share or Print is writing the document (or the save dialog is open): the others wait. */
    var writing by mutableStateOf(false)
        private set

    fun dismissNotice() {
        notice = null
    }

    /** Scripts of the XFA form just opened in edit mode, which don't run here; told once, after any notice. */
    var xfaScripts by mutableStateOf(0)
        private set

    fun dismissXfaScripts() {
        xfaScripts = 0
    }

    /** A field of the XFA form that failed its validate script after the last fill; told once per failure. */
    var xfaInvalid by mutableStateOf<com.pagepatch.core.xfa.XfaInvalid?>(null)
        private set

    fun dismissXfaInvalid() {
        xfaInvalid = null
    }

    /**
     * The open document: its workspace, the source bytes (the private copy), the bytes edits apply to, and the last
     * edit's result. An encrypted source is edited decrypted (`base`), known once the password is.
     */
    private class Doc(var state: WorkspaceState, var source: ByteArray) {
        var base: ByteArray? = null
        var encrypted = false
        var warned = false
        var session: EditSession? = null
        /** Whether a dynamic XFA form's initialize scripts run: not on a file this app saved. */
        var xfaInitialize = true
        var result: ApplyResult? = null
        var redo: List<List<Json>> = emptyList()
        val bytes: ByteArray get() = result?.bytes ?: base ?: source
        /** The in-memory form of a dynamic XFA document, built from `viewOf`; null for any other document. */
        var view: ByteArray? = null
        var viewOf: ByteArray? = null
        /** The fields of the in-memory form that fail their validate scripts. */
        var invalid: List<com.pagepatch.core.xfa.XfaInvalid> = emptyList()
    }

    /**
     * The bytes shown and filled: the in-memory form of a dynamic XFA document, laid out again after each edit; else
     * the bytes. Its initialize scripts run on the file as opened, unless this app saved it; after an edit their values
     * are in the saved data.
     */
    private fun shown(d: Doc): ByteArray {
        val b = d.bytes
        if (d.viewOf !== b) {
            val view = com.pagepatch.core.xfa.xfaFormView(b, imageDecoder, initialize = d.xfaInitialize && d.result == null)
            d.view = view?.bytes
            d.invalid = view?.invalid.orEmpty()
            d.viewOf = b
        }
        return d.view ?: b
    }

    private var doc: Doc? = null
    private var password: String? = null
    private var opening: Job? = null
    private var afterSave: Pending? = null
    private val purge: Job = scope.launch { withContext(io) { workspaces.purge(clock(), WORKSPACE_TTL_MS) } }

    /** Documents left with unsaved edits (the app was swiped away or killed), newest first, offered on the launcher. */
    var recoverable by mutableStateOf<List<WorkspaceState>>(emptyList())
        private set

    init {
        refreshRecoverable()
    }

    fun refreshRecoverable() {
        scope.launch {
            purge.join()
            val all = withContext(io) { workspaces.list() }
            recoverable = all.filter { it.ops.isNotEmpty() && it.id != doc?.state?.id }.sortedByDescending { it.changedAt }
        }
    }

    fun discardRecoverable(id: String) {
        scope.launch {
            onWorkspaces { workspaces.delete(id) }
            refreshRecoverable()
        }
    }

    /** The workspace to name in the activity's saved state, for `restore`. */
    val workspaceId: String? get() = doc?.state?.id

    val ops: List<Json> get() = doc?.state?.ops ?: emptyList()

    fun refreshRecent() {
        recentFiles = recent.list()
        onRecentChanged(recentFiles)
    }

    fun thumbnail(entry: RecentFile): File? = recent.thumbnail(entry.uri)

    fun removeRecent(entry: RecentFile) {
        recent.remove(entry.uri)
        refreshRecent()
    }

    /** Empties the launcher's list and its thumbnails; the files and any unsaved changes stay. */
    fun clearRecent() {
        recent.clear()
        refreshRecent()
    }

    fun open(source: Source) {
        if (ask(Pending.Open(source))) return
        closeDocument()
        screen = Screen.Opening(source.name, 0f)
        opening = scope.launch {
            purge.join()
            val id = workspaces.newId()
            val state = WorkspaceState(id, source.uri, source.name, source.writable, source.mode, emptyList(), 0, recent.find(source.uri)?.lastPage ?: 0, recent.find(source.uri)?.zoom ?: 1.0, clock())
            val copied = try {
                withContext(io) {
                    workspaces.write(state)
                    copy(source.uri, workspaces.copyOf(id)) { screen = Screen.Opening(source.name, it) }
                    workspaces.copyOf(id).readBytes()
                }
            } catch (e: CancellationException) {
                workspaces.delete(id)
                throw e
            } catch (e: IOException) {
                workspaces.delete(id)
                screen = Screen.Damaged(source.name, UiText.of(e.message, Res.string.error_unreadable))
                return@launch
            } catch (e: SecurityException) {
                // The grant was revoked between the pick and the read.
                workspaces.delete(id)
                screen = Screen.Damaged(source.name, UiText.of(e.message, Res.string.error_inaccessible))
                return@launch
            }
            show(state, copied)
        }
    }

    fun cancelOpening() {
        opening?.cancel()
        opening = null
        toLauncher()
    }

    /** Opens the workspace the activity saved: same file, mode, edits, page and zoom. */
    fun restore(id: String) {
        screen = Screen.Opening("", null)
        opening = scope.launch {
            val state = withContext(io) { workspaces.read(id) } ?: run {
                returnToSender = false
                screen = Screen.Launcher
                return@launch
            }
            screen = Screen.Opening(state.name, null)
            val source = withContext(io) { workspaces.copyOf(id).readBytes() }
            show(state, source)
        }
    }

    /** "Try again" on a file that crashed the renderer last time: it is rendered again. */
    fun retryCrashed(key: String) {
        val d = doc ?: return
        screen = Screen.Opening(d.state.name, null)
        scope.launch {
            withContext(io) { opener.forget(key) }
            display(d)
        }
    }

    fun submitPassword(password: String) {
        val d = doc ?: return
        this.password = password
        screen = Screen.Opening(d.state.name, null)
        scope.launch { display(d) }
    }

    private suspend fun show(state: WorkspaceState, source: ByteArray) {
        val d = Doc(state, source)
        doc = d
        unsaved = state.ops.isNotEmpty()
        history = History(state.ops)
        editor = EditorState(this, scope)
        pages = null
        origPages = emptyList()
        reports = emptyList()
        fields = emptyList()
        signatureFields = emptyList()
        hasForm = false
        xfaForm = false
        fieldFallbacks = emptyList()
        busy = false
        password = null
        savedName = null
        display(d)
    }

    private suspend fun display(d: Doc, page: Int = d.state.page, zoom: Double = d.state.zoom) {
        val old = (screen as? Screen.Viewer)?.state
        var opened: com.pagepatch.document.ViewerDocument? = null
        val result = try {
            withContext(core) {
                // A file core can't read goes to the opener as it is, which shows it view only if the renderer can.
                val prepared = prepare(d)
                val r = if (prepared is OpenResult.Damaged) opener.open(d.state.name, d.source, null, viewOnly = true) else prepared ?: opener.open(d.state.name, shown(d), null, viewOnly = true)
                r.also { opened = (it as? OpenResult.Opened)?.document }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // Left during a slow open: the document opened all the same, and its renderer and private copy are freed.
            opened?.let { doc -> CoroutineScope(render).launch { doc.close() } }
            throw e
        } catch (e: RuntimeException) {
            // The in-memory XFA form of a file core reads only in part.
            OpenResult.Damaged(UiText.raw(e.message ?: e.toString()))
        }
        val next = when (val r = result) {
            OpenResult.NeedsPassword -> Screen.Password(d.state.name, wrong = false)
            OpenResult.WrongPassword -> Screen.Password(d.state.name, wrong = true)
            is OpenResult.Damaged -> Screen.Damaged(d.state.name, r.reason)
            is OpenResult.CrashedBefore -> Screen.Damaged(d.state.name, UiText.raw(""), r.key)
            is OpenResult.Opened -> {
                // Listed once it opened: a damaged file or a cancelled password prompt is not.
                if (old == null) {
                    recent.opened(d.state.uri, d.state.name, clock(), r.document.pageCount)
                    // The app icon's shortcuts follow the list.
                    refreshRecent()
                    thumbnail(d.state.uri, r.document)
                }
                if (r.document.viewOnly != null) d.state = d.state.copy(mode = Mode.VIEW)
                val uri = d.state.uri
                val marks = old?.bookmarks ?: recent.find(uri)?.bookmarks.orEmpty()
                val v = ViewerState(r.document, scope, core, render, page, zoom, marks) { recent.setBookmarks(uri, it) }
                r.document.viewOnly?.let { v.say(it) }
                Screen.Viewer(uri, v, d.state.mode)
            }
        }
        old?.close()
        screen = next
        syncOrder()
        if (next is Screen.Viewer && next.mode == Mode.EDIT) loadModels(d)
    }

    /** The shown pages follow the op list's arrangement, so they read in the order Save writes them. */
    private fun syncOrder() {
        val v = (screen as? Screen.Viewer)?.state ?: return
        val p = pages
        v.showOrder(if (p != null && p.size == v.pageCount) PageArrange(history.ops, p).order else null)
    }

    /**
     * Decrypts the source once its password is known, then applies the op list: a restored workspace comes back
     * with its edits. Returns the open result when the file can't be read yet.
     */
    private fun prepare(d: Doc): OpenResult? = try {
        prepareOrThrow(d)
    } catch (e: RuntimeException) {
        if (e is CancellationException) throw e
        OpenResult.Damaged(UiText.raw(e.message ?: e.toString()))
    }

    private fun prepareOrThrow(d: Doc): OpenResult? {
        if (d.base == null) {
            val loaded = try {
                loadPdf(d.source, password)
            } catch (e: PdfError) {
                return when (e.code) {
                    PdfError.Code.ENCRYPTED -> OpenResult.NeedsPassword
                    PdfError.Code.BAD_PASSWORD -> OpenResult.WrongPassword
                    else -> OpenResult.Damaged(UiText.raw(e.message ?: e.code.name))
                }
            }
            d.encrypted = loaded.decrypted
            d.base = if (loaded.decrypted) loaded.doc.saveClassic() else d.source
            d.xfaInitialize = !recent.wasSavedHere(d.source)
        }
        val session = d.session ?: EditSession(d.base!!, fonts, imageDecoder, d.xfaInitialize).also { d.session = it }
        if (d.result == null && d.state.ops.isNotEmpty()) d.result = session.apply(d.state.ops.map { EditOp.parse(it) })
        return null
    }

    /** Page models of the open document with its edits, for edit mode; null until edit mode first needs them. */
    var pages by mutableStateOf<List<PageModel>?>(null)
        private set
    /** Page models of the unedited document, to place the Changes of deleted elements. */
    var origPages by mutableStateOf<List<PageModel>>(emptyList())
        private set
    /** Font strategies of the edited boxes after the last apply. */
    var reports by mutableStateOf<List<StrategyReport>>(emptyList())
        private set
    /** The AcroForm fields of the document with its edits (fills included), for edit mode; empty when it has no form. */
    var fields by mutableStateOf<List<com.pagepatch.core.forms.FormField>>(emptyList())
        private set
    /** The signature fields of the document with its edits, for the Sign tool. */
    var signatureFields by mutableStateOf<List<com.pagepatch.core.forms.SignatureField>>(emptyList())
        private set
    /** The original has a form: fields are read again after each edit (after a flattening is undone too). */
    private var hasForm = false
    var savedSignatures by mutableStateOf<List<com.pagepatch.editor.SavedSignature>>(emptyList())
        private set
    /** Filled fields drawn with a fallback font after the last apply. */
    var fieldFallbacks by mutableStateOf<List<com.pagepatch.core.forms.FieldFallback>>(emptyList())
        private set
    var history by mutableStateOf(History())
        private set
    /** An edit is being applied. */
    var busy by mutableStateOf(false)
        private set
    private var applied = 0
    /** Edit mode's selection, tool and sheets, new for each document. */
    var editor by mutableStateOf(EditorState(this, scope))
        private set
    /** The faces new text can use, listed when edit mode first opens. */
    var installedFonts by mutableStateOf<List<FontFace>>(emptyList())
        private set

    /** Switches between viewing and editing; edit mode needs the page models, analysed off the main thread. */
    fun setMode(mode: Mode) {
        val d = doc ?: return
        val v = screen as? Screen.Viewer ?: return
        d.state = d.state.copy(mode = mode)
        screen = Screen.Viewer(v.uri, v.state, mode)
        // The editor's overlays and page order assume one column.
        if (mode == Mode.EDIT) v.state.showTwoPages(false)
        if (mode == Mode.EDIT) loadModels(d) else editor = EditorState(this, scope)
        val state = d.state
        if (workspaces.exists(state.id)) scope.launch { onWorkspaces { workspaces.write(state) } }
    }

    /** The open document is a dynamic XFA form shown as its in-memory form: edit mode only fills it. */
    var xfaForm by mutableStateOf(false)
        private set

    /** The fields as the current bytes have them; after an edit only when the document has a form. */
    private suspend fun readFields(d: Doc, always: Boolean) {
        if (!always && !hasForm) return
        val bytes = d.bytes
        val original = d.session?.original
        var xfaOnly = false
        var scripts = 0
        var newlyInvalid: com.pagepatch.core.xfa.XfaInvalid? = null
        var form = false
        val (read, sigs, had) = try {
            withContext(core) {
                val file = loadPdf(bytes).doc
                val wasInvalid = d.invalid.map { it.name }.toSet()
                val view = shown(d)
                form = d.view != null
                if (!always) newlyInvalid = d.invalid.firstOrNull { it.name !in wasInvalid }
                val now = if (form) loadPdf(view).doc else file
                val info = com.pagepatch.core.forms.readFields(now)
                xfaOnly = info.xfaOnly
                if (always && (info.xfa || form)) scripts = com.pagepatch.core.xfa.xfaPackets(file)?.let { com.pagepatch.core.xfa.parseXfa(it) }?.let { x -> com.pagepatch.core.xfa.xfaScripts(x).count { !it.runsHere(form) } } ?: 0
                val fs = info.fields
                val ss = com.pagepatch.core.forms.signatureFields(now)
                val before = if (!always || form || original == null || original === bytes) null else loadPdf(original).doc
                val had = before?.let { com.pagepatch.core.forms.readFields(it).fields.isNotEmpty() || com.pagepatch.core.forms.signatureFields(it).isNotEmpty() }
                Triple(fs, ss, had ?: (fs.isNotEmpty() || ss.isNotEmpty()))
            }
        } catch (e: RuntimeException) {
            if (e is CancellationException) throw e
            // A form core can't read: the document stays, without fields to fill.
            if (doc === d) notice = Res.string.edit_failed
            return
        }
        if (doc !== d) return
        fields = read
        signatureFields = sigs
        xfaForm = form
        if (always) hasForm = had
        // A dynamic XFA form has nothing to fill here: said once, on entering edit mode.
        if (always && xfaOnly) notice = Res.string.form_xfa_only
        if (always) xfaScripts = scripts
        newlyInvalid?.let { xfaInvalid = it }
    }

    fun requestSignatureImage() = requestSignatureImage.invoke()

    /** A picked PNG, GIF or JPEG: it becomes the signature to place. */
    fun signatureImagePicked(bytes: ByteArray?) {
        val format = bytes?.let { com.pagepatch.core.forms.signatureImageFormat(it) }
        if (bytes == null || format == null) editor.message = Res.string.signature_unreadable
        else editor.signing.useImage(bytes, format)
    }

    val canAddFonts: Boolean get() = addFont != null

    fun requestFontFile() = requestFontFile.invoke()

    /** A picked font file: added to the user fonts and chosen for new text, or a message saying why it can't be. */
    fun fontFilePicked(displayName: String?, bytes: ByteArray?) {
        val add = addFont ?: return
        if (bytes == null) {
            editor.message = Res.string.font_unreadable
            return
        }
        scope.launch {
            val added = try {
                withContext(io) { add(displayName ?: "font.ttf", bytes) }
            } catch (e: com.pagepatch.core.fonts.UnsupportedFontException) {
                editor.message = when (e.reason) {
                    com.pagepatch.core.fonts.UnsupportedFontException.Reason.CFF_OUTLINES -> Res.string.font_cff
                    com.pagepatch.core.fonts.UnsupportedFontException.Reason.UNREADABLE -> Res.string.font_unreadable
                }
                return@launch
            } catch (e: java.io.IOException) {
                editor.message = Res.string.font_unreadable
                return@launch
            }
            installedFonts = withContext(io) { fonts.list() }.sortedBy { it.postscriptName.lowercase() }
            val face = added.firstOrNull { it.embeddable }
            if (face != null) editor.pickFont(face.postscriptName, null) else editor.message = Res.string.font_not_embeddable
        }
    }

    fun refreshSavedSignatures() {
        val store = signatureStore ?: return
        scope.launch { savedSignatures = withContext(io) { store.list() } }
    }

    fun saveSignature(signature: Json) {
        val store = signatureStore ?: return
        scope.launch { savedSignatures = withContext(io) { store.save(signature, clock()); store.list() } }
    }

    fun deleteSavedSignature(id: String) {
        val store = signatureStore ?: return
        scope.launch { savedSignatures = withContext(io) { store.delete(id); store.list() } }
    }

    /** Fills a form field: one fillField op, like every other edit. */
    fun fill(name: String, value: Json) = edit(com.pagepatch.core.forms.fillOp(name, value))

    private fun loadModels(d: Doc) {
        if (installedFonts.isEmpty()) scope.launch { installedFonts = withContext(io) { fonts.list() }.sortedBy { it.postscriptName.lowercase() } }
        if (pages != null) return
        val session = d.session ?: return
        // The in-memory form's pages aren't the file's: there are no page models to edit, only fields to fill.
        if (d.view != null) { scope.launch { readFields(d, always = true) }; return }
        scope.launch {
            busy = true
            val orig = withContext(core) { session.originalModels() }
            if (doc !== d) return@launch
            origPages = orig
            pages = d.result?.pages ?: orig
            reports = d.result?.reports ?: emptyList()
            fieldFallbacks = d.result?.fieldFallbacks ?: emptyList()
            readFields(d, always = true)
            syncOrder()
            busy = false
        }
    }

    /**
     * Runs `block` (measuring pixels for the Table tool) on the core thread with the progress bar shown, then `done`
     * with its result; dropped when the document changed meanwhile.
     */
    fun <T> measure(block: () -> T, done: (T) -> Unit) {
        val d = doc ?: return
        busy = true
        scope.launch {
            val r = try {
                withContext(core) { block() }
            } finally {
                if (doc === d) busy = false
            }
            if (doc === d) done(r)
        }
    }

    /** Adds one op to the op list; the full list is applied to the original again, as on the server. */
    fun edit(op: Json) = edit(listOf(op))

    fun edit(ops: List<Json>) = change(history.append(ops), appended = ops.size)

    fun undo() = change(history.undo())

    fun redo() = change(history.redo())

    fun revertAll() = change(history.revertAll())

    /** Takes back one change from the Changes list. */
    fun removeChange(index: Int) = change(history.remove(index))

    /**
     * Applies a new op list. Changes queue on the core thread and come back in order; the last one's result is shown.
     * A list that core rejects is taken back, as the server rejects it on the web.
     */
    private fun change(next: History, appended: Int = 0) {
        val d = doc ?: return
        val v = screen as? Screen.Viewer ?: return
        val session = d.session ?: return
        if (next.ops == history.ops && next.redo == history.redo) return
        // Core can't encrypt again: an edited protected file is saved without its password, and the user is told once.
        if (next.ops.isNotEmpty() && d.encrypted && !d.warned) {
            d.warned = true
            notice = Res.string.edit_encrypted
        }
        val before = history
        history = next
        d.redo = next.redo
        busy = true
        val seq = ++applied
        var ops = next.ops
        val overflowsBefore = d.result?.overflows ?: emptyList()
        scope.launch {
            var count = appended
            val result = try {
                var r = withContext(core) { if (ops.isEmpty()) null else session.apply(ops.map { EditOp.parse(it) }) }
                // The flow reached scanned pages: measure their layout (on the original) and apply it with this change.
                for (round in 0 until 3) {
                    if (appended == 0) break
                    val need = r?.overflows?.firstOrNull { !it.needsLayout.isNullOrEmpty() }?.needsLayout ?: break
                    val layouts = measureLayouts(d, need, ops)
                    if (layouts.isEmpty() || seq != applied) break
                    ops = ops + layouts
                    count += layouts.size
                    r = withContext(core) { session.apply(ops.map { EditOp.parse(it) }) }
                }
                r
            } catch (e: RuntimeException) {
                if (e is CancellationException) throw e
                // PdfError for an edit core rejects; anything else from a file it reads only in part.
                if (seq == applied) {
                    history = before
                    d.redo = before.redo
                    busy = false
                    notice = Res.string.edit_failed
                }
                return@launch
            }
            if (seq != applied || doc !== d) return@launch
            if (ops.size != next.ops.size) {
                history = History(ops, emptyList())
                d.redo = emptyList()
            }
            if (appended > 0 && result != null) prompt = flowPrompt(result, overflowsBefore, count)
            if (!workspaces.exists(d.state.id)) {
                // The workspace went with the last save: the saved file is the new original.
                onWorkspaces { workspaces.copyOf(d.state.id).parentFile!!.mkdirs(); workspaces.copyOf(d.state.id).writeBytes(d.source) }
            }
            d.state = d.state.copy(ops = ops, revision = d.state.revision + 1, page = v.state.position, zoom = v.state.zoom, changedAt = clock())
            d.result = result
            pages = result?.pages ?: origPages.takeIf { it.isNotEmpty() }
            reports = result?.reports ?: emptyList()
            fieldFallbacks = result?.fieldFallbacks ?: emptyList()
            readFields(d, always = false)
            unsaved = ops.isNotEmpty()
            val state = d.state
            onWorkspaces { workspaces.write(state) }
            val opened = withContext(core) { opener.open(d.state.name, shown(d), null) }
            if (seq != applied || doc !== d) {
                (opened as? OpenResult.Opened)?.document?.let { CoroutineScope(render).launch { it.close() } }
                return@launch
            }
            val shown = screen as? Screen.Viewer
            if (opened is OpenResult.Opened && shown != null && opened.document.pageCount == shown.state.pageCount) {
                shown.state.replaceDocument(opened.document)
            } else {
                (opened as? OpenResult.Opened)?.document?.let { CoroutineScope(render).launch { it.close() } }
                display(d, v.state.position, v.state.zoom)
            }
            syncOrder()
            busy = false
        }
    }

    fun save() {
        val d = doc ?: return
        if (!unsaved || writing) return
        writing = true
        if (!d.state.writable) {
            requestSaveAs(editedName(d.state.name))
            return
        }
        writeJob {
            val bytes = savedBytes(d)
            val failure = withContext(io) {
                try {
                    write(d.state.uri, bytes)
                    null
                } catch (e: Exception) {
                    // The overwrite failed part-way: put the original bytes back before saying so.
                    val restored = try {
                        write(d.state.uri, d.source)
                        true
                    } catch (_: Exception) {
                        false
                    }
                    SaveFailure(d.state.name, e.message ?: e.toString(), restored)
                }
            }
            if (failure != null) failed(failure) else saved(d, d.state.uri, d.state.name, writable = true, bytes)
        }
    }

    /** The open document's file name; after Save as, the new file's. */
    val documentName: String? get() = doc?.state?.name

    /** Save as…: asks where to write the document, with or without changes. */
    fun saveAsNew() {
        val d = doc ?: return
        if (writing) return
        writing = true
        requestSaveAs(editedName(d.state.name))
    }

    /** The answer of the create-document dialog: null when the user cancelled it. */
    fun saveAs(uri: String?, name: String?) {
        val d = doc ?: run { writing = false; return }
        if (uri == null) {
            afterSave = null
            writing = false
            return
        }
        writeJob {
            val bytes = savedBytes(d)
            val failure = withContext(io) {
                try {
                    write(uri, bytes)
                    null
                } catch (e: Exception) {
                    // A new file: nothing to restore.
                    SaveFailure(name ?: d.state.name, e.message ?: e.toString(), restored = false)
                }
            }
            if (failure != null) failed(failure) else saved(d, uri, name ?: editedName(d.state.name), writable = true, bytes)
        }
    }

    /** Runs a save, share or print; `writing` was set by the caller, and ends with the job. */
    private fun writeJob(block: suspend () -> Unit) = scope.launch {
        try {
            block()
        } finally {
            writing = false
        }
    }

    private fun failed(f: SaveFailure) {
        afterSave = null
        saveFailure = f
    }

    fun dismissSaveFailure() {
        saveFailure = null
    }

    private suspend fun saved(d: Doc, uri: String, name: String, writable: Boolean, bytes: ByteArray) {
        val arranged = bytes !== d.bytes
        onWorkspaces { workspaces.delete(d.state.id) }
        withContext(io) { recent.savedHere(bytes) }
        d.source = bytes
        d.base = bytes
        d.encrypted = false
        d.result = null
        d.xfaInitialize = false
        d.session = EditSession(bytes, fonts, imageDecoder, xfaInitialize = false)
        d.state = d.state.copy(uri = uri, name = name, writable = writable, ops = emptyList(), changedAt = clock())
        d.redo = emptyList()
        unsaved = false
        savedName = name
        history = History()
        reports = emptyList()
        prompt = null
        if (arranged) {
            // Pages moved, turned or went: the saved file is shown and analysed again.
            pages = null
            origPages = emptyList()
            recent.opened(uri, name, clock(), withContext(core) { loadPdf(bytes).doc.pageCount() })
            display(d)
        } else {
            // The saved file is the new original: its models are the current ones.
            pages?.let { origPages = it }
            (screen as? Screen.Viewer)?.let {
                recent.opened(uri, name, clock(), it.state.pageCount)
                thumbnail(uri, it.state.document)
                screen = Screen.Viewer(uri, it.state, it.mode)
            }
        }
        afterSave?.let { afterSave = null; proceed(it) }
    }

    fun shareDocument() {
        val d = doc ?: return
        val dir = shareDir ?: return
        if (writing) return
        writing = true
        writeJob {
            val bytes = savedBytes(d)
            val file = try {
                withContext(io) {
                    dir.mkdirs()
                    File(dir, d.state.name.let { if (it.lowercase().endsWith(".pdf")) it else "$it.pdf" }).also { it.writeBytes(bytes) }
                }
            } catch (e: IOException) {
                // The copy to share couldn't be written (a full disk): said as a failed save of that copy.
                failed(SaveFailure(d.state.name, e.message ?: e.toString(), restored = false))
                return@writeJob
            }
            share?.invoke(file, d.state.name)
        }
    }

    /** The page on screen as a PNG, its longer side [SHARE_PAGE_SIZE] pixels, to the share sheet. */
    fun sharePage() {
        val v = (screen as? Screen.Viewer)?.state ?: return
        val dir = shareDir ?: return
        if (writing) return
        writing = true
        writeJob {
            val page = v.currentPage
            val name = pageImageName(v, page)
            val png = pagePng(v, page) ?: return@writeJob v.say(Res.string.share_page_failed)
            val file = try {
                withContext(io) {
                    dir.mkdirs()
                    File(dir, name).also { it.writeBytes(png) }
                }
            } catch (e: IOException) {
                failed(SaveFailure(name, e.message ?: e.toString(), restored = false))
                return@writeJob
            }
            share?.invoke(file, name)
        }
    }

    /** Save page as image…: asks where to write the page on screen as a PNG. */
    fun savePage() {
        val v = (screen as? Screen.Viewer)?.state ?: return
        val request = requestSavePage ?: return
        if (writing) return
        writing = true
        request(pageImageName(v, v.currentPage))
    }

    /** The answer of the save dialog for the page image: null when the user cancelled it. */
    fun savePageTo(uri: String?, name: String?) {
        val v = (screen as? Screen.Viewer)?.state
        if (uri == null || v == null) {
            writing = false
            return
        }
        writeJob {
            val page = v.currentPage
            val target = name ?: pageImageName(v, page)
            val png = pagePng(v, page) ?: return@writeJob v.say(Res.string.share_page_failed)
            val failure = withContext(io) {
                try {
                    write(uri, png)
                    null
                } catch (e: IOException) {
                    SaveFailure(target, e.message ?: e.toString(), restored = false)
                }
            }
            if (failure != null) failed(failure) else savedName = target
        }
    }

    private fun pageImageName(v: ViewerState, page: Int) = "${v.document.name.removeSuffix(".pdf").removeSuffix(".PDF")}-p${page + 1}.png"

    /** The page on screen as PNG bytes, its longer side [SHARE_PAGE_SIZE] pixels; null when it can't be drawn. */
    private suspend fun pagePng(v: ViewerState, page: Int): ByteArray? {
        val document = v.document
        return withContext(render) {
            val g = document.geometry.getOrNull(page)
            if (g == null || document.isClosed || g.width <= 0.0 || g.height <= 0.0) return@withContext null
            val scale = SHARE_PAGE_SIZE / maxOf(g.width, g.height)
            com.pagepatch.render.renderOrNull("The page image") {
                encodePng(document.renderer.render(page, (g.width * scale).roundToInt().coerceAtLeast(1), (g.height * scale).roundToInt().coerceAtLeast(1)))
            }
        }
    }

    /** Print (Ctrl+P, the viewer's and the editor's menus): the document as Save would write it. */
    fun print() {
        val d = doc ?: return
        // Printing reads the file with core, which couldn't.
        if (writing || (screen as? Screen.Viewer)?.state?.viewOnly == true) return
        writing = true
        writeJob {
            val bytes = savedBytes(d)
            val count = withContext(core) { loadPdf(bytes).doc.pageCount() }
            if (doc !== d) return@writeJob
            requestPrint?.invoke(d.state.name.removeSuffix(".pdf"), PrintJob(d.state.name, bytes, count))
        }
    }

    /** The bytes Save writes: the edits, with the page list's arrangement applied. */
    private suspend fun savedBytes(d: Doc): ByteArray {
        val r = d.result ?: return d.bytes
        val ops = d.state.ops
        return withContext(core) { com.pagepatch.core.edit.savedBytes(r.bytes, ops, r.pages) }
    }

    /** A question after an edit about the page flow; answered with `answerNewPage` or `answerContinuation`. */
    var prompt by mutableStateOf<FlowPrompt?>(null)
        private set

    private fun flowPrompt(r: ApplyResult, before: List<com.pagepatch.core.edit.PageOverflow>, count: Int): FlowPrompt? {
        // Content newly pushed past the last page: ask how to continue (new page copying the header/footer, empty, or cancel).
        val worse = r.overflows.firstOrNull { o -> o.needsPage == true && o.by > (before.firstOrNull { it.pageIndex == o.pageIndex }?.by ?: 0.0) + 0.05 }
        val tableIds = r.continuations.map { it.tableId }
        return when {
            worse != null -> FlowPrompt.NewPage(worse.pageIndex, worse.by, count, worse.pageNumber, tableIds)
            // A table cut onto an existing page: ask whether its header rows repeat there.
            tableIds.isNotEmpty() -> FlowPrompt.Continuation(r.continuations[0].pageIndex, tableIds)
            else -> null
        }
    }

    private fun continued(tableIds: List<String>, repeat: Boolean) =
        tableIds.map { Json.obj("type" to Json.Str("tableContinuation"), "tableId" to Json.Str(it), "repeatHeader" to Json.Bool(repeat)) }

    /** `newPages` copy, empty, or null to cancel the change; `omitNumbers`: leave a copied page number out. */
    fun answerNewPage(newPages: String?, repeatHeader: Boolean, omitNumbers: Boolean) {
        val p = prompt as? FlowPrompt.NewPage ?: return
        prompt = null
        if (newPages == null) return change(history.revert(p.count))
        val flow = Json.obj(
            "type" to Json.Str("setPageFlow"), "newPages" to Json.Str(newPages),
            "pageNumbers" to (if (newPages == "copy" && p.pageNumber != null) Json.Str(if (omitNumbers) "omit" else "keep") else null),
        )
        edit(listOf(flow) + continued(p.tableIds, repeatHeader))
    }

    fun answerContinuation(repeatHeader: Boolean) {
        val p = prompt as? FlowPrompt.Continuation ?: return
        prompt = null
        edit(continued(p.tableIds, repeatHeader))
    }

    /** scanLayout ops for the scanned pages `need`, measured on the original with its straightening (the flow's coordinates). */
    private suspend fun measureLayouts(d: Doc, need: List<Int>, ops: List<Json>): List<Json> {
        val base = d.base ?: return emptyList()
        val opened = withContext(core) { opener.open(d.state.name, com.pagepatch.core.edit.deskewPdf(base, ops.map { EditOp.parse(it) }), null) } as? OpenResult.Opened ?: return emptyList()
        try {
            // A page copy has no original model; its current one shows the copied page.
            val models = need.mapNotNull { i -> origPages.getOrNull(i) ?: pages?.getOrNull(i) ?: d.result?.pages?.getOrNull(i) }
            return models.mapNotNull { m ->
                val region = withContext(render) { com.pagepatch.editor.regionOf(opened.document, m.pageIndex, m.view, com.pagepatch.core.edit.LAYOUT_PX_PER_PT).region }
                withContext(core) { com.pagepatch.core.edit.scanLayoutOp(m.pageIndex, region, com.pagepatch.core.edit.LAYOUT_PX_PER_PT) }
            }
        } finally {
            withContext(render) { opened.document.close() }
        }
    }

    /**
     * Straightens scanned page `k`: by the angle measured on the file as opened (null), or by `angle` degrees
     * (0 puts it back). A page with other edits waits for them to go, as their coordinates are the tilted page's.
     */
    fun straighten(k: Int, angle: Double? = null) {
        val d = doc ?: return
        val base = d.base ?: return
        val current = com.pagepatch.core.edit.deskewOf(history.ops, k)
        if (com.pagepatch.core.edit.hasPageEdits(history.ops, pages.orEmpty(), origPages, k)) {
            notice = Res.string.straighten_blocked
            return
        }
        val model = origPages.getOrNull(k) ?: pages?.getOrNull(k) ?: return
        busy = true
        scope.launch {
            val op = try {
                val opened = withContext(core) { opener.open(d.state.name, base, null) } as? OpenResult.Opened
                opened?.let { o ->
                    try {
                        val region = withContext(render) { com.pagepatch.editor.regionOf(o.document, k, model.view, com.pagepatch.core.edit.TILT_PX_PER_PT).region }
                        withContext(core) { com.pagepatch.core.edit.deskewOp(k, region, com.pagepatch.core.edit.TILT_PX_PER_PT, angle, current?.obj?.get("paper")) }
                    } finally {
                        withContext(render) { o.document.close() }
                    }
                }
            } finally {
                if (doc === d) busy = false
            }
            if (doc !== d) return@launch
            if (op == null) {
                notice = Res.string.straighten_no_ink
                return@launch
            }
            val was = (current?.obj?.get("angle") as? Json.Num)?.value ?: 0.0
            if (angle == null && abs(op.obj.getValue("angle").num - was) < 0.05) {
                notice = Res.string.straighten_already
                return@launch
            }
            change(history.deskew(listOf(op)))
        }
    }

    fun openMerge(sources: List<Source>, skipped: Int) {
        if (ask(Pending.Merge(sources, skipped))) return
        closeDocument()
        screen = Screen.Opening(sources.firstOrNull()?.name ?: "", 0f)
        opening = scope.launch {
            purge.join()
            val dir = workspaces.copyOf("merge-${workspaces.newId()}").parentFile!!
            try {
                val copies = withContext(io) {
                    dir.mkdirs()
                    sources.mapIndexed { i, s ->
                        val f = File(dir, "$i.pdf")
                        copy(s.uri, f) { p -> screen = Screen.Opening(s.name, p?.let { (i + it) / sources.size }) }
                        MergeFile(s.name, f)
                    }
                }
                screen = Screen.Merge(copies, skipped, MergeState(copies, skipped, opener, scope, io, core, render))
            } catch (e: CancellationException) {
                dir.deleteRecursively()
                throw e
            } catch (e: IOException) {
                dir.deleteRecursively()
                screen = Screen.Damaged(sources.joinToString { it.name }, UiText.of(e.message, Res.string.error_files_unreadable))
            } catch (e: SecurityException) {
                dir.deleteRecursively()
                screen = Screen.Damaged(sources.joinToString { it.name }, UiText.of(e.message, Res.string.error_files_inaccessible))
            }
        }
    }

    /**
     * PDFs dropped on the window or pasted with Ctrl+V. Merge & Pages adds them; elsewhere one file opens in the
     * current mode and several open in Merge & Pages, as ACTION_SEND_MULTIPLE does.
     */
    fun receive(sources: List<Source>) {
        when {
            sources.isEmpty() -> {}
            screen is Screen.Merge -> addToMerge(sources)
            sources.size == 1 -> open(sources[0].let { s -> Source(s.uri, s.name, (screen as? Screen.Viewer)?.mode ?: s.mode, s.writable) })
            else -> openMerge(sources, 0)
        }
    }

    /** Copies more files into Merge & Pages, after the pages it has. */
    fun addToMerge(sources: List<Source>) {
        val m = screen as? Screen.Merge ?: return
        val dir = m.files.firstOrNull()?.copy?.parentFile ?: return
        scope.launch {
            val copies = try {
                withContext(io) {
                    sources.map { s -> MergeFile(s.name, File.createTempFile("add-", ".pdf", dir).also { f -> copy(s.uri, f) {} }) }
                }
            } catch (e: IOException) {
                m.state.errors.add(UiText.of(e.message, Res.string.error_files_unreadable))
                return@launch
            } catch (e: SecurityException) {
                m.state.errors.add(UiText.of(e.message, Res.string.error_files_inaccessible))
                return@launch
            }
            if (screen === m) m.state.add(copies)
        }
    }

    /** A merged PDF that was just written, which the user may open next. */
    var exported by mutableStateOf<Source?>(null)
        private set

    fun dismissExported() {
        exported = null
    }

    /** Asks where the export goes; `exportTo` writes it. */
    fun startExport(e: MergeExport) {
        val m = screen as? Screen.Merge ?: return
        m.state.requestExport(e)
        requestExport(e.name, e.zip)
    }

    /** The answer of the create-document dialog for an export: null when the user cancelled it. */
    fun exportTo(uri: String?, name: String?) {
        val m = screen as? Screen.Merge ?: return
        m.state.export(uri?.let { u -> { bytes: ByteArray -> write(u, bytes) } }) { e, _ ->
            if (!e.zip && uri != null) exported = Source(uri, name ?: e.name, Mode.VIEW, writable = true)
        }
    }

    /** Remembers the page and zoom of the open file, for the next time it is opened and for a restore. */
    fun savePosition() {
        val v = screen as? Screen.Viewer ?: return
        val d = doc ?: return
        recent.savePosition(v.uri, v.state.position, v.state.zoom)
        d.state = d.state.copy(page = v.state.position, zoom = v.state.zoom)
        if (!workspaces.exists(d.state.id)) return
        val state = d.state
        scope.launch { onWorkspaces { workspaces.write(state) } }
    }

    /** Back from the document, the password prompt or the damaged-file message. */
    fun closeViewer() {
        if (ask(Pending.Close)) return
        closeDocument()
        toLauncher()
    }

    private fun toLauncher() {
        screen = Screen.Launcher
        refreshRecent()
        refreshRecoverable()
        if (returnToSender) {
            returnToSender = false
            leave()
        }
    }

    fun confirmSave() {
        afterSave = confirm
        confirm = null
        save()
    }

    fun confirmDiscard() {
        val p = confirm ?: return
        confirm = null
        doc?.let { deleteWorkspace(it.state.id) }
        unsaved = false
        proceed(p)
    }

    fun confirmCancel() {
        confirm = null
    }

    private fun proceed(p: Pending) = when (p) {
        Pending.Close -> closeViewer()
        is Pending.Open -> open(p.source)
        is Pending.Merge -> openMerge(p.sources, p.skipped)
    }

    /** True when unsaved changes need an answer first; `confirm` then holds what waits for it. */
    private fun ask(p: Pending): Boolean {
        if (!unsaved) return false
        confirm = p
        return true
    }

    private fun closeDocument() {
        opening?.cancel()
        opening = null
        val v = screen as? Screen.Viewer
        if (v != null) {
            savePosition()
            v.state.close()
        }
        (screen as? Screen.Merge)?.let { it.state.close(it.files.firstOrNull()?.copy?.parentFile) }
        exported = null
        doc?.let { if (!unsaved) deleteWorkspace(it.state.id) }
        doc = null
        unsaved = false
        busy = false
    }

    private fun deleteWorkspace(id: String) {
        scope.launch { onWorkspaces { workspaces.delete(id) } }
    }

    private val workspaceLock = Mutex()

    /**
     * Workspace files on the IO thread, one change at a time in the order asked: a write and a delete of the same
     * workspace on parallel IO threads would race (the delete removes the write's temporary file).
     */
    private suspend fun <T> onWorkspaces(block: () -> T): T = workspaceLock.withLock { withContext(io) { block() } }

    /**
     * The activity is going away. A document with unsaved changes keeps its workspace for `restore`; a clean one
     * keeps it too unless the activity is finishing for good.
     */
    fun release(finishing: Boolean) {
        // Merge & Pages isn't restored: the activity reads its intent again.
        (screen as? Screen.Merge)?.let { it.state.close(it.files.firstOrNull()?.copy?.parentFile, now = true) }
        val v = screen as? Screen.Viewer
        if (v != null) {
            savePosition()
            v.state.close()
        }
        val d = doc ?: return
        if (finishing && !unsaved) workspaces.delete(d.state.id)
        // Written here and now: the activity's scope, which runs the other writes, is cancelled next.
        else if (workspaces.exists(d.state.id)) workspaces.write(d.state)
    }

    /**
     * The recent entry's thumbnail, as Media Viewer draws PDF tiles: page 1 on white, filling the width from the
     * top, cut at a 3:4 tile.
     */
    private fun thumbnail(uri: String, document: ViewerDocument) {
        scope.launch {
            val png = withContext(render) {
                val g = document.geometry.firstOrNull()
                // The document closes on this thread too, so a closed one is seen here and skipped.
                if (g == null || document.isClosed || g.width <= 0.0) return@withContext null
                val w = THUMB_WIDTH
                val h = (w * g.height / g.width).roundToInt().coerceIn(1, 4 * w)
                com.pagepatch.render.renderOrNull("The recent-files thumbnail") {
                    val page = document.renderer.render(0, w, h)
                    encodePng(if (h > w * 4 / 3) cropImage(page, 0, 0, w, w * 4 / 3) else page)
                }
            } ?: return@launch
            withContext(io) { recent.saveThumbnail(uri, png) }
        }
    }

    private suspend fun copy(uri: String, to: File, progress: (Float?) -> Unit) {
        val total = files.size(uri)
        files.openInput(uri).use { input -> to.outputStream().use { out -> copyStream(input, out, total, progress) } }
    }

    /** Stops when the coroutine doing the copy is cancelled (Cancel while opening), not on another job's state. */
    private suspend fun copyStream(input: InputStream, out: OutputStream, total: Long?, progress: (Float?) -> Unit) {
        val buf = ByteArray(64 * 1024)
        var done = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            done += n
            progress(total?.takeIf { it > 0 }?.let { (done.toFloat() / it).coerceAtMost(1f) })
        }
    }

    private fun write(uri: String, bytes: ByteArray) {
        files.openOutput(uri).use { it.write(bytes) }
    }

    companion object {
        /** D5: private copies and recovery data go 7 days after the last change. */
        const val WORKSPACE_TTL_MS = 7L * 24 * 60 * 60 * 1000
        const val THUMB_WIDTH = 192
        /** Pixels on the longer side of a shared page: sharp on a phone, a few hundred KB as PNG. */
        const val SHARE_PAGE_SIZE = 2048.0

        fun editedName(name: String): String = "${name.removeSuffix(".pdf").removeSuffix(".PDF")}-edited.pdf"
    }
}

/** Over the window while PDFs are dragged onto it. */
@Composable
fun DropHint() {
    androidx.compose.foundation.layout.Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)).testTag("drop-target"),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        Text(stringResource(Res.string.drop_to_open), style = MaterialTheme.typography.titleLarge)
    }
}

/** The licence screen with its way back, which each app's theme provides; without one the menu item is left out. */
val LocalLicencesDialog = androidx.compose.runtime.staticCompositionLocalOf<(@Composable (onClose: () -> Unit) -> Unit)?> { null }

/** The screen for the app's state; the activity supplies the file picker, other apps for links and the clipboard. */
@Composable
fun App(
    app: AppState,
    onOpenPicker: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onCopy: (String) -> Unit,
    onMergePicker: () -> Unit = {},
    onAddToMerge: () -> Unit = {},
) {
    when (val s = app.screen) {
        Screen.Launcher -> LauncherScreen(
            app.recentFiles,
            onOpenPicker = onOpenPicker,
            onMerge = onMergePicker,
            onOpenRecent = { app.open(Source(it.uri, it.name)) },
            onRemove = app::removeRecent,
            onClearRecent = app::clearRecent,
            thumbnail = app::thumbnail,
            recoverable = app.recoverable,
            onRestore = { app.restore(it.id) },
            onDiscard = { app.discardRecoverable(it.id) },
            licencesDialog = LocalLicencesDialog.current,
        )
        is Screen.Opening -> {
            BackHandler(onBack = app::cancelOpening)
            OpeningScreen(s.name, s.progress, app::cancelOpening)
        }
        // No spinner behind the prompt: nothing is loading while the app waits for the password.
        is Screen.Password -> PasswordDialog(s.name, s.wrong, app::submitPassword, app::closeViewer)
        is Screen.Damaged -> {
            BackHandler(onBack = app::closeViewer)
            DamagedScreen(s.name, s.reason.text(), app::closeViewer, onRetry = s.crashedKey?.let { { app.retryCrashed(it) } })
        }
        is Screen.Viewer -> {
            val v = s.state
            val editing = s.mode == Mode.EDIT
            BackHandler {
                when {
                    v.panel != Panel.NONE -> v.openPanel(Panel.NONE)
                    editing && app.editor.escape() -> {}
                    editing -> app.setMode(Mode.VIEW)
                    v.selection != null -> v.clearSelection()
                    v.findOpen -> v.closeFind()
                    else -> app.closeViewer()
                }
            }
            ViewerScreen(
                v, onClose = app::closeViewer, onOpenUrl = onOpenUrl, onCopy = onCopy, unsaved = app.unsaved, onSave = app::save, onShare = if (app.canShare) app::shareDocument else null, onPrint = if (app.canPrint) app::print else null,
                onSharePage = if (app.canShare) app::sharePage else null,
                onSavePage = if (app.canSavePage) app::savePage else null,
                onEdit = if (v.document.viewOnly == null) ({ app.setMode(Mode.EDIT) }) else null,
                edit = if (editing) EditMode(app, app.editor, app.installedFonts, app.typeface) { app.setMode(Mode.VIEW) } else null,
                writing = app.writing, savedName = app.savedName, onSavedShown = app::dismissSaved,
            )
        }
        is Screen.Merge -> {
            BackHandler(onBack = app::closeViewer)
            MergeScreen(s.state, onClose = app::closeViewer, onAdd = onAddToMerge, onExport = app::startExport, exported = app.exported, onOpenExported = { app.open(it) }, onDismissExported = app::dismissExported)
        }
    }
    if (app.screen is Screen.Viewer) {
        com.pagepatch.editor.FlowPromptDialog(app)
        com.pagepatch.editor.ShortcutsDialog(app.editor)
    }
    if (app.confirm != null) {
        AlertDialog(
            onDismissRequest = app::confirmCancel,
            modifier = Modifier.testTag("unsaved-dialog"),
            title = { Text(stringResource(Res.string.unsaved_title)) },
            text = { Text(stringResource(Res.string.unsaved_text)) },
            confirmButton = { TextButton(onClick = app::confirmSave) { Text(stringResource(Res.string.save)) } },
            dismissButton = {
                TextButton(onClick = app::confirmDiscard) { Text(stringResource(Res.string.discard)) }
                TextButton(onClick = app::confirmCancel) { Text(stringResource(Res.string.cancel)) }
            },
        )
    }
    app.notice?.let { n ->
        AlertDialog(
            onDismissRequest = app::dismissNotice,
            text = { Text(stringResource(n)) },
            confirmButton = { TextButton(onClick = app::dismissNotice) { Text(stringResource(Res.string.ok)) } },
        )
    }
    if (app.notice == null && app.xfaScripts > 0) {
        AlertDialog(
            onDismissRequest = app::dismissXfaScripts,
            text = { Text(pluralStringResource(Res.plurals.form_scripts, app.xfaScripts, app.xfaScripts)) },
            confirmButton = { TextButton(onClick = app::dismissXfaScripts) { Text(stringResource(Res.string.ok)) } },
        )
    }
    if (app.notice == null && app.xfaScripts == 0) app.xfaInvalid?.let { v ->
        AlertDialog(
            onDismissRequest = app::dismissXfaInvalid,
            text = { Text(v.message ?: stringResource(Res.string.form_invalid, v.caption ?: v.name)) },
            confirmButton = { TextButton(onClick = app::dismissXfaInvalid) { Text(stringResource(Res.string.ok)) } },
        )
    }
    app.saveFailure?.let { f ->
        AlertDialog(
            onDismissRequest = app::dismissSaveFailure,
            title = { Text(stringResource(Res.string.save_failed_title)) },
            text = { Text(stringResource(if (f.restored) Res.string.save_failed_restored else Res.string.save_failed_text, f.name, f.reason)) },
            confirmButton = { TextButton(onClick = app::dismissSaveFailure) { Text(stringResource(Res.string.ok)) } },
        )
    }
}
