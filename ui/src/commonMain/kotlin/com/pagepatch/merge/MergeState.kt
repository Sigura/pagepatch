package com.pagepatch.merge

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.pagepatch.ui.res.*
import com.pagepatch.core.MergeItem
import com.pagepatch.core.PageItem
import com.pagepatch.core.PdfError
import com.pagepatch.core.mergePdfs
import com.pagepatch.core.splitEvery
import com.pagepatch.core.toMergeItems
import com.pagepatch.core.uniqueName
import com.pagepatch.core.writeZip
import com.pagepatch.document.DocumentOpener
import com.pagepatch.document.OpenResult
import com.pagepatch.document.ViewerDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/** A file copied into app storage, in the order received. */
class MergeFile(val name: String, val copy: File)

/** A file of the merge, read: its pages, the password it opened with and a document for thumbnails. */
class MergeSource(val name: String, val bytes: ByteArray, val password: String?, val document: ViewerDocument) {
    val pageCount: Int get() = document.pageCount
}

/** What the merge writes: one PDF or a zip of several, under a suggested name. */
sealed class MergeExport(val name: String) {
    val zip: Boolean get() = this is Files || this is Split
    class All(name: String) : MergeExport(name)
    class Selected(name: String) : MergeExport(name)
    class Files(name: String) : MergeExport(name)
    class Split(name: String, val every: Int) : MergeExport(name)
}

/**
 * Merge & Pages, the port of the web's merge store: files, the page list (order, rotation, blanks, duplicates),
 * the selection and undo. Reading, thumbnails and merging run off the main thread; a merge can be cancelled.
 */
class MergeState(
    files: List<MergeFile>,
    val skipped: Int,
    private val opener: DocumentOpener,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val core: CoroutineDispatcher,
    private val render: CoroutineDispatcher,
) {
    val sources = mutableStateListOf<MergeSource>()
    var pages by mutableStateOf<List<PageItem>>(emptyList())
        private set
    /** Keys of the selected pages, in page order; `anchor` is where a range starts. */
    var selected by mutableStateOf<List<String>>(emptyList())
        private set
    private var anchor: String? = null
    private val undoStack = ArrayList<List<PageItem>>()
    var canUndo by mutableStateOf(false)
        private set
    /** Files being read or a merge running. */
    var busy by mutableStateOf(false)
        private set
    /** Messages for files that couldn't be read and for a failed merge, newest last. */
    val errors = mutableStateListOf<com.pagepatch.UiText>()
    /** A file waiting for its password (`wrong`: the last one didn't open it). */
    var passwordFor by mutableStateOf<Pair<String, Boolean>?>(null)
        private set
    private var passwordAnswer: ((String?) -> Unit)? = null
    /** The export waiting for its destination. */
    var pendingExport: MergeExport? = null
        private set
    private var job: Job? = null
    private var blankId = 0
    private val thumbs = mutableStateMapOf<String, ImageBitmap>()

    init {
        add(files)
    }

    /** Reads `files` and appends their pages. */
    fun add(files: List<MergeFile>) {
        if (files.isEmpty()) return
        busy = true
        job = scope.launch {
            try {
                for (f in files) {
                    val bytes = withContext(io) { f.copy.readBytes() }
                    var password: String? = null
                    var wrong = false
                    while (true) {
                        val r = withContext(core) { opener.open(f.name, bytes, password) }
                        if (r is OpenResult.Opened) {
                            addSource(MergeSource(f.name, bytes, password, r.document))
                            break
                        }
                        if (r is OpenResult.Damaged) {
                            errors.add(com.pagepatch.UiText.res(Res.string.merge_file_error, f.name, r.reason))
                            break
                        }
                        password = askPassword(f.name, wrong || r == OpenResult.WrongPassword) ?: run {
                            errors.add(com.pagepatch.UiText.res(Res.string.merge_file_error, f.name, com.pagepatch.UiText.res(Res.string.merge_password_required)))
                            null
                        } ?: break
                        wrong = true
                    }
                }
            } finally {
                busy = false
            }
        }
    }

    private suspend fun askPassword(name: String, wrong: Boolean): String? = kotlinx.coroutines.suspendCancellableCoroutine { c ->
        passwordFor = name to wrong
        passwordAnswer = { pw ->
            passwordFor = null
            passwordAnswer = null
            c.resumeWith(Result.success(pw))
        }
    }

    fun answerPassword(password: String?) {
        passwordAnswer?.invoke(password)
    }

    private fun addSource(s: MergeSource) {
        pushUndo()
        sources.add(s)
        val k = sources.size - 1
        pages = pages + List(s.pageCount) { PageItem("$k:$it", k, it) }
    }

    private fun pushUndo() {
        undoStack.add(pages)
        if (undoStack.size > 50) undoStack.removeAt(0)
        canUndo = true
    }

    private fun change(next: List<PageItem>) {
        if (next == pages) return
        pushUndo()
        pages = next
    }

    fun undo() {
        val p = undoStack.removeLastOrNull() ?: return
        // Sources only grow, so page items keep their file index: a file added since stays read, its pages go.
        pages = p
        selected = emptyList()
        anchor = null
        canUndo = undoStack.isNotEmpty()
    }

    private fun inOrder(keys: Collection<String>) = pages.filter { it.key in keys }.map { it.key }

    /** only: just this page; toggle: add or remove it; range: from the anchor to it. */
    fun select(key: String, mode: SelectMode) {
        when (mode) {
            SelectMode.TOGGLE -> {
                selected = if (key in selected) selected - key else inOrder(selected + key)
                anchor = key
            }
            SelectMode.RANGE -> {
                val a = pages.indexOfFirst { it.key == anchor }
                val b = pages.indexOfFirst { it.key == key }
                if (a >= 0 && b >= 0) selected = pages.subList(minOf(a, b), maxOf(a, b) + 1).map { it.key } else select(key, SelectMode.ONLY)
            }
            SelectMode.ONLY -> {
                selected = listOf(key)
                anchor = key
            }
        }
    }

    fun selectAll() {
        selected = pages.map { it.key }
    }

    fun clearSelection() {
        selected = emptyList()
        anchor = null
    }

    fun remove(keys: Collection<String>) {
        val gone = keys.toSet()
        change(pages.filter { it.key !in gone })
        selected = selected.filter { it !in gone }
    }

    /** Turns the pages by `by` degrees clockwise; blanks don't turn. */
    fun rotate(keys: Collection<String>, by: Int) {
        val on = keys.toSet()
        change(pages.map { if (it.key in on && !it.blank) it.copy(rotate = (((it.rotate + by) % 360) + 360) % 360) else it })
    }

    /** Adds a blank page after position `index` (-1: first). */
    fun insertBlank(index: Int) {
        val next = pages.toMutableList()
        next.add(index + 1, PageItem("blank:${++blankId}", -1, -1))
        change(next)
    }

    /** Repeats each page right after itself. */
    fun duplicate(keys: Collection<String>) {
        val on = keys.toSet()
        change(pages.flatMap { p -> if (p.key in on) listOf(p, p.copy(key = "${p.key}+${++blankId}", copyOf = p.copyOf ?: p.key)) else listOf(p) })
    }

    /** Moves the pages `keys` as a block, keeping their order, to where the page at `to` is (after it when moving forward). */
    fun move(keys: Collection<String>, to: Int) {
        val moving = keys.toSet()
        val first = pages.indexOfFirst { it.key in moving }
        if (first < 0 || to !in pages.indices || pages[to].key in moving) return
        val rest = pages.filter { it.key !in moving }
        val at = pages.subList(0, if (first < to) to + 1 else to).count { it.key !in moving }
        change(rest.subList(0, at) + pages.filter { it.key in moving } + rest.subList(at, rest.size))
    }

    /** One step earlier (`by` -1) or later (+1) for the selected block. */
    fun nudge(keys: Collection<String>, by: Int) {
        val idx = pages.indices.filter { pages[it].key in keys }
        if (idx.isEmpty()) return
        move(keys, if (by < 0) idx.first() - 1 else idx.last() + 1)
    }

    val hasPages: Boolean get() = pages.any { !it.blank }

    /** Name of the first file without `.pdf`, the base of every export name. */
    val baseName: String
        get() = (pages.firstOrNull { !it.blank }?.let { sources[it.file].name } ?: "document").replace(Regex("\\.pdf$", RegexOption.IGNORE_CASE), "")

    fun exports(every: Int) = listOf(
        MergeExport.All("$baseName-merged.pdf"),
        MergeExport.Selected("$baseName-selected.pdf"),
        MergeExport.Files("$baseName-files.zip"),
        MergeExport.Split("$baseName-split.zip", every),
    )

    fun requestExport(e: MergeExport) {
        pendingExport = e
    }

    /** The merged bytes of `e`, on the core thread. */
    suspend fun bytesOf(e: MergeExport): ByteArray = withContext(core) {
        val check = { coroutineContext.ensureActive() }
        when (e) {
            is MergeExport.All -> merged(pages, check)
            is MergeExport.Selected -> merged(pages.filter { it.key in selected }, check)
            is MergeExport.Files -> zip(sources.indices.map { k -> sources[k].name to pages.filter { it.file == k } }, check)
            is MergeExport.Split -> zip(splitEvery(pages, e.every, baseName), check)
        }
    }

    private fun merged(list: List<PageItem>, check: () -> Unit): ByteArray =
        mergePdfs(toMergeItems(list) { k -> sources[k].let { MergeItem.File(it.bytes, password = it.password, name = it.name.replace(Regex("\\.pdf$", RegexOption.IGNORE_CASE), "")) } }, check)

    /** Several PDFs in one zip; parts without a page from a file are left out. */
    private fun zip(parts: List<Pair<String, List<PageItem>>>, check: () -> Unit): ByteArray {
        val used = HashSet<String>()
        return writeZip(parts.filter { (_, p) -> p.any { !it.blank } }.map { (name, p) -> uniqueName(name, used) to merged(p, check) })
    }

    /**
     * Writes the pending export through `write` (the destination the user picked; null: cancelled). `done` gets
     * the bytes written when the export was one PDF.
     */
    fun export(write: ((ByteArray) -> Unit)?, done: (MergeExport, ByteArray) -> Unit = { _, _ -> }) {
        val e = pendingExport ?: return
        pendingExport = null
        if (write == null) return
        busy = true
        job = scope.launch {
            try {
                val bytes = bytesOf(e)
                withContext(io) { write(bytes) }
                done(e, bytes)
            } catch (x: CancellationException) {
                throw x
            } catch (x: PdfError) {
                errors.add(com.pagepatch.UiText.raw(x.message ?: x.code.name))
            } catch (x: java.io.IOException) {
                errors.add(com.pagepatch.UiText.raw(x.message ?: x.toString()))
            } catch (x: SecurityException) {
                // The picked destination's provider refused the write.
                errors.add(com.pagepatch.UiText.raw(x.message ?: x.toString()))
            } finally {
                busy = false
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    fun dismissErrors() {
        errors.clear()
    }

    /** The shown size of a page in points (rotation applied); a blank takes the page before it, as the merge does. */
    fun shownSize(index: Int): Pair<Double, Double> {
        val p = pages[index]
        if (p.blank) {
            val prev = (index - 1 downTo 0).firstOrNull { !pages[it].blank } ?: (index + 1 until pages.size).firstOrNull { !pages[it].blank }
            return prev?.let { shownSize(it) } ?: (595.28 to 841.89)
        }
        val g = sources[p.file].document.geometry[p.pageIndex]
        return if (p.rotate % 180 != 0) g.height to g.width else g.width to g.height
    }

    /** Page `pageIndex` of source `file` `width` px wide (unrotated by the list), rendered once off the main thread. */
    fun thumbnail(file: Int, pageIndex: Int, width: Int): ImageBitmap? {
        val key = "$file:$pageIndex"
        thumbs[key]?.let { return it }
        val doc = sources.getOrNull(file)?.document ?: return null
        thumbs.getOrPut("$key:pending") {
            scope.launch {
                val bmp = withContext(render) {
                    val g = doc.geometry[pageIndex]
                    // A failed page keeps its pending mark, so it isn't tried again, and shows no thumbnail.
                    if (doc.isClosed || g.width <= 0.0) null
                    else com.pagepatch.render.renderOrNull("The thumbnail of page ${pageIndex + 1}") { doc.renderer.render(pageIndex, width, (width * g.height / g.width).roundToInt().coerceIn(1, 4 * width)) }
                } ?: return@launch
                thumbs[key] = bmp
            }
            EMPTY
        }
        return null
    }

    /** Closes the documents and deletes the copies, on the render thread, or here when `now` (the activity is going). */
    fun close(dir: File?, now: Boolean = false) {
        job?.cancel()
        val docs = sources.map { it.document }
        val done = {
            docs.forEach { it.close() }
            dir?.deleteRecursively()
        }
        if (now) done() else scope.launch(render) { done() }
    }

    private companion object {
        val EMPTY: ImageBitmap by lazy { ImageBitmap(1, 1) }
    }
}

enum class SelectMode { ONLY, TOGGLE, RANGE }
