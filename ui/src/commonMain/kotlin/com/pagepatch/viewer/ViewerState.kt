package com.pagepatch.viewer

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.pagepatch.ui.res.Res
import com.pagepatch.ui.res.link_unsupported
import org.jetbrains.compose.resources.StringResource
import com.pagepatch.core.Rect
import com.pagepatch.core.mul
import com.pagepatch.core.viewer.ContinuousLayout
import com.pagepatch.core.viewer.LinkTarget
import com.pagepatch.core.viewer.OutlineItem
import com.pagepatch.core.viewer.PageText
import com.pagepatch.core.viewer.Quad
import com.pagepatch.core.viewer.SearchHit
import com.pagepatch.core.viewer.TextRange
import com.pagepatch.core.viewer.applyNightFilter
import com.pagepatch.core.viewer.pageIndicator
import com.pagepatch.core.viewer.pageToPixels
import com.pagepatch.core.viewer.resolvePageInput
import com.pagepatch.core.viewer.PagePoint
import com.pagepatch.document.ViewerDocument
import com.pagepatch.imageFromArgb
import com.pagepatch.logWarning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A rendered page: `scale` is the pixels per point it was rendered at, `night` whether the filter ran on it.
 * `stale`: drawn from the document before an edit, until the edited page is rendered.
 */
class PageBitmap(val bitmap: ImageBitmap, val scale: Double, val night: Boolean, val stale: Boolean = false)

/** Why a page has no bitmap: the renderer couldn't read it, or it didn't fit in memory. */
enum class PageFailure { UNREADABLE, TOO_LARGE }

/** Part of a page in its pixels at `scale`: from (`left`, `top`) to (`right`, `bottom`). */
data class DetailArea(val scale: Double, val night: Boolean, val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun covers(scale: Double, night: Boolean, r: IntArray) =
        abs(this.scale - scale) < 1e-6 && this.night == night && left <= r[0] && top <= r[1] && right >= r[2] && bottom >= r[3]
}

/** The sharp part of a page whose whole bitmap is capped by MAX_PIXELS, at the layout's scale, drawn over the page bitmap. */
class PageDetail(val bitmap: ImageBitmap, val area: DetailArea, val stale: Boolean = false)

/** Selected text on one page, from `anchor` to `focus` in either order. */
class Selection(val text: PageText, val anchor: Int, val focus: Int) {
    val start: Int get() = min(anchor, focus)
    val end: Int get() = max(anchor, focus)
    val range: TextRange by lazy { text.range(start, end) }
}

enum class Panel { NONE, OUTLINE, THUMBNAILS, BOOKMARKS }

enum class FindStatus { IDLE, SEARCHING, FOUND, NOT_FOUND }

/**
 * Everything the viewer shows, in viewport pixels, and the actions on it. Work that reads the document runs on
 * `core` (one thread: core's objects are not thread-safe) and renders on `render`; results come back to `scope`.
 */
class ViewerState(
    document: ViewerDocument,
    parent: CoroutineScope,
    private val core: CoroutineDispatcher,
    private val render: CoroutineDispatcher,
    private val initialPage: Int = 0,
    initialZoom: Double = 1.0,
    bookmarks: List<Int> = emptyList(),
    /** Stores the bookmarks after each change (the recent list, in the app). */
    private val onBookmarks: (List<Int>) -> Unit = {},
) {
    /** Bookmarked pages, by page index, in page order. */
    var bookmarks by mutableStateOf(bookmarks.filter { it in 0 until document.pageCount }.distinct().sorted())
        private set

    fun toggleBookmark(pageIndex: Int = currentPage) {
        bookmarks = if (pageIndex in bookmarks) bookmarks - pageIndex else (bookmarks + pageIndex).sorted()
        onBookmarks(bookmarks)
        if (bookmarks.isEmpty() && panel == Panel.BOOKMARKS) openPanel(Panel.NONE)
    }

    /** The shown bytes; an edit replaces them and keeps the position, the zoom and the old bitmaps until new ones render. */
    var document by mutableStateOf(document)
        private set
    var viewportWidth by mutableDoubleStateOf(0.0)
        private set
    var viewportHeight by mutableDoubleStateOf(0.0)
        private set
    var zoom by mutableDoubleStateOf(initialZoom.coerceIn(MIN_ZOOM, MAX_ZOOM))
        private set
    var scrollX by mutableDoubleStateOf(0.0)
        private set
    var scrollY by mutableDoubleStateOf(0.0)
        private set

    /** Edit mode's display order of the pages (`arrangePages`); null shows the document's own order. */
    var displayOrder by mutableStateOf<List<Int>?>(null)
        private set

    /** Two pages side by side (the viewer's menu, on windows from 840 dp); edit mode shows one column. */
    var twoPages by mutableStateOf(false)
        private set

    val layout: ContinuousLayout by derivedStateOf {
        ContinuousLayout(document.geometry, max(viewportWidth, 1.0), max(viewportHeight, 1.0), zoom, order = displayOrder, columns = if (twoPages) 2 else 1)
    }

    /** Switches between one and two columns, keeping the page on screen and the zoom that fits a row. */
    fun showTwoPages(on: Boolean) {
        if (on == twoPages) return
        val page = currentPage
        twoPages = on
        zoom = MIN_ZOOM
        scrollX = 0.0
        goToPage(page)
    }
    val currentPage: Int by derivedStateOf { layout.currentPage(scrollY) }
    val pageCount: Int get() = document.pageCount

    var labels by mutableStateOf<List<String>?>(null)
        private set
    var outline by mutableStateOf<List<OutlineItem>?>(null)
        private set
    /** The page to come back to: the current one, or the initial page while there is no viewport yet. */
    val position: Int get() = if (viewportWidth <= 0.0) initialPage else currentPage
    val indicator: String get() = if (displayOrder == null) pageIndicator(currentPage, pageCount, labels) else pageIndicator(layout.position(currentPage), layout.shownCount, null)

    val bitmaps = mutableStateMapOf<Int, PageBitmap>()
    /** Pages whose render failed: they show why, and aren't rendered again until the document changes. */
    val failedPages = mutableStateMapOf<Int, PageFailure>()
    // A failed sharp part or thumbnail isn't tried again either; the page bitmap shows without it.
    private val failedDetails = HashSet<Int>()
    private val failedThumbnails = HashSet<Int>()
    private val renderJobs = HashMap<Int, Pair<Job, Double>>()
    val details = mutableStateMapOf<Int, PageDetail>()
    private val detailJobs = HashMap<Int, Pair<Job, DetailArea>>()
    private var zooming = false

    var night by mutableStateOf(false)
        private set
    var barsHidden by mutableStateOf(false)
        private set
    /** The bars came back with an edge swipe and hide again by themselves (`autoHideBars`). */
    var barsRevealed by mutableStateOf(false)
        private set
    var panel by mutableStateOf(Panel.NONE)
        private set
    var goToPageOpen by mutableStateOf(false)
        private set
    /** An external link waiting for the reader's OK before another app opens it. */
    var pendingUrl by mutableStateOf<String?>(null)
        private set
    /** A string resource to show once, as a snackbar. */
    var message by mutableStateOf<StringResource?>(null)
        private set

    fun say(message: StringResource) {
        this.message = message
    }

    /** Only the renderer could read the file: there is no text to find or select. */
    val viewOnly: Boolean get() = document.viewOnly != null

    var findOpen by mutableStateOf(false)
        private set
    var query by mutableStateOf("")
        private set
    var hit by mutableStateOf<SearchHit?>(null)
        private set
    var findStatus by mutableStateOf(FindStatus.IDLE)
        private set
    private var findJob: Job? = null
    /** All matches of `query`, counted after its first hit; null until then. */
    var matchCount by mutableStateOf<com.pagepatch.core.viewer.MatchCount?>(null)
        private set
    private var countJob: Job? = null

    var selection by mutableStateOf<Selection?>(null)
        private set

    val thumbnails = mutableStateMapOf<Int, ImageBitmap>()
    private val thumbnailJobs = HashMap<Int, Job>()

    /** Find, a selection, a panel and dialogs keep the bars on screen. */
    val keepBars: Boolean get() = findOpen || selection != null || pendingUrl != null || goToPageOpen || panel != Panel.NONE
    val showBars: Boolean get() = !barsHidden || keepBars

    val hasScrollHandle: Boolean get() = layout.hasScrollHandle
    val handleFraction: Double get() = layout.handleFraction(scrollY)
    var handleDragging by mutableStateOf(false)
        private set

    private var positioned = false
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    init {
        scope.launch {
            val nav = document.navigation
            val (l, o) = withContext(core) { nav.pageLabels to nav.outline }
            labels = l
            outline = o
        }
    }

    fun setViewport(width: Double, height: Double) {
        if (width == viewportWidth && height == viewportHeight) return
        // The page at the top edge, and how far down it the view starts as a fraction of its height: a resize keeps that place.
        val page = if (positioned) layout.visiblePages(scrollY).firstOrNull() ?: currentPage else currentPage
        val into = layout.height(page).let { h -> if (h > 0) (scrollY - layout.top(page)) / h else 0.0 }
        viewportWidth = width
        viewportHeight = height
        // The first resize goes to the page the file was left on.
        scrollY = if (positioned) layout.top(page) + into * layout.height(page) else layout.scrollFor(initialPage.coerceIn(0, max(0, pageCount - 1)))
        positioned = true
        clampScroll()
        refreshPages()
    }

    private val maxScrollX: Double get() = max(0.0, layout.contentWidth - viewportWidth)

    private fun clampScroll() {
        scrollX = scrollX.coerceIn(0.0, maxScrollX)
        scrollY = scrollY.coerceIn(0.0, layout.maxScroll)
    }

    /** Scrolls by a delta and returns the part used, so flings stop at the ends. */
    fun scrollBy(dx: Double, dy: Double): Pair<Double, Double> {
        val x = scrollX
        val y = scrollY
        scrollX += dx
        scrollY += dy
        clampScroll()
        refreshPages()
        return (scrollX - x) to (scrollY - y)
    }

    fun scrollTo(y: Double) {
        scrollY = y
        clampScroll()
        refreshPages()
    }

    fun goToPage(pageIndex: Int) = scrollTo(layout.scrollFor(pageIndex.coerceIn(0, pageCount - 1)))

    /** Goes to the page at a place from the top, in display order. */
    fun goToPosition(position: Int) {
        if (layout.shownCount > 0) goToPage(layout.pageAt(position.coerceIn(0, layout.shownCount - 1)))
    }

    /** Shows the pages in `order` (null: the document's order) and stays on the page shown, or the first one if it went. */
    fun showOrder(order: List<Int>?) {
        val next = order?.takeIf { it != List(pageCount) { i -> i } }
        if (next == displayOrder) return
        val page = currentPage
        displayOrder = next
        if (positioned) scrollY = layout.scrollFor(if (layout.position(page) >= 0) page else layout.pageAt(0))
        clampScroll()
        refreshPages()
    }

    /** Zooms by `factor` around a viewport point, which stays over the same spot of the page. */
    fun zoomBy(factor: Double, focusX: Double, focusY: Double) = setZoom(zoom * factor, focusX, focusY)

    /** Zoom 1 fits the width; a page taller than the window can be zoomed out to fit it whole (Fit page). */
    private val minZoom: Double
        get() = if (viewportWidth <= 0.0 || pageCount == 0) MIN_ZOOM
        else minOf(MIN_ZOOM, com.pagepatch.core.viewer.fitPageZoom(document.geometry, currentPage, viewportWidth, viewportHeight, columns = layout.columns))

    fun setZoom(value: Double, focusX: Double = viewportWidth / 2, focusY: Double = viewportHeight / 2) {
        val z = value.coerceIn(minZoom, MAX_ZOOM)
        if (z == zoom) return
        val docX = scrollX + focusX
        val docY = scrollY + focusY
        val p = layout.documentToPage(docX, docY)
        val ratio = z / zoom
        zoom = z
        if (p != null) {
            val d = layout.pageToDocument(p.pageIndex, p.x, p.y)
            scrollX = d[0] - focusX
            scrollY = d[1] - focusY
        } else {
            scrollX = docX * ratio - focusX
            scrollY = docY * ratio - focusY
        }
        clampScroll()
        refreshPages()
    }

    /** While a pinch runs, pages keep their bitmaps, drawn scaled; they render sharp once it ends. */
    fun startZoomGesture() {
        zooming = true
    }

    fun endZoomGesture() {
        zooming = false
        refreshPages()
    }

    /**
     * Double tap: back to fit width when zoomed in; otherwise the text column under the tap fills the width,
     * centred, with the tapped line kept where it was. Without a column, or one that already fills the width,
     * it zooms to 200 % around the tap.
     */
    fun doubleTap(x: Double, y: Double) {
        if (zoom > 1.01) return setZoom(1.0, x, y)
        val p = layout.documentToPage(scrollX + x, scrollY + y) ?: return setZoom(2.0, x, y)
        val before = layout
        val docX = scrollX + x
        val docY = scrollY + y
        scope.launch {
            val text = withContext(core) { document.text.page(p.pageIndex) }
            if (layout !== before) return@launch
            val col = before.columnAt(text, docX, docY)
            val target = col?.let { zoom * viewportWidth * (1 - 2 * COLUMN_MARGIN) / (it.x1 - it.x0) }
            if (col == null || target == null || target < 1.05) return@launch setZoom(2.0, x, y)
            setZoom(target, x, y)
            val centre = before.documentToPage((col.x0 + col.x1) / 2, docY, p.pageIndex) ?: return@launch
            scrollX = layout.pageToDocument(p.pageIndex, centre.x, centre.y)[0] - viewportWidth / 2
            clampScroll()
            refreshPages()
        }
    }

    /** A single tap: follows a link, ends a selection, or shows and hides the bars. */
    fun tap(x: Double, y: Double) {
        if (selection != null) {
            selection = null
            return
        }
        val p = layout.documentToPage(scrollX + x, scrollY + y) ?: return toggleBars()
        scope.launch {
            val link = withContext(core) { document.navigation.linkAt(p.pageIndex, p.x, p.y) }
            if (link != null) follow(link.target) else toggleBars()
        }
    }

    fun toggleBars() {
        barsRevealed = false
        if (!keepBars) barsHidden = !barsHidden
    }

    /** The system bars were brought back by an edge swipe while hidden: the app bars come back with them. */
    fun systemBarsRevealed() {
        if (!barsHidden || keepBars) return
        barsHidden = false
        barsRevealed = true
    }

    /** Hides bars shown by an edge swipe, unless find, a selection, a panel or a dialog now keeps them. */
    fun autoHideBars() {
        if (!barsRevealed) return
        barsRevealed = false
        if (!keepBars) barsHidden = true
    }

    fun follow(target: LinkTarget) {
        val dest = target.dest
        when {
            dest != null -> scrollTo(layout.scrollForDestination(dest))
            target.url != null -> pendingUrl = target.url
            target.action == "NextPage" -> goToPosition(layout.position(currentPage) + 1)
            target.action == "PrevPage" -> goToPosition(layout.position(currentPage) - 1)
            target.action == "FirstPage" -> goToPosition(0)
            target.action == "LastPage" -> goToPosition(layout.shownCount - 1)
            else -> message = Res.string.link_unsupported
        }
    }

    fun dismissUrl() {
        pendingUrl = null
    }

    fun dismissMessage() {
        message = null
    }

    fun openPanel(p: Panel) {
        panel = p
        if (p != Panel.THUMBNAILS) {
            thumbnailJobs.values.forEach { it.cancel() }
            thumbnailJobs.clear()
        }
    }

    fun fitWidth() {
        val page = currentPage
        setZoom(MIN_ZOOM)
        goToPage(page)
    }

    fun fitPage() {
        if (viewportWidth <= 0.0 || pageCount == 0) return
        val page = currentPage
        setZoom(com.pagepatch.core.viewer.fitPageZoom(document.geometry, page, viewportWidth, viewportHeight, columns = layout.columns))
        goToPage(page)
    }

    /** The open file's properties, read on the core thread; null while the dialog is closed. */
    var properties by mutableStateOf<Properties?>(null)
        private set

    class Properties(val name: String, val pages: Int, val bytes: Long?, val widthPt: Double, val heightPt: Double, val pdf: com.pagepatch.core.viewer.DocumentProperties?)

    fun showProperties() {
        val d = document
        val page = currentPage
        scope.launch {
            val pdf = if (d.viewOnly != null) null else withContext(core) { com.pagepatch.core.viewer.documentProperties(d.doc) }
            val g = d.geometry[page]
            properties = Properties(d.name, d.pageCount, d.fileSize, g.width, g.height, pdf)
        }
    }

    fun closeProperties() {
        properties = null
    }

    fun showGoToPage(open: Boolean) {
        goToPageOpen = open
    }

    /** Go-to-page input: a page label or a number from 1. False when it names no page. */
    fun goTo(input: String): Boolean {
        if (displayOrder != null) {
            goToPosition(resolvePageInput(input, layout.shownCount, null) ?: return false)
        } else {
            goToPage(resolvePageInput(input, pageCount, labels) ?: return false)
        }
        goToPageOpen = false
        return true
    }

    fun dragScrollHandle(fraction: Double) {
        handleDragging = true
        scrollTo(layout.scrollForHandle(fraction))
    }

    fun endScrollHandleDrag() {
        handleDragging = false
    }

    fun toggleNight() {
        night = !night
        refreshPages()
    }

    fun openFind() {
        if (viewOnly) return
        findOpen = true
        barsHidden = false
        barsRevealed = false
    }

    fun closeFind() {
        findOpen = false
        updateQuery(query)
    }

    fun updateQuery(q: String) {
        query = q
        findJob?.cancel()
        countJob?.cancel()
        countJob = null
        matchCount = null
        hit = null
        findStatus = FindStatus.IDLE
    }

    /** The next match after the current one, or from the current page; pages are read one at a time, cancellably. */
    fun findNext(backward: Boolean = false) {
        val q = query
        if (q.isBlank()) return
        findJob?.cancel()
        val from = hit?.pageIndex ?: currentPage
        val after = hit?.range?.start ?: -1
        findStatus = FindStatus.SEARCHING
        findJob = scope.launch {
            val job = coroutineContext.job
            val found = withContext(core) { document.text.findNext(q, from, after, backward) { if (!job.isActive) throw CancellationException() } }
            hit = found
            findStatus = if (found == null) FindStatus.NOT_FOUND else FindStatus.FOUND
            if (found != null) reveal(found.pageIndex, found.range.quads)
            // Counting reads every page; past the text cache's size it would evict the pages find and selection use.
            if (found != null && countJob == null && pageCount <= COUNT_MAX_PAGES) countJob = scope.launch {
                val counting = coroutineContext.job
                matchCount = withContext(core) { document.text.countMatches(q) { if (!counting.isActive) throw CancellationException() } }
            }
        }
    }

    /** Turns the current match into a selection, whose handles can then be dragged. */
    fun selectHit() {
        val h = hit ?: return
        scope.launch {
            val text = withContext(core) { document.text.page(h.pageIndex) }
            selection = Selection(text, h.range.start, h.range.end)
        }
    }

    /** A long press selects the word under it. */
    /** Where a right-click opened the viewer's menu, in viewport pixels. */
    var contextMenu by mutableStateOf<androidx.compose.ui.geometry.Offset?>(null)
        private set

    /** A right-click keeps the selection, or selects the word under the pointer as a long press does, and opens the menu. */
    fun secondaryClick(x: Double, y: Double) {
        if (selection == null) longPress(x, y)
        contextMenu = androidx.compose.ui.geometry.Offset(x.toFloat(), y.toFloat())
    }

    fun dismissContextMenu() {
        contextMenu = null
    }

    /** `onSelected` runs once a word is selected: the screen's haptic tick. */
    fun longPress(x: Double, y: Double, onSelected: () -> Unit = {}) {
        if (viewOnly) return
        val p = layout.documentToPage(scrollX + x, scrollY + y) ?: return
        scope.launch {
            val text = withContext(core) { document.text.page(p.pageIndex) }
            val offset = text.offsetAt(p.x, p.y) ?: return@launch
            val word = text.wordAt(offset)
            if (word.isEmpty()) return@launch
            selection = Selection(text, word.first, word.last + 1)
            onSelected()
        }
    }

    /** Moves the start or end handle of the selection to a viewport point, on the selection's page. */
    fun dragHandle(start: Boolean, x: Double, y: Double) {
        val s = selection ?: return
        val p = layout.documentToPage(scrollX + x, scrollY + y, s.text.pageIndex) ?: return
        val offset = s.text.offsetAt(p.x, p.y) ?: return
        selection = Selection(s.text, if (start) s.end else s.start, offset)
    }

    fun clearSelection() {
        selection = null
    }

    val selectedText: String? get() = selection?.range?.text

    /** Viewport position of a point in a page's user space. */
    fun toViewport(pageIndex: Int, x: Double, y: Double): DoubleArray {
        val d = layout.pageToDocument(pageIndex, x, y)
        return doubleArrayOf(d[0] - scrollX, d[1] - scrollY)
    }

    /** Scrolls a rectangle of a page into view, as `reveal` does for text. */
    fun reveal(pageIndex: Int, r: Rect) = reveal(pageIndex, listOf(Quad(doubleArrayOf(r.x0, r.y0, r.x1, r.y0, r.x1, r.y1, r.x0, r.y1))))

    /** Scrolls a range of a page into view, about a third down the viewport, unless it is already shown. */
    private fun reveal(pageIndex: Int, quads: List<Quad>) {
        if (quads.isEmpty()) return goToPage(pageIndex)
        val pts = quads.flatMap { q -> (0 until 4).map { layout.pageToDocument(pageIndex, q.points[2 * it], q.points[2 * it + 1]) } }
        val top = pts.minOf { it[1] }
        val bottom = pts.maxOf { it[1] }
        val left = pts.minOf { it[0] }
        val right = pts.maxOf { it[0] }
        if (top < scrollY || bottom > scrollY + viewportHeight) scrollY = top - viewportHeight / 3
        if (left < scrollX || right > scrollX + viewportWidth) scrollX = (left + right) / 2 - viewportWidth / 2
        clampScroll()
        refreshPages()
    }

    /** Pixels per point for a page's bitmap: the layout's scale, lowered so that no bitmap passes MAX_PIXELS. */
    private fun renderScale(pageIndex: Int): Double {
        val g = document.geometry[pageIndex]
        val s = layout.scale
        val px = g.width * s * g.height * s
        return if (px > MAX_PIXELS) s * sqrt(MAX_PIXELS / px) else s
    }

    /** Renders the pages on screen and one on each side, and drops the bitmaps of all others. */
    fun refreshPages() {
        if (viewportWidth <= 0 || viewportHeight <= 0 || pageCount == 0) return
        val keep = layout.visiblePages(scrollY, extra = 1)
        for (i in bitmaps.keys.toList()) if (i !in keep) bitmaps.remove(i)
        for (i in renderJobs.keys.toList()) if (i !in keep) renderJobs.remove(i)?.first?.cancel()
        for (i in keep) {
            if (i in failedPages) continue
            val scale = renderScale(i)
            val have = bitmaps[i]
            val stale = have == null || have.stale || (!zooming && (abs(have.scale - scale) > 1e-6 || have.night != night))
            if (!stale) continue
            val running = renderJobs[i]
            if (running != null && running.first.isActive && (zooming || running.second == scale)) continue
            running?.first?.cancel()
            renderJobs[i] = launchRender(i, scale, night) to scale
        }
        val visible = layout.visiblePages(scrollY)
        for (i in details.keys.toList()) if (i !in visible) details.remove(i)
        for (i in detailJobs.keys.toList()) if (i !in visible) detailJobs.remove(i)?.first?.cancel()
        if (!zooming) for (i in visible) refreshDetail(i)
    }

    /** The part of a page on screen, in its pixels at the layout's scale (left, top, right, bottom); null when none is. */
    private fun visiblePart(pageIndex: Int, pw: Int, ph: Int): IntArray? {
        val x = scrollX - layout.left(pageIndex)
        val y = scrollY - layout.top(pageIndex)
        val r = intArrayOf(
            floor(x).toInt().coerceIn(0, pw), floor(y).toInt().coerceIn(0, ph),
            ceil(x + viewportWidth).toInt().coerceIn(0, pw), ceil(y + viewportHeight).toInt().coerceIn(0, ph),
        )
        return r.takeIf { it[2] > it[0] && it[3] > it[1] }
    }

    /** A page too large for one sharp bitmap gets its visible part rendered sharp, with a margin so small scrolls reuse it. */
    private fun refreshDetail(i: Int) {
        if (i in failedPages || i in failedDetails) return
        val s = layout.scale
        if (renderScale(i) >= s - 1e-9) {
            details.remove(i)
            detailJobs.remove(i)?.first?.cancel()
            return
        }
        val g = document.geometry[i]
        val pw = max(1, (g.width * s).roundToInt())
        val ph = max(1, (g.height * s).roundToInt())
        val v = visiblePart(i, pw, ph) ?: return
        val have = details[i]
        if (have != null && !have.stale && have.area.covers(s, night, v)) return
        val running = detailJobs[i]
        if (running != null && running.first.isActive && running.second.covers(s, night, v)) return
        running?.first?.cancel()
        val mx = (viewportWidth * DETAIL_MARGIN).roundToInt()
        val my = (viewportHeight * DETAIL_MARGIN).roundToInt()
        val area = DetailArea(s, night, (v[0] - mx).coerceAtLeast(0), (v[1] - my).coerceAtLeast(0), (v[2] + mx).coerceAtMost(pw), (v[3] + my).coerceAtMost(ph))
        detailJobs[i] = launchDetail(i, pw, ph, area) to area
    }

    // A page the renderer can't read throws its own exceptions; a bitmap too large for memory, OutOfMemoryError.
    private inline fun guarded(pageIndex: Int, what: String, failed: (PageFailure) -> Unit, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            logWarning("The $what of page ${pageIndex + 1} didn't fit in memory", e)
            failed(PageFailure.TOO_LARGE)
        } catch (e: RuntimeException) {
            logWarning("The $what of page ${pageIndex + 1} failed", e)
            failed(PageFailure.UNREADABLE)
        }
    }

    private fun launchDetail(pageIndex: Int, pw: Int, ph: Int, a: DetailArea): Job = scope.launch {
        guarded(pageIndex, "sharp part", { failedDetails.add(pageIndex); detailJobs.remove(pageIndex) }) { renderDetail(pageIndex, pw, ph, a) }
    }

    private suspend fun renderDetail(pageIndex: Int, pw: Int, ph: Int, a: DetailArea) {
        val job = currentCoroutineContext().job
        val cancel = { if (!job.isActive) throw CancellationException() }
        val g = document.geometry[pageIndex]
        val w = a.right - a.left
        val h = a.bottom - a.top
        var bitmap = withContext(render) { document.renderer.renderRegion(pageIndex, pw, ph, a.left, a.top, w, h) }
        if (a.night) {
            val areas = withContext(core) { document.imageAreas(pageIndex, cancel) }
            bitmap = withContext(render) {
                val pixels = IntArray(w * h)
                bitmap.readPixels(pixels)
                val toPart = doubleArrayOf(1.0, 0.0, 0.0, 1.0, -a.left.toDouble(), -a.top.toDouble())
                applyNightFilter(pixels, w, h, areas, mul(pageToPixels(g.view, g.rotate.toDouble(), a.scale), toPart), cancel)
                imageFromArgb(pixels, w, h)
            }
        }
        details[pageIndex] = PageDetail(bitmap, a)
        detailJobs.remove(pageIndex)
    }

    private fun launchRender(pageIndex: Int, scale: Double, night: Boolean): Job = scope.launch {
        guarded(pageIndex, "render", { failedPages[pageIndex] = it; renderJobs.remove(pageIndex) }) { renderPage(pageIndex, scale, night) }
    }

    private suspend fun renderPage(pageIndex: Int, scale: Double, night: Boolean) {
        val job = currentCoroutineContext().job
        val cancel = { if (!job.isActive) throw CancellationException() }
        val g = document.geometry[pageIndex]
        val w = max(1, (g.width * scale).roundToInt())
        val h = max(1, (g.height * scale).roundToInt())
        var bitmap = withContext(render) { document.renderer.render(pageIndex, w, h) }
        if (night) {
            val areas = withContext(core) { document.imageAreas(pageIndex, cancel) }
            bitmap = withContext(render) {
                val pixels = IntArray(w * h)
                bitmap.readPixels(pixels)
                applyNightFilter(pixels, w, h, areas, pageToPixels(g.view, g.rotate.toDouble(), scale), cancel)
                imageFromArgb(pixels, w, h)
            }
        }
        bitmaps[pageIndex] = PageBitmap(bitmap, scale, night)
        renderJobs.remove(pageIndex)
    }

    /** A thumbnail `widthPx` wide, rendered once when the thumbnails panel first shows it. */
    fun requestThumbnail(pageIndex: Int, widthPx: Int) {
        if (pageIndex in thumbnails || pageIndex in failedThumbnails || thumbnailJobs[pageIndex]?.isActive == true) return
        val g = document.geometry[pageIndex]
        val h = max(1, (widthPx * g.height / g.width).roundToInt())
        thumbnailJobs[pageIndex] = scope.launch {
            guarded(pageIndex, "thumbnail", { failedThumbnails.add(pageIndex); thumbnailJobs.remove(pageIndex) }) {
                val bitmap = withContext(render) { document.renderer.render(pageIndex, widthPx, h) }
                if (thumbnails.size >= MAX_THUMBNAILS) thumbnails.remove(thumbnails.keys.maxBy { abs(it - pageIndex) })
                thumbnails[pageIndex] = bitmap
                thumbnailJobs.remove(pageIndex)
            }
        }
    }

    /** The page under a viewport point and the point in its user space; null in the gaps between pages. */
    fun toPage(x: Double, y: Double): PagePoint? = layout.documentToPage(scrollX + x, scrollY + y)

    /** A viewport point in the user space of a given page, even outside it (a box dragged past the edge). */
    fun toPage(x: Double, y: Double, pageIndex: Int): PagePoint? = layout.documentToPage(scrollX + x, scrollY + y, pageIndex)

    /** Shows the bytes of an edit with the same pages: the old bitmaps stay on screen until the new ones render. */
    fun replaceDocument(next: ViewerDocument) {
        val old = document
        renderJobs.values.forEach { it.first.cancel() }
        renderJobs.clear()
        detailJobs.values.forEach { it.first.cancel() }
        detailJobs.clear()
        thumbnailJobs.values.forEach { it.cancel() }
        thumbnailJobs.clear()
        thumbnails.clear()
        failedPages.clear()
        failedDetails.clear()
        failedThumbnails.clear()
        document = next
        for ((i, b) in bitmaps.toMap()) bitmaps[i] = PageBitmap(b.bitmap, b.scale, b.night, stale = true)
        for ((i, d) in details.toMap()) details[i] = PageDetail(d.bitmap, d.area, stale = true)
        refreshPages()
        CoroutineScope(render).launch { old.close() }
    }

    /** Stops all work, then closes the document on the render thread, after a render that may still be running. */
    fun close() {
        scope.coroutineContext[Job]?.cancel()
        CoroutineScope(render).launch { document.close() }
    }

    companion object {
        const val MIN_ZOOM = 1.0
        /** Find says "3 of 12" in documents up to this many pages (DocumentText's cache). */
        const val COUNT_MAX_PAGES = 32
        const val MAX_ZOOM = 8.0
        /** About 64 MB of ARGB pixels per page bitmap. */
        const val MAX_PIXELS = 16_000_000.0
        /** Part of the viewport rendered past each edge of a page's sharp part. */
        const val DETAIL_MARGIN = 0.25
        const val MAX_THUMBNAILS = 60
        /** Part of the viewport width left on each side of a column zoomed to by a double tap. */
        const val COLUMN_MARGIN = 0.04
    }
}
