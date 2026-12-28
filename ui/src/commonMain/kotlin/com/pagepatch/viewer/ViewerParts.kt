package com.pagepatch.viewer

import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.filled.Edit
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.pagepatch.ui.res.*
import com.pagepatch.formatFileSize
import com.pagepatch.editor.expandedWindow
import com.pagepatch.core.viewer.OutlineItem
import com.pagepatch.core.viewer.Quad
import com.pagepatch.core.viewer.pageIndicator
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private val Highlight = Color(0x66FFC107)
private val SelectionColor = Color(0x553F7FFF)
private val HandleColor = Color(0xFF3F7FFF)
/** Window width classes of the brief: compact under 600 dp, medium to 839, expanded from 840. */
val wideWindow: Boolean @Composable get() = com.pagepatch.windowWidthDp() >= 600

/** The viewer's keys; false for a key it leaves to others. */
fun handleKey(state: ViewerState, key: Key, ctrl: Boolean, shift: Boolean, onCopy: (String) -> Unit, onPrint: () -> Unit): Boolean {
    val page = state.viewportHeight * 0.9
    when {
        ctrl && key == Key.F -> state.openFind()
        ctrl && key == Key.G -> state.showGoToPage(true)
        ctrl && key == Key.P -> onPrint()
        ctrl && key == Key.C -> state.selectedText?.let(onCopy) ?: return false
        ctrl && (key == Key.Equals || key == Key.Plus || key == Key.NumPadAdd) -> state.setZoom(state.zoom * 1.25)
        ctrl && (key == Key.Minus || key == Key.NumPadSubtract) -> state.setZoom(state.zoom / 1.25)
        ctrl && key == Key.Zero -> state.setZoom(1.0)
        key == Key.F3 || (state.findOpen && key == Key.Enter) -> state.findNext(backward = shift)
        key == Key.Escape -> when {
            state.selection != null -> state.clearSelection()
            state.findOpen -> state.closeFind()
            state.panel != Panel.NONE -> state.openPanel(Panel.NONE)
            else -> return false
        }
        // Plain keys type into the find field while it is open.
        state.findOpen -> return false
        key == Key.PageDown || (key == Key.Spacebar && !shift) -> state.scrollBy(0.0, page)
        key == Key.PageUp || (key == Key.Spacebar && shift) -> state.scrollBy(0.0, -page)
        key == Key.DirectionDown -> state.scrollBy(0.0, 64.0)
        key == Key.DirectionUp -> state.scrollBy(0.0, -64.0)
        key == Key.DirectionRight -> state.scrollBy(64.0, 0.0)
        key == Key.DirectionLeft -> state.scrollBy(-64.0, 0.0)
        key == Key.MoveHome -> state.goToPosition(0)
        key == Key.MoveEnd -> state.goToPosition(state.layout.shownCount - 1)
        else -> return false
    }
    return true
}

/** What edit mode does with touches on the pages instead of the viewer. */
interface PageTouch {
    fun tap(v: ViewerState, x: Double, y: Double)
    fun doubleTap(v: ViewerState, x: Double, y: Double): Boolean
    fun longPress(v: ViewerState, x: Double, y: Double)
    suspend fun gestures(scope: androidx.compose.ui.input.pointer.PointerInputScope, v: ViewerState)
}

@Composable
fun Pages(state: ViewerState, editor: PageTouch?) {
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val scroll = rememberScrollableState { d -> state.scrollBy(0.0, d.toDouble()).second.toFloat() }
    val pan = rememberScrollableState { d -> state.scrollBy(d.toDouble(), 0.0).first.toFloat() }
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val unreadable = stringResource(Res.string.page_unreadable)
    val tooLarge = stringResource(Res.string.page_too_large)
    val messageColour = MaterialTheme.colorScheme.error
    Canvas(
        Modifier
            .fillMaxSize()
            .testTag("pages")
            .onSizeChanged { state.setViewport(it.width.toDouble(), it.height.toDouble()) }
            .pointerInput(state) { pinchZoom(state) }
            .pointerInput(state, editor) { mouseWheelAndMenu(state, menu = editor == null) }
            .then(if (editor != null) Modifier.pointerInput(state, editor) { editor.gestures(this, state) } else Modifier)
            .scrollable(scroll, Orientation.Vertical, reverseDirection = true)
            .scrollable(pan, Orientation.Horizontal, reverseDirection = true)
            .pointerInput(state, editor) {
                detectTapGestures(
                    onTap = { if (editor != null) editor.tap(state, it.x.toDouble(), it.y.toDouble()) else state.tap(it.x.toDouble(), it.y.toDouble()) },
                    onDoubleTap = { if (editor?.doubleTap(state, it.x.toDouble(), it.y.toDouble()) != true) state.doubleTap(it.x.toDouble(), it.y.toDouble()) },
                    onLongPress = { if (editor != null) editor.longPress(state, it.x.toDouble(), it.y.toDouble()) else state.longPress(it.x.toDouble(), it.y.toDouble()) { haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress) } },
                )
            },
    ) {
        val layout = state.layout
        val sx = state.scrollX
        val sy = state.scrollY
        for (i in layout.visiblePages(sy)) {
            val left = (layout.left(i) - sx).toFloat()
            val top = (layout.top(i) - sy).toFloat()
            val w = layout.width(i).toFloat()
            val h = layout.height(i).toFloat()
            drawRect(if (state.night) Color.Black else Color.White, Offset(left, top), androidx.compose.ui.geometry.Size(w, h))
            state.failedPages[i]?.let { failure ->
                val text = measurer.measure(
                    if (failure == PageFailure.TOO_LARGE) tooLarge else unreadable,
                    style = androidx.compose.ui.text.TextStyle(color = messageColour, fontSize = 16.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center),
                    constraints = androidx.compose.ui.unit.Constraints(maxWidth = maxOf(1, (w * 0.8f).roundToInt())),
                )
                drawText(text, topLeft = Offset(left + (w - text.size.width) / 2, top + (h - text.size.height) / 2))
            }
            state.bitmaps[i]?.let {
                drawImage(
                    it.bitmap,
                    dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                    dstSize = IntSize(w.roundToInt(), h.roundToInt()),
                )
            }
            // A sharp part is drawn pixel for pixel; during a pinch its scale no longer matches, and the page bitmap shows alone.
            state.details[i]?.takeIf { kotlin.math.abs(it.area.scale - layout.scale) < 1e-6 }?.let {
                drawImage(it.bitmap, dstOffset = IntOffset(left.roundToInt() + it.area.left, top.roundToInt() + it.area.top))
            }
        }
        state.hit?.let { hit -> drawPath(quadsPath(state, hit.pageIndex, hit.range.quads), Highlight) }
        state.selection?.let { s -> drawPath(quadsPath(state, s.text.pageIndex, s.range.quads), SelectionColor) }
    }
}

/** Ctrl + wheel (and a touchpad pinch, which arrives as one) zooms around the pointer; a right-click opens the viewer's menu. */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.mouseWheelAndMenu(state: ViewerState, menu: Boolean) {
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent(PointerEventPass.Initial)
            val c = e.changes.firstOrNull() ?: continue
            if (e.type == PointerEventType.Scroll && e.keyboardModifiers.isCtrlPressed) {
                val dy = c.scrollDelta.y
                if (dy != 0f) state.zoomBy(Math.pow(1.1, -dy.toDouble()), c.position.x.toDouble(), c.position.y.toDouble())
                e.changes.forEach { it.consume() }
            } else if (menu && e.type == PointerEventType.Press && e.buttons.isSecondaryPressed) {
                state.secondaryClick(c.position.x.toDouble(), c.position.y.toDouble())
                e.changes.forEach { it.consume() }
            }
        }
    }
}

/** Two fingers zoom around their centre; one finger is left to the scrollables. */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.pinchZoom(state: ViewerState) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        var zooming = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val pressed = event.changes.count { it.pressed }
            if (pressed == 0) break
            if (pressed >= 2) {
                if (!zooming) {
                    zooming = true
                    state.startZoomGesture()
                }
                val z = event.calculateZoom()
                val c = event.calculateCentroid()
                if (z != 1f) state.zoomBy(z.toDouble(), c.x.toDouble(), c.y.toDouble())
                event.changes.forEach { it.consume() }
            }
        }
        if (zooming) state.endZoomGesture()
    }
}

private fun quadsPath(state: ViewerState, pageIndex: Int, quads: List<Quad>): Path = Path().apply {
    for (q in quads) {
        for (k in 0 until 4) {
            val p = state.toViewport(pageIndex, q.points[2 * k], q.points[2 * k + 1])
            if (k == 0) moveTo(p[0].toFloat(), p[1].toFloat()) else lineTo(p[0].toFloat(), p[1].toFloat())
        }
        close()
    }
}

/** The start handle under the first char of the selection, the end handle under its last char. */
@Composable
fun SelectionHandles(state: ViewerState) {
    val s = state.selection ?: return
    val quads = s.range.quads
    if (quads.isEmpty()) return
    val first = quads.first().points
    val last = quads.last().points
    Handle(state, start = true, state.toViewport(s.text.pageIndex, first[0], first[1]))
    Handle(state, start = false, state.toViewport(s.text.pageIndex, last[2], last[3]))
}

@Composable
private fun Handle(state: ViewerState, start: Boolean, at: DoubleArray) {
    val size = 24.dp
    val half = with(LocalDensity.current) { size.toPx() / 2 }
    var drag by remember { mutableStateOf(Offset.Zero) }
    Box(
        Modifier
            .offset { IntOffset((at[0] - half).roundToInt(), at[1].roundToInt()) }
            .size(size)
            .testTag(if (start) "selection-start" else "selection-end")
            .background(HandleColor, CircleShape)
            .pointerInput(state, start) {
                detectDragGestures(
                    // The point dragged is just above the handle, on the text line it marks.
                    onDragStart = { drag = Offset(at[0].toFloat(), at[1].toFloat() - half) },
                    onDrag = { change, delta ->
                        change.consume()
                        drag += delta
                        state.dragHandle(start, drag.x.toDouble(), drag.y.toDouble())
                    },
                )
            },
    )
}

/** Right-edge handle for 2 pages or more: dragging it jumps through the document, with a page bubble. */
@Composable
fun ScrollHandle(state: ViewerState, topPx: Int, modifier: Modifier) {
    if (!state.hasScrollHandle || !(state.showBars || state.handleDragging)) return
    val density = LocalDensity.current
    val handleHeight = with(density) { 48.dp.toPx() }
    val track by rememberUpdatedState((state.viewportHeight - topPx - handleHeight).coerceAtLeast(1.0))
    var y by remember { mutableStateOf(0f) }
    Box(modifier.fillMaxHeight().width(160.dp)) {
        val top = topPx + (state.handleFraction * track).roundToInt()
        if (state.handleDragging) {
            Surface(
                Modifier.align(Alignment.TopEnd).offset { IntOffset(-with(density) { 32.dp.roundToPx() }, top) }.testTag("page-bubble"),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.inverseSurface,
            ) { Text(state.indicator, Modifier.padding(12.dp, 8.dp), color = MaterialTheme.colorScheme.inverseOnSurface) }
        }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .offset { IntOffset(0, top) }
                .size(24.dp, 48.dp)
                .testTag("scroll-handle")
                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp, 0.dp, 0.dp, 12.dp))
                .pointerInput(state) {
                    detectVerticalDragGestures(
                        onDragStart = { y = (state.handleFraction * track).toFloat() },
                        onDragEnd = state::endScrollHandleDrag,
                        onDragCancel = state::endScrollHandleDrag,
                        onVerticalDrag = { change, delta ->
                            change.consume()
                            y += delta
                            state.dragScrollHandle(y / track)
                        },
                    )
                },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
/** Share, Share page and Print are left out where they are null (the desktop, for now). */
fun ViewerTopBar(state: ViewerState, onClose: () -> Unit, unsaved: Boolean, writing: Boolean, onSave: () -> Unit, onShare: (() -> Unit)?, onPrint: (() -> Unit)?, onEdit: (() -> Unit)?, onSharePage: (() -> Unit)?, onSavePage: (() -> Unit)?) {
    var menu by remember { mutableStateOf(false) }
    TopAppBar(
        modifier = Modifier.testTag("top-bar"),
        title = {
            Column(Modifier.heightIn(min = 48.dp).clickable { state.showGoToPage(true) }, verticalArrangement = Arrangement.Center) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (unsaved) {
                        val mark = stringResource(Res.string.unsaved_mark)
                        Box(Modifier.padding(end = 6.dp).size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape).testTag("unsaved-mark").semantics { contentDescription = mark })
                    }
                    Text(state.document.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(state.indicator, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("page-indicator"))
            }
        },
        navigationIcon = {
            IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.back)) }
        },
        actions = {
            if (onEdit != null) IconButton(onClick = onEdit, modifier = Modifier.testTag("edit")) { Icon(Icons.Default.Edit, stringResource(Res.string.edit)) }
            if (!state.viewOnly) IconButton(onClick = state::openFind, modifier = Modifier.testTag("find")) { Icon(Icons.Default.Search, stringResource(Res.string.find)) }
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.testTag("viewer-more")) { Icon(Icons.Default.MoreVert, stringResource(Res.string.more)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (unsaved) DropdownMenuItem(text = { Text(stringResource(Res.string.save)) }, onClick = { menu = false; onSave() }, enabled = !writing)
                    if (onShare != null) DropdownMenuItem(text = { Text(stringResource(Res.string.share)) }, onClick = { menu = false; onShare() }, enabled = !writing)
                    if (onSharePage != null) DropdownMenuItem(text = { Text(stringResource(Res.string.share_page)) }, onClick = { menu = false; onSharePage() }, enabled = !writing, modifier = Modifier.testTag("menu-share-page"))
                    if (onSavePage != null) DropdownMenuItem(text = { Text(stringResource(Res.string.save_page)) }, onClick = { menu = false; onSavePage() }, enabled = !writing, modifier = Modifier.testTag("menu-save-page"))
                    if (!state.viewOnly && onPrint != null) DropdownMenuItem(text = { Text(stringResource(Res.string.print)) }, onClick = { menu = false; onPrint() }, enabled = !writing, modifier = Modifier.testTag("menu-print"))
                    DropdownMenuItem(text = { Text(stringResource(Res.string.go_to_page)) }, onClick = { menu = false; state.showGoToPage(true) })
                    DropdownMenuItem(text = { Text(stringResource(Res.string.fit_width)) }, onClick = { menu = false; state.fitWidth() }, modifier = Modifier.testTag("menu-fit-width"))
                    DropdownMenuItem(text = { Text(stringResource(Res.string.fit_page)) }, onClick = { menu = false; state.fitPage() }, modifier = Modifier.testTag("menu-fit-page"))
                    if (expandedWindow) DropdownMenuItem(
                        text = { Text(stringResource(if (state.twoPages) Res.string.one_page else Res.string.two_pages)) },
                        onClick = { menu = false; state.showTwoPages(!state.twoPages) },
                        modifier = Modifier.testTag("menu-two-pages"),
                    )
                    DropdownMenuItem(text = { Text(stringResource(Res.string.properties)) }, onClick = { menu = false; state.showProperties() }, modifier = Modifier.testTag("menu-properties"))
                    if (!state.outline.isNullOrEmpty()) {
                        DropdownMenuItem(text = { Text(stringResource(Res.string.outline)) }, onClick = { menu = false; state.openPanel(Panel.OUTLINE) })
                    }
                    DropdownMenuItem(text = { Text(stringResource(Res.string.thumbnails)) }, onClick = { menu = false; state.openPanel(Panel.THUMBNAILS) })
                    DropdownMenuItem(
                        text = { Text(stringResource(if (state.currentPage in state.bookmarks) Res.string.bookmark_remove else Res.string.bookmark_add)) },
                        onClick = { menu = false; state.toggleBookmark() },
                        modifier = Modifier.testTag("menu-bookmark"),
                    )
                    if (state.bookmarks.isNotEmpty()) {
                        DropdownMenuItem(text = { Text(stringResource(Res.string.bookmarks)) }, onClick = { menu = false; state.openPanel(Panel.BOOKMARKS) }, modifier = Modifier.testTag("menu-bookmarks"))
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(Res.string.night_reading)) },
                        trailingIcon = { Checkbox(checked = state.night, onCheckedChange = null) },
                        onClick = { menu = false; state.toggleNight() },
                    )
                }
            }
        },
        windowInsets = WindowInsets.statusBars,
    )
}

@Composable
fun FindBar(state: ViewerState) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth().testTag("find-bar")) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = state.query,
                onValueChange = state::updateQuery,
                placeholder = { Text(stringResource(Res.string.find_hint)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { state.findNext() }),
                supportingText = when (state.findStatus) {
                    FindStatus.NOT_FOUND -> ({ Text(stringResource(Res.string.find_not_found)) })
                    FindStatus.SEARCHING -> ({ Text(stringResource(Res.string.find_searching)) })
                    FindStatus.FOUND -> {
                        val count = state.matchCount
                        val n = state.hit?.let { count?.numberOf(it) } ?: 0
                        if (count != null && n > 0) ({ Text(stringResource(Res.string.find_count, n, count.total), Modifier.testTag("find-count")) }) else null
                    }
                    else -> null
                },
                modifier = Modifier.weight(1f).focusRequester(focus).testTag("find-field"),
            )
            IconButton(onClick = { state.findNext(backward = true) }) { Icon(Icons.Default.KeyboardArrowUp, stringResource(Res.string.find_previous)) }
            IconButton(onClick = { state.findNext() }) { Icon(Icons.Default.KeyboardArrowDown, stringResource(Res.string.find_next)) }
            if (state.hit != null) TextButton(onClick = state::selectHit) { Text(stringResource(Res.string.select_match)) }
            IconButton(onClick = state::closeFind) { Icon(Icons.Default.Close, stringResource(Res.string.close)) }
        }
    }
}

@Composable
fun SelectionBar(state: ViewerState, onCopy: (String) -> Unit, modifier: Modifier) {
    Surface(tonalElevation = 3.dp, shape = RoundedCornerShape(24.dp), modifier = modifier.padding(16.dp).windowInsetsPadding(WindowInsets.navigationBars)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { state.selectedText?.let(onCopy) }) { Text(stringResource(Res.string.copy)) }
            IconButton(onClick = state::clearSelection) { Icon(Icons.Default.Close, stringResource(Res.string.close)) }
        }
    }
}

@Composable
fun SidePanel(state: ViewerState, modifier: Modifier) {
    val wide = wideWindow
    Surface(modifier.testTag("side-panel"), tonalElevation = 2.dp) {
        Column(Modifier.windowInsetsPadding(WindowInsets.statusBars)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(
                        when (state.panel) {
                            Panel.OUTLINE -> Res.string.outline
                            Panel.BOOKMARKS -> Res.string.bookmarks
                            else -> Res.string.thumbnails
                        },
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f).padding(16.dp),
                )
                IconButton(onClick = { state.openPanel(Panel.NONE) }) { Icon(Icons.Default.Close, stringResource(Res.string.close)) }
            }
            // On a compact window the panel covers the pages, so choosing an entry closes it.
            val done = { if (!wide) state.openPanel(Panel.NONE) }
            when (state.panel) {
                Panel.OUTLINE -> OutlineList(state, done)
                Panel.THUMBNAILS -> Thumbnails(state, done)
                Panel.BOOKMARKS -> BookmarkList(state, done)
                Panel.NONE -> Unit
            }
        }
    }
}

@Composable
private fun OutlineList(state: ViewerState, done: () -> Unit) {
    val rows = remember(state.outline) {
        val out = ArrayList<Pair<Int, OutlineItem>>()
        fun add(items: List<OutlineItem>, depth: Int) {
            for (it in items) {
                out.add(depth to it)
                add(it.items, depth + 1)
            }
        }
        add(state.outline.orEmpty(), 0)
        out
    }
    LazyColumn(Modifier.testTag("outline")) {
        items(rows) { (depth, item) ->
            Text(
                item.title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { state.follow(item.target); done() }
                    .padding(start = (16 + 16 * depth).dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun BookmarkList(state: ViewerState, done: () -> Unit) {
    LazyColumn(Modifier.testTag("bookmarks")) {
        items(state.bookmarks, key = { it }) { page ->
            val label = state.labels?.getOrNull(page)
            val title = if (label != null && label != "${page + 1}") stringResource(Res.string.bookmark_page_label, page + 1, label) else stringResource(Res.string.page_n, page + 1)
            Row(
                Modifier.fillMaxWidth().clickable { state.goToPage(page); done() }.padding(start = 16.dp).testTag("bookmark:$page"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, Modifier.weight(1f).padding(vertical = 12.dp))
                IconButton(onClick = { state.toggleBookmark(page) }) { Icon(Icons.Default.Close, stringResource(Res.string.bookmark_remove)) }
            }
        }
    }
}

@Composable
private fun Thumbnails(state: ViewerState, done: () -> Unit) {
    val widthPx = with(LocalDensity.current) { 120.dp.roundToPx() }
    val grid = rememberLazyGridState(initialFirstVisibleItemIndex = state.currentPage)
    LazyVerticalGrid(GridCells.Adaptive(120.dp), state = grid, modifier = Modifier.testTag("thumbnails")) {
        items(state.pageCount) { i ->
            LaunchedEffect(i) { state.requestThumbnail(i, widthPx) }
            val g = state.document.geometry[i]
            Column(
                Modifier.clickable { state.goToPage(i); done() }.padding(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Canvas(Modifier.fillMaxWidth().aspectRatio((g.width / g.height).toFloat()).background(Color.White)) {
                    state.thumbnails[i]?.let { drawImage(it, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt())) }
                }
                Text(pageIndicator(i, state.pageCount, state.labels), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
fun PropertiesDialog(p: ViewerState.Properties, onClose: () -> Unit) {
    val size = p.bytes?.let { formatFileSize(it) }
    // Points are 1/72 inch: millimetres for most of the world, inches beside them.
    val pageSize = stringResource(
        Res.string.properties_page_size_value,
        "%.0f".format(p.widthPt / 72 * 25.4), "%.0f".format(p.heightPt / 72 * 25.4), "%.2f".format(p.widthPt / 72), "%.2f".format(p.heightPt / 72),
    )
    val rows = buildList {
        add(Res.string.properties_file to p.name)
        size?.let { add(Res.string.properties_size to it) }
        add(Res.string.properties_pages to p.pages.toString())
        add(Res.string.properties_page_size to pageSize)
        p.pdf?.let { pdf ->
            add(Res.string.properties_version to pdf.pdfVersion)
            pdf.title?.let { add(Res.string.properties_title to it) }
            pdf.author?.let { add(Res.string.properties_author to it) }
            pdf.subject?.let { add(Res.string.properties_subject to it) }
            pdf.creator?.let { add(Res.string.properties_creator to it) }
            pdf.producer?.let { add(Res.string.properties_producer to it) }
        }
    }
    AlertDialog(
        onDismissRequest = onClose,
        modifier = Modifier.testTag("properties"),
        title = { Text(stringResource(Res.string.properties)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, value) in rows) {
                    Column {
                        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(value, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(Res.string.close)) } },
    )
}

@Composable
fun GoToPageDialog(state: ViewerState) {
    var input by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    val submit = { invalid = !state.goTo(input) }
    AlertDialog(
        onDismissRequest = { state.showGoToPage(false) },
        title = { Text(stringResource(Res.string.go_to_page)) },
        text = {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it; invalid = false },
                placeholder = { Text(stringResource(Res.string.go_to_page_hint)) },
                supportingText = if (invalid) ({ Text(stringResource(Res.string.go_to_page_invalid)) }) else null,
                isError = invalid,
                singleLine = true,
                // Labels can be letters (A-1, iv), so the keyboard stays a text keyboard when the file has them.
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (state.labels == null) KeyboardType.Number else KeyboardType.Text,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(onGo = { submit() }),
                modifier = Modifier.testTag("go-to-page-field"),
            )
        },
        confirmButton = { TextButton(onClick = submit) { Text(stringResource(Res.string.go)) } },
        dismissButton = { TextButton(onClick = { state.showGoToPage(false) }) { Text(stringResource(Res.string.cancel)) } },
    )
}

/** The viewer's dialogs and menus: go to page, properties, the right-click menu and the OK before a link opens another app. */
@Composable
fun ViewerDialogs(state: ViewerState, onCopy: (String) -> Unit, onOpenUrl: (String) -> Unit) {
    if (state.goToPageOpen) GoToPageDialog(state)
    state.properties?.let { PropertiesDialog(it, state::closeProperties) }
    state.contextMenu?.let { at ->
        // Viewport pixels: in the viewer the pages fill the screen.
        Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(at.x.roundToInt(), at.y.roundToInt()) }) {
            DropdownMenu(expanded = true, onDismissRequest = state::dismissContextMenu, modifier = Modifier.testTag("viewer-menu")) {
                DropdownMenuItem(
                    text = { Text(stringResource(Res.string.copy)) },
                    enabled = state.selectedText != null,
                    onClick = { state.selectedText?.let(onCopy); state.dismissContextMenu() },
                    modifier = Modifier.testTag("menu-copy"),
                )
                DropdownMenuItem(text = { Text(stringResource(Res.string.find)) }, onClick = { state.dismissContextMenu(); state.openFind() }, modifier = Modifier.testTag("menu-find"))
                DropdownMenuItem(text = { Text(stringResource(Res.string.go_to_page)) }, onClick = { state.dismissContextMenu(); state.showGoToPage(true) }, modifier = Modifier.testTag("menu-go-to"))
            }
        }
    }
    state.pendingUrl?.let { url ->
        AlertDialog(
            onDismissRequest = state::dismissUrl,
            title = { Text(stringResource(Res.string.open_link_title)) },
            text = { Text(url) },
            confirmButton = { TextButton(onClick = { state.dismissUrl(); onOpenUrl(url) }) { Text(stringResource(Res.string.open)) } },
            dismissButton = { TextButton(onClick = state::dismissUrl) { Text(stringResource(Res.string.cancel)) } },
        )
    }
}
