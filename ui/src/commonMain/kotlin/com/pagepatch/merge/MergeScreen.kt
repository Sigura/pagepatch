package com.pagepatch.merge

import kotlinx.coroutines.launch
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.round
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.ui.layout.LocalPinnableContainer
import kotlinx.coroutines.coroutineScope
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerKeyboardModifiers
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.pagepatch.ui.res.*
import com.pagepatch.Source
import com.pagepatch.core.PageItem
import com.pagepatch.launcher.PasswordDialog

private val FILE_COLORS = listOf(0xFF0EA5E9, 0xFFF59E0B, 0xFF10B981, 0xFFF43F5E, 0xFF8B5CF6, 0xFF84CC16).map { Color(it) }

/**
 * Merge & Pages: the pages of every file in one grid. A tap selects a page (Ctrl and Shift with a mouse, or a
 * long press to add more by touch); the bar acts on the selection and moves it a page at a time. Export
 * writes one PDF, the selected pages, each file, or every N pages.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MergeScreen(
    state: MergeState,
    onClose: () -> Unit,
    onAdd: () -> Unit = {},
    onExport: (MergeExport) -> Unit = {},
    exported: Source? = null,
    onOpenExported: (Source) -> Unit = {},
    onDismissExported: () -> Unit = {},
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    var menu by remember { mutableStateOf(false) }
    var askEvery by remember { mutableStateOf(false) }
    var every by remember { mutableStateOf(1) }
    // Once a long press selects, taps add to the selection until it is cleared.
    var touchSelecting by remember { mutableStateOf(false) }
    val sel = state.selected
    val title = stringResource(Res.string.merge_title)
    BoxWithConstraints(
        Modifier.fillMaxSize().testTag("merge").focusRequester(focus).focusable().semantics { contentDescription = title }.onPreviewKeyEvent { e ->
            if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when {
                e.isCtrlPressed && e.key == Key.Z -> state.undo()
                e.isCtrlPressed && e.key == Key.A -> state.selectAll()
                e.key == Key.Escape && sel.isNotEmpty() -> state.clearSelection()
                (e.key == Key.Delete || e.key == Key.Backspace) && sel.isNotEmpty() -> state.remove(sel)
                e.isCtrlPressed && e.key == Key.DirectionLeft && sel.isNotEmpty() -> state.nudge(sel, -1)
                e.isCtrlPressed && e.key == Key.DirectionRight && sel.isNotEmpty() -> state.nudge(sel, 1)
                e.isCtrlPressed && e.key == Key.R && sel.isNotEmpty() -> state.rotate(sel, if (e.isShiftPressed) -90 else 90)
                e.isCtrlPressed && e.key == Key.D && sel.isNotEmpty() -> state.duplicate(sel)
                else -> return@onPreviewKeyEvent false
            }
            true
        },
    ) {
        val compact = maxWidth < 600.dp
        Column(Modifier.fillMaxSize()) {
            TopAppBar(
                title = { Text(if (sel.isEmpty()) stringResource(Res.string.merge_title) else stringResource(Res.string.merge_selected, sel.size)) },
                navigationIcon = {
                    if (sel.isEmpty()) IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.back)) }
                    else IconButton(onClick = { state.clearSelection(); touchSelecting = false }, Modifier.testTag("merge-clear")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.merge_clear)) }
                },
                actions = {
                    if (!compact && sel.isNotEmpty()) SelectionActions(state, sel)
                    TextButton(onClick = state::undo, enabled = state.canUndo, modifier = Modifier.testTag("merge-undo")) { Text(stringResource(Res.string.undo)) }
                    TextButton(onClick = onAdd, modifier = Modifier.testTag("merge-add")) { Text(stringResource(Res.string.merge_add)) }
                    TextButton(
                        onClick = { onExport(state.exports(every)[0]) },
                        enabled = state.hasPages && !state.busy,
                        modifier = Modifier.testTag("merge-save"),
                    ) { Text(stringResource(Res.string.save)) }
                    Box {
                        IconButton(onClick = { menu = true }, Modifier.testTag("merge-menu")) { Icon(Icons.Default.MoreVert, stringResource(Res.string.more)) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            val (_, selected, files, _) = state.exports(every)
                            DropdownMenuItem(
                                text = { Text(stringResource(Res.string.merge_export_selected, sel.size)) },
                                enabled = state.pages.any { !it.blank && it.key in sel } && !state.busy,
                                onClick = { menu = false; onExport(selected) },
                                modifier = Modifier.testTag("export-selected"),
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(Res.string.merge_export_files)) },
                                enabled = state.hasPages && !state.busy,
                                onClick = { menu = false; onExport(files) },
                                modifier = Modifier.testTag("export-files"),
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(Res.string.merge_export_split)) },
                                enabled = state.hasPages && !state.busy,
                                onClick = { menu = false; askEvery = true },
                                modifier = Modifier.testTag("export-split"),
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(Res.string.merge_blank_first)) },
                                onClick = { menu = false; state.insertBlank(-1) },
                                modifier = Modifier.testTag("blank-first"),
                            )
                            DropdownMenuItem(text = { Text(stringResource(Res.string.merge_select_all)) }, onClick = { menu = false; state.selectAll() })
                        }
                    }
                },
                windowInsets = WindowInsets.statusBars,
            )
            if (state.busy) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    LinearProgressIndicator(Modifier.weight(1f).testTag("merge-busy"))
                    TextButton(onClick = state::cancel) { Text(stringResource(Res.string.cancel)) }
                }
            }
            if (askEvery) SplitBar(every, onCancel = { askEvery = false }) { n -> askEvery = false; every = n; onExport(state.exports(n)[3]) }
            if (state.skipped > 0) Text(stringResource(Res.string.merge_skipped, state.skipped), Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            if (state.sources.size > 1) FileLegend(state)
            PageGrid(state, Modifier.weight(1f), touchSelecting) { touchSelecting = it }
            if (compact && sel.isNotEmpty()) {
                Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars)) {
                    Row(Modifier.fillMaxWidth().padding(4.dp), horizontalArrangement = Arrangement.SpaceEvenly) { SelectionActions(state, sel) }
                }
            }
        }
    }
    state.passwordFor?.let { (name, wrong) -> PasswordDialog(name, wrong, { state.answerPassword(it) }, { state.answerPassword(null) }) }
    if (state.errors.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = state::dismissErrors,
            modifier = Modifier.testTag("merge-errors"),
            text = { Text(state.errors.map { it.text() }.joinToString("\n")) },
            confirmButton = { TextButton(onClick = state::dismissErrors) { Text(stringResource(Res.string.ok)) } },
        )
    }
    exported?.let { src ->
        AlertDialog(
            onDismissRequest = onDismissExported,
            modifier = Modifier.testTag("merge-exported"),
            text = { Text(stringResource(Res.string.merge_saved, src.name)) },
            confirmButton = { TextButton(onClick = { onDismissExported(); onOpenExported(src) }, Modifier.testTag("open-exported")) { Text(stringResource(Res.string.open)) } },
            dismissButton = { TextButton(onClick = onDismissExported) { Text(stringResource(Res.string.close)) } },
        )
    }
}

/** The page count of each part for "Every N pages", above the grid. */
@Composable
private fun SplitBar(every: Int, onCancel: () -> Unit, onGo: (Int) -> Unit) {
    var text by remember { mutableStateOf(every.toString()) }
    val n = text.toIntOrNull()?.takeIf { it >= 1 }
    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth().testTag("split-bar")) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(Res.string.merge_every), Modifier.padding(end = 12.dp))
            OutlinedTextField(
                text, { text = it.filter(Char::isDigit).take(5) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f).testTag("split-every"),
            )
            TextButton(onClick = onCancel) { Text(stringResource(Res.string.cancel)) }
            TextButton(onClick = { onGo(n!!) }, enabled = n != null, modifier = Modifier.testTag("split-go")) { Text(stringResource(Res.string.save)) }
        }
    }
}

@Composable
private fun SelectionActions(state: MergeState, sel: List<String>) {
    IconButton(onClick = { state.nudge(sel, -1) }, Modifier.testTag("page-earlier")) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(Res.string.merge_earlier)) }
    IconButton(onClick = { state.nudge(sel, 1) }, Modifier.testTag("page-later")) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, stringResource(Res.string.merge_later)) }
    IconButton(onClick = { state.rotate(sel, 90) }, Modifier.testTag("page-rotate")) { Icon(Icons.Default.Refresh, stringResource(Res.string.merge_rotate)) }
    TextButton(onClick = { state.duplicate(sel) }, Modifier.testTag("page-duplicate")) { Text(stringResource(Res.string.merge_duplicate)) }
    IconButton(onClick = { state.insertBlank(state.pages.indexOfLast { it.key in sel }) }, Modifier.testTag("page-blank")) { Icon(Icons.Default.Add, stringResource(Res.string.merge_blank)) }
    IconButton(onClick = { state.remove(sel) }, Modifier.testTag("page-delete")) { Icon(Icons.Default.Delete, stringResource(Res.string.merge_delete)) }
}

@Composable
private fun FileLegend(state: MergeState) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        state.sources.forEachIndexed { k, s ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.padding(end = 4.dp).background(FILE_COLORS[k % FILE_COLORS.size]).padding(5.dp))
                Text(s.name, style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PageGrid(state: MergeState, modifier: Modifier, touchSelecting: Boolean, setTouchSelecting: (Boolean) -> Unit) {
    val thumbPx = with(LocalDensity.current) { 120.dp.roundToPx() }
    // Ctrl and Shift of the last pointer event, for the click that follows it.
    var keys by remember { mutableStateOf(PointerKeyboardModifiers(0)) }
    val grid = rememberLazyGridState()
    val lineColor = MaterialTheme.colorScheme.primary
    // A long press picks the page up (with the selection, if it is selected); it lands on the tile under its centre.
    // finger is in the grid's item coordinates, grab in the tile's own: they hold while the grid scrolls. The tile
    // stays in its place, faded, and a copy follows the finger above the grid, since its place may scroll away.
    var dragged by remember { mutableStateOf<String?>(null) }
    var finger by remember { mutableStateOf(Offset.Zero) }
    var grab by remember { mutableStateOf(Offset.Zero) }
    var dragSize by remember { mutableStateOf(IntSize.Zero) }
    // From the grid's item coordinates to the box's, fixed while the grid scrolls.
    var itemToBox by remember { mutableStateOf(Offset.Zero) }
    var target by remember { mutableStateOf<Int?>(null) }
    var box by remember { mutableStateOf<LayoutCoordinates?>(null) }
    fun dropPlace(): Int? {
        val c = finger - grab + Offset(dragSize.width / 2f, dragSize.height / 2f)
        return grid.layoutInfo.visibleItemsInfo.firstOrNull { c.x >= it.offset.x && c.x < it.offset.x + it.size.width && c.y >= it.offset.y && c.y < it.offset.y + it.size.height }?.index ?: target
    }
    val edgePx = with(LocalDensity.current) { DRAG_EDGE.toPx() }
    LaunchedEffect(dragged) {
        if (dragged == null) return@LaunchedEffect
        autoScrollWhileDragging(grid, edgePx, { finger.y }, { grid.layoutInfo.let { it.viewportStartOffset to it.viewportEndOffset } }) { target = dropPlace() }
    }
    Box(modifier.onPlaced { box = it }) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(132.dp),
            state = grid,
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.testTag("merge-grid").pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) keys = awaitPointerEvent(PointerEventPass.Initial).keyboardModifiers
                }
            },
        ) {
            itemsIndexed(state.pages, key = { _, p -> p.key }) { i, p ->
                val from = state.pages.indexOfFirst { it.key == dragged }
                val line = target.takeIf { dragged != null && dragged != p.key && it == i }?.let { if (it > from) 1 else -1 }
                KeepComposedWhile(dragged == p.key)
                val placed = remember { arrayOfNulls<LayoutCoordinates>(1) }
                PageTile(
                    state, i, p, thumbPx, selected = p.key in state.selected,
                    modifier = Modifier.onPlaced { placed[0] = it }.then(if (dragged == p.key) Modifier.alpha(0.4f) else Modifier.animateItem())
                        .drawWithContent {
                            drawContent()
                            // Before the tile when moving back, after it when moving forward.
                            if (line != null) drawRect(lineColor, Offset(if (line > 0) size.width - 3.dp.toPx() else 0f, 0f), Size(3.dp.toPx(), size.height))
                        }
                        .combinedClickable(
                        onClick = {
                            val mode = when {
                                keys.isShiftPressed -> SelectMode.RANGE
                                keys.isCtrlPressed || (touchSelecting && state.selected.isNotEmpty()) -> SelectMode.TOGGLE
                                else -> SelectMode.ONLY
                            }
                            state.select(p.key, mode)
                        },
                        onLongClick = {
                            if (p.key !in state.selected) state.select(p.key, SelectMode.TOGGLE)
                            setTouchSelecting(true)
                        },
                    ).pointerInput(p.key) {
                        fun reset() { dragged = null; target = null }
                        detectReorderDrag(
                            onDragStart = { at ->
                                val slot = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key == p.key }
                                val o = slot?.offset?.let { Offset(it.x.toFloat(), it.y.toFloat()) } ?: Offset.Zero
                                val inBox = placed[0]?.let { me -> box?.localPositionOf(me, Offset.Zero) } ?: o
                                grab = at; finger = o + at; itemToBox = inBox - o; dragSize = slot?.size ?: size; target = null; dragged = p.key
                            },
                            onDrag = { change, d -> change.consume(); finger += d; target = dropPlace() },
                            onDragEnd = {
                                val t = target
                                if (t != null) state.move(if (p.key in state.selected) state.selected else setOf(p.key), t)
                                reset()
                            },
                            onDragCancel = { reset() },
                        )
                    },
                )
            }
        }
        val shownAt = state.pages.indexOfFirst { it.key == dragged }
        if (shownAt >= 0) {
            val page = state.pages[shownAt]
            val density = LocalDensity.current
            Box(
                Modifier.offset { (finger - grab + itemToBox).round() }.size(with(density) { DpSize(dragSize.width.toDp(), dragSize.height.toDp()) })
                    .zIndex(1f).graphicsLayer { shadowElevation = 8f }.clearAndSetSemantics { },
            ) {
                PageTile(state, shownAt, page, thumbPx, selected = page.key in state.selected, modifier = Modifier.background(MaterialTheme.colorScheme.surface))
            }
        }
    }
}

@Composable
private fun PageTile(state: MergeState, index: Int, p: PageItem, thumbPx: Int, selected: Boolean, modifier: Modifier) {
    val (w, h) = state.shownSize(index)
    val label = if (p.blank) stringResource(Res.string.merge_blank_page) else stringResource(Res.string.merge_page_of, p.pageIndex + 1, state.sources[p.file].name)
    Column(modifier.testTag("merge-page-$index"), horizontalAlignment = Alignment.CenterHorizontally) {
        val outline = if (selected) MaterialTheme.colorScheme.primary else Color(0x33000000)
        Box(
            Modifier.fillMaxWidth().aspectRatio((w / h).toFloat().coerceIn(0.2f, 5f)).border(if (selected) 3.dp else 1.dp, outline).background(Color.White),
            contentAlignment = Alignment.Center,
        ) {
            if (!p.blank) {
                val bmp = state.thumbnail(p.file, p.pageIndex, thumbPx)
                if (bmp != null) {
                    // The thumbnail shows the page as filed; the list's own turn is drawn on top.
                    val turned = p.rotate % 180 != 0
                    val aspect = bmp.width.toFloat() / bmp.height
                    Image(
                        bmp, label,
                        Modifier.then(if (turned) Modifier.fillMaxSize().aspectRatio(aspect, matchHeightConstraintsFirst = true) else Modifier.fillMaxSize()).rotate(p.rotate.toFloat()),
                    )
                }
                Box(Modifier.align(Alignment.TopStart).background(FILE_COLORS[p.file % FILE_COLORS.size]).padding(4.dp))
            }
        }
        Text(
            if (p.blank) label else "${index + 1} · ${p.pageIndex + 1}",
            style = MaterialTheme.typography.labelSmall, maxLines = 1, modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/**
 * Drag to reorder: a finger drags after a long press, so the list still scrolls; a mouse drags at once, once it
 * passes the touch slop, as lists do on desktops.
 */
suspend fun PointerInputScope.detectReorderDrag(
    onDragStart: (Offset) -> Unit,
    onDrag: (PointerInputChange, Offset) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
) = coroutineScope {
    launch { detectDragGesturesAfterLongPress(onDragStart, onDragEnd, onDragCancel, onDrag) }
    launch {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (down.type != PointerType.Mouse || !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
            var over = Offset.Zero
            val start = awaitTouchSlopOrCancellation(down.id) { change, slop -> change.consume(); over = slop } ?: return@awaitEachGesture
            onDragStart(down.position)
            onDrag(start, over)
            val done = drag(start.id) { onDrag(it, it.positionChange()); it.consume() }
            if (done) onDragEnd() else onDragCancel()
        }
    }
}

/** How close to the list's top or bottom a dragged item has to be for the list to scroll. */
val DRAG_EDGE = 56.dp

/**
 * Scrolls [list] each frame while [along] (the finger, in the list's item coordinates) is within [edgePx] of the
 * viewport's start or end, faster the closer it gets, up to a third of the edge per frame. Runs until cancelled.
 * It asks for frames only while there is something to scroll, so a drag held still lets the UI go idle.
 */
suspend fun autoScrollWhileDragging(list: ScrollableState, edgePx: Float, along: () -> Float, viewport: () -> Pair<Int, Int>, onScrolled: () -> Unit) {
    fun depth(): Float {
        val y = along()
        val (start, end) = viewport()
        return when {
            y < start + edgePx -> -(start + edgePx - y)
            y > end - edgePx -> y - (end - edgePx)
            else -> 0f
        }.coerceIn(-edgePx, edgePx)
    }
    while (true) {
        snapshotFlow { depth() }.first { it != 0f }
        withFrameNanos { }
        val d = depth()
        if (d == 0f) continue
        if (list.dispatchRawDelta(d / 3) != 0f) onScrolled()
        // At the end of the list: wait for the finger to move before trying again.
        else snapshotFlow { depth() }.first { it != d }
    }
}

/** Keeps a lazy list's item composed while it is dragged, even once its own place has scrolled out of view. */
@Composable
fun KeepComposedWhile(pinned: Boolean) {
    val container = LocalPinnableContainer.current
    DisposableEffect(pinned, container) {
        val handle = if (pinned) container?.pin() else null
        onDispose { handle?.release() }
    }
}
