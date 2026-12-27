package com.pagepatch.editor

import com.pagepatch.FlowPrompt
import com.pagepatch.core.edit.PageArrange
import com.pagepatch.core.edit.deskewOf
import com.pagepatch.core.edit.isScan
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.ui.graphics.graphicsLayer
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.pluralStringResource
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.runtime.mutableIntStateOf
import com.pagepatch.merge.detectReorderDrag
import com.pagepatch.merge.DRAG_EDGE
import com.pagepatch.merge.KeepComposedWhile
import com.pagepatch.merge.autoScrollWhileDragging
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.zIndex
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.foundation.focusable
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pagepatch.AppState
import com.pagepatch.ui.res.*
import com.pagepatch.core.Rect
import com.pagepatch.core.edit.describeOp
import com.pagepatch.core.edit.documentFonts
import com.pagepatch.core.edit.opPage
import com.pagepatch.core.edit.opTarget
import com.pagepatch.core.fonts.FontFace
import com.pagepatch.viewer.ViewerState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt


private val Accent = Color(0xFF1E88E5)
private val Changed = Color(0xFFFB8C00)
private val Deleted = Color(0xFFE53935)
private val Guide = Color(0xFFD500F9)

/**
 * One finger on the selected box drags it, and in the Add text tool draws the new box; anywhere else the touch
 * goes on to the scrollables. Runs in the Initial pass so a drag is taken before they scroll. A second finger
 * ends the drag and is left to the pinch. A secondary click (mouse) opens the long-press menu.
 */
suspend fun PointerInputScope.editGestures(editor: EditorState, state: ViewerState) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        // A press ends a run of arrow-key nudges before it selects or drags anything.
        editor.flushNudge(state)
        val x0 = down.position.x.toDouble()
        val y0 = down.position.y.toDouble()
        if (currentEvent.buttons.isSecondaryPressed) {
            editor.longPress(state, x0, y0)
            down.consume()
            return@awaitEachGesture
        }
        val kind = editor.dragKindAt(state, x0, y0) ?: return@awaitEachGesture
        var dragging = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val pressed = event.changes.filter { it.pressed }
            if (pressed.size >= 2) {
                editor.cancelDrag()
                return@awaitEachGesture
            }
            val c = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!c.pressed) {
                if (dragging) {
                    c.consume()
                    editor.endDrag(state)
                }
                break
            }
            val x = c.position.x.toDouble()
            val y = c.position.y.toDouble()
            if (!dragging && hypot(x - x0, y - y0) > viewConfiguration.touchSlop) dragging = true
            if (dragging) {
                // Measured from where the finger went down, so the touch slop is not lost.
                editor.dragTo(state, kind, x0, y0, x, y, free = event.keyboardModifiers.isAltPressed)
                c.consume()
            }
        }
    }
}

/** Viewport rectangle of a page rectangle. */
private fun viewRect(state: ViewerState, pageIndex: Int, r: Rect): androidx.compose.ui.geometry.Rect {
    val a = state.toViewport(pageIndex, r.x0, r.y0)
    val b = state.toViewport(pageIndex, r.x1, r.y1)
    return androidx.compose.ui.geometry.Rect(min(a[0], b[0]).toFloat(), min(a[1], b[1]).toFloat(), max(a[0], b[0]).toFloat(), max(a[1], b[1]).toFloat())
}

/** Outlines, the selection with its resize handle, the drag preview, snap guides and the strategy badges. */
@Composable
fun EditOverlay(app: AppState, editor: EditorState, state: ViewerState) {
    val density = LocalDensity.current
    editor.slopPx = with(density) { 24.dp.toPx() }.toDouble()
    editor.snapPx = with(density) { 5.dp.toPx() }.toDouble()
    val pages = app.pages ?: return
    val visible = state.layout.visiblePages(state.scrollY)
    val changedIds = if (editor.showChanges) app.history.ops.map { opTarget(it) }.toSet() else emptySet()
    Canvas(Modifier.fillMaxSize().testTag("edit-overlay")) {
        for (i in visible) {
            val model = pages.getOrNull(i) ?: continue
            for (b in model.textBoxes) {
                val r = viewRect(state, i, b.bbox)
                when {
                    b.id == editor.selected -> {}
                    b.id in changedIds -> drawRect(Changed, r.topLeft, r.size, style = Stroke(2f))
                    else -> drawRect(Accent.copy(alpha = 0.35f), r.topLeft, r.size, style = Stroke(1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f))))
                }
            }
            if (editor.showChanges) {
                val now = model.textBoxes.map { it.id }.toSet()
                app.origPages.getOrNull(i)?.textBoxes?.filter { it.id in changedIds && it.id !in now }?.forEach { b ->
                    val r = viewRect(state, i, b.bbox)
                    drawRect(Deleted, r.topLeft, r.size, style = Stroke(2f))
                }
            }
        }
        val drag = editor.drag
        editor.boxOf(editor.selected)?.let { (model, box) ->
            val r = viewRect(state, model.pageIndex, box.bbox)
            if (drag?.kind == DragKind.MOVE) {
                val moved = viewRect(state, model.pageIndex, Rect(box.bbox.x0 + drag.dx, box.bbox.y0 + drag.dy, box.bbox.x1 + drag.dx, box.bbox.y1 + drag.dy))
                // The box's pixels follow the finger until the move is applied.
                state.bitmaps[model.pageIndex]?.let { pb ->
                    val g = state.layout
                    val left = g.left(model.pageIndex) - state.scrollX
                    val top = g.top(model.pageIndex) - state.scrollY
                    val k = pb.bitmap.width / g.width(model.pageIndex)
                    val sx = ((r.left - left) * k).roundToInt().coerceIn(0, pb.bitmap.width - 1)
                    val sy = ((r.top - top) * k).roundToInt().coerceIn(0, pb.bitmap.height - 1)
                    val sw = (r.width * k).roundToInt().coerceIn(1, pb.bitmap.width - sx)
                    val sh = (r.height * k).roundToInt().coerceIn(1, pb.bitmap.height - sy)
                    drawImage(pb.bitmap, IntOffset(sx, sy), IntSize(sw, sh), IntOffset(moved.left.roundToInt(), moved.top.roundToInt()), IntSize(moved.width.roundToInt(), moved.height.roundToInt()), alpha = 0.8f)
                }
                drawRect(Accent, moved.topLeft, moved.size, style = Stroke(2f))
                drawRect(Accent.copy(alpha = 0.4f), r.topLeft, r.size, style = Stroke(1f))
            } else if (drag?.kind == DragKind.RESIZE) {
                drawRect(Accent, viewRect(state, model.pageIndex, drag.rect!!).let { it.topLeft }, viewRect(state, model.pageIndex, drag.rect).size, style = Stroke(2f))
            } else {
                drawRect(Accent, r.topLeft, r.size, style = Stroke(2.5f))
            }
            if (drag != null) {
                drag.guideX?.let { gx -> val p = state.toViewport(model.pageIndex, gx, 0.0); drawLine(Guide, Offset(p[0].toFloat(), 0f), Offset(p[0].toFloat(), size.height), 1.5f) }
                drag.guideY?.let { gy -> val p = state.toViewport(model.pageIndex, 0.0, gy); drawLine(Guide, Offset(0f, p[1].toFloat()), Offset(size.width, p[1].toFloat()), 1.5f) }
            }
        }
        if (drag?.kind == DragKind.DRAW) {
            val r = viewRect(state, drag.pageIndex, drag.rect!!)
            drawRect(Accent.copy(alpha = 0.12f), r.topLeft, r.size)
            drawRect(Accent, r.topLeft, r.size, style = Stroke(2f))
        }
        editor.draft?.let { d ->
            val r = viewRect(state, d.pageIndex, d.bbox)
            drawRect(Accent.copy(alpha = 0.10f), r.topLeft, r.size)
            drawRect(Accent, r.topLeft, r.size, style = Stroke(2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 4f))))
        }
    }
    // The readout of a move, in points, as on the web.
    val drag = editor.drag
    val sel = editor.boxOf(editor.selected)
    if (drag?.kind == DragKind.MOVE && sel != null) {
        val (model, box) = sel
        val r = viewRect(state, model.pageIndex, box.bbox)
        val text = "x %.1f  y %.1f pt".format(box.bbox.x0 + drag.dx, box.bbox.y1 + drag.dy)
        Text(
            text, color = Color.White, fontSize = 11.sp,
            modifier = Modifier.offset { IntOffset(r.left.roundToInt(), (r.top - 28.dp.toPx()).roundToInt()) }
                .background(Color(0xDD202020), RoundedCornerShape(4.dp)).padding(4.dp, 1.dp).testTag("readout"),
        )
    }
    // Strategy badges of edited boxes: tap for the font, the strategy and the missing characters.
    for (i in visible) {
        val model = pages.getOrNull(i) ?: continue
        for (b in model.textBoxes) {
            val report = editor.report(b.id) ?: continue
            val r = viewRect(state, i, b.bbox)
            val label = stringResource(strategyLabel(report.strategy))
            Box(
                Modifier.offset { IntOffset(r.right.roundToInt() - 4, (r.top - 20.dp.toPx()).roundToInt()) }
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp).clickable { editor.badge = b.id }.testTag("badge:${b.id}"),
                contentAlignment = Alignment.TopStart,
            ) {
                Text(
                    label, color = Color.White, fontSize = 10.sp,
                    modifier = Modifier.background(if (report.strategy == "none") Deleted else Color(0xFF43A047), RoundedCornerShape(4.dp)).padding(4.dp, 1.dp),
                )
            }
        }
    }
    // The resize handle: 48 dp to touch, drawn smaller, at the selected box's bottom-right corner.
    if (sel != null && editor.draft == null && (drag == null || drag.kind == DragKind.RESIZE)) {
        val (model, box) = sel
        // It stays where the drag started, so the pointer positions it reports keep one origin.
        val r = viewRect(state, model.pageIndex, box.bbox)
        Box(
            Modifier.offset { IntOffset((r.right - 24.dp.toPx()).roundToInt(), (r.bottom - 24.dp.toPx()).roundToInt()) }
                .size(48.dp).testTag("resize-handle")
                .pointerInput(editor, box.id, r) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        editor.startResize()
                        val start = Offset(r.right, r.bottom) + (down.position - Offset(24.dp.toPx(), 24.dp.toPx()))
                        while (true) {
                            val e = awaitPointerEvent()
                            val c = e.changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed) {
                                editor.endDrag(state)
                                break
                            }
                            val p = start + (c.position - down.position)
                            editor.dragTo(state, DragKind.RESIZE, start.x.toDouble(), start.y.toDouble(), p.x.toDouble(), p.y.toDouble())
                            c.consume()
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(14.dp).background(Color.White, CircleShape).border(2.dp, Accent, CircleShape))
        }
    }
    editor.menu?.let { (id, at) -> BoxMenu(editor, state, id, at) }
    editor.badge?.let { id -> editor.report(id)?.let { StrategyDialog(it, onDismiss = { editor.badge = null }) } }
}

fun strategyLabel(strategy: String): org.jetbrains.compose.resources.StringResource = when (strategy) {
    "original" -> Res.string.strategy_original
    "substitute" -> Res.string.strategy_substitute
    "emulated" -> Res.string.strategy_emulated
    else -> Res.string.strategy_none
}

@Composable
private fun StrategyDialog(report: com.pagepatch.core.edit.StrategyReport, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("strategy-dialog"),
        title = { Text(stringResource(strategyLabel(report.strategy))) },
        text = {
            Column {
                Text(stringResource(Res.string.strategy_font, report.fontName))
                report.substituteFont?.let { Text(stringResource(Res.string.strategy_substitute_font, it)) }
                val g = report.glyphs
                Text(stringResource(Res.string.strategy_glyphs, g.original, g.substitute, g.composed, g.fallback))
                for (w in report.warnings) Text(w, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.ok)) } },
    )
}

@Composable
private fun BoxMenu(editor: EditorState, state: ViewerState, id: String, at: Offset) {
    Box(Modifier.offset { IntOffset(at.x.roundToInt(), at.y.roundToInt()) }) {
        DropdownMenu(expanded = true, onDismissRequest = editor::dismissMenu, modifier = Modifier.testTag("box-menu")) {
            DropdownMenuItem(text = { Text(stringResource(Res.string.edit_text)) }, onClick = { editor.startEditing(id) })
            DropdownMenuItem(text = { Text(stringResource(Res.string.duplicate)) }, onClick = { editor.duplicate(state, id) })
            DropdownMenuItem(text = { Text(stringResource(Res.string.style)) }, onClick = { editor.openInspector(id) })
            DropdownMenuItem(text = { Text(stringResource(Res.string.delete)) }, onClick = { editor.delete(id) })
        }
    }
}

/** Back to the viewer, undo, redo and save stay in the bar whatever is open. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditTopBar(app: AppState, state: ViewerState, onDone: () -> Unit) {
    TopAppBar(
        modifier = Modifier.testTag("edit-bar"),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (app.unsaved) {
                    val mark = stringResource(Res.string.unsaved_mark)
                    Box(Modifier.padding(end = 6.dp).size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape).testTag("unsaved-mark").semantics { contentDescription = mark })
                }
                Text(state.document.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            }
        },
        navigationIcon = {
            IconButton(onClick = onDone, modifier = Modifier.testTag("back-to-viewer")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.back_to_viewer)) }
        },
        actions = {
            val undo = stringResource(Res.string.undo)
            val redo = stringResource(Res.string.redo)
            IconButton(onClick = app::undo, enabled = app.history.canUndo, modifier = Modifier.testTag("undo")) { Icon(painterResource(Res.drawable.ic_undo), undo) }
            IconButton(onClick = app::redo, enabled = app.history.canRedo, modifier = Modifier.testTag("redo")) { Icon(painterResource(Res.drawable.ic_redo), redo) }
            TextButton(onClick = app::save, enabled = app.unsaved && !app.busy && !app.writing, modifier = Modifier.testTag("save")) { Text(stringResource(Res.string.save)) }
            var menu by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.testTag("edit-more")) { Icon(Icons.Default.MoreVert, stringResource(Res.string.more)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (app.canShare) DropdownMenuItem(text = { Text(stringResource(Res.string.share)) }, onClick = { menu = false; app.shareDocument() }, enabled = !app.writing, modifier = Modifier.testTag("edit-share"))
                    if (app.canPrint) DropdownMenuItem(text = { Text(stringResource(Res.string.print)) }, onClick = { menu = false; app.print() }, enabled = !app.writing, modifier = Modifier.testTag("edit-print"))
                    DropdownMenuItem(text = { Text(stringResource(Res.string.shortcuts)) }, onClick = { menu = false; app.editor.help = true }, modifier = Modifier.testTag("edit-shortcuts"))
                    if (app.fields.isNotEmpty() || app.signatureFields.isNotEmpty()) {
                        DropdownMenuItem(text = { Text(stringResource(Res.string.flatten_form)) }, onClick = { menu = false; app.editor.signing.confirmFlatten = true }, modifier = Modifier.testTag("edit-flatten"))
                    }
                }
            }
        },
        windowInsets = WindowInsets.statusBars,
    )
    if (app.busy) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("applying"))
}

/** Select, Add text, Find, Changes, Inspector, Pages and the snapping toggle. */
@Composable
fun EditToolbar(editor: EditorState, modifier: Modifier = Modifier) {
    Surface(modifier.fillMaxWidth(), tonalElevation = 3.dp, shadowElevation = 3.dp) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp).testTag("edit-toolbar"),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            @Composable
            fun chip(label: org.jetbrains.compose.resources.StringResource, selected: Boolean, tag: String, onClick: () -> Unit) =
                FilterChip(selected = selected, onClick = onClick, label = { Text(stringResource(label)) }, modifier = Modifier.heightIn(min = 48.dp).testTag(tag))
            chip(Res.string.tool_select, editor.tool == Tool.SELECT, "tool-select") { editor.chooseTool(Tool.SELECT) }
            if (!editor.fillOnly) {
                chip(Res.string.tool_add_text, editor.tool == Tool.ADD_TEXT, "tool-add-text") { editor.chooseTool(Tool.ADD_TEXT) }
                FilterChip(
                    selected = editor.tool == Tool.TABLE, enabled = editor.tool == Tool.TABLE || !editor.gridLocked,
                    onClick = { editor.chooseTool(if (editor.tool == Tool.TABLE) Tool.SELECT else Tool.TABLE) },
                    label = { Text(stringResource(Res.string.tool_table)) }, modifier = Modifier.heightIn(min = 48.dp).testTag("tool-table"),
                )
                chip(Res.string.tool_sign, editor.tool == Tool.SIGN, "tool-sign") { editor.chooseTool(if (editor.tool == Tool.SIGN) Tool.SELECT else Tool.SIGN) }
            }
            chip(Res.string.find, editor.sheet == Sheet.FIND, "tool-find") { editor.sheet = if (editor.sheet == Sheet.FIND) Sheet.NONE else Sheet.FIND }
            chip(Res.string.changes, editor.sheet == Sheet.CHANGES, "tool-changes") { editor.sheet = if (editor.sheet == Sheet.CHANGES) Sheet.NONE else Sheet.CHANGES }
            if (editor.selected != null) chip(Res.string.inspector, editor.sheet == Sheet.INSPECTOR, "tool-inspector") { editor.sheet = if (editor.sheet == Sheet.INSPECTOR) Sheet.NONE else Sheet.INSPECTOR }
            if (editor.tool == Tool.ADD_TEXT) chip(Res.string.font, editor.sheet == Sheet.FONTS, "tool-font") { editor.sheet = if (editor.sheet == Sheet.FONTS) Sheet.NONE else Sheet.FONTS }
            if (!editor.fillOnly) {
                chip(Res.string.thumbnails, editor.sheet == Sheet.PAGES, "tool-pages") { editor.sheet = if (editor.sheet == Sheet.PAGES) Sheet.NONE else Sheet.PAGES }
                chip(Res.string.snap, editor.snapping, "tool-snap") { editor.snapping = !editor.snapping }
            }
        }
    }
}

/**
 * The text being typed, docked above the on-screen keyboard so the keyboard never covers it. Done (or Ctrl+Enter)
 * applies, Cancel (or Esc, or Back) drops it.
 */
@Composable
fun DraftBar(editor: EditorState, state: ViewerState, modifier: Modifier = Modifier) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(editor.draft) { if (editor.draft != null) focus.requestFocus() }
    Surface(modifier.fillMaxWidth().imePadding(), tonalElevation = 6.dp, shadowElevation = 6.dp) {
        Column(Modifier.padding(8.dp)) {
            OutlinedTextField(
                value = editor.draftText,
                onValueChange = { editor.draftText = it },
                modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp).focusRequester(focus).testTag("draft-field")
                    .onPreviewKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when {
                            e.key == Key.Enter && e.isCtrlPressed -> { editor.applyDraft(state); true }
                            e.key == Key.Escape -> { editor.cancelDraft(); true }
                            else -> false
                        }
                    },
                label = { Text(stringResource(if (editor.draft?.boxId == null) Res.string.new_text else Res.string.edit_text)) },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = editor::cancelDraft, modifier = Modifier.heightIn(min = 48.dp).testTag("draft-cancel")) { Text(stringResource(Res.string.cancel)) }
                TextButton(onClick = { editor.applyDraft(state) }, modifier = Modifier.heightIn(min = 48.dp).testTag("draft-done")) { Text(stringResource(Res.string.done)) }
            }
        }
    }
}

/** The open sheet: at the bottom of a compact or medium window, at the side of an expanded one. */
@Composable
fun EditorSheet(app: AppState, editor: EditorState, state: ViewerState, fonts: List<FontFace>, typeface: (FontFace) -> FontFamily?, modifier: Modifier = Modifier) {
    if (editor.sheet == Sheet.NONE) return
    val expanded = expandedWindow
    Surface(
        if (expanded) modifier.width(360.dp).fillMaxSize() else modifier.fillMaxWidth().heightIn(max = (com.pagepatch.windowHeightDp() * 0.45f).dp),
        tonalElevation = 2.dp,
        shadowElevation = 8.dp,
        shape = if (expanded) RoundedCornerShape(0.dp) else RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
    ) {
        Column(Modifier.testTag("sheet:${editor.sheet.name.lowercase()}").let { if (expanded) it.windowInsetsPadding(WindowInsets.statusBars) else it }) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(
                        when (editor.sheet) {
                            Sheet.INSPECTOR -> Res.string.inspector
                            Sheet.CHANGES -> Res.string.changes
                            Sheet.FIND -> Res.string.find_replace
                            Sheet.PAGES -> Res.string.thumbnails
                            Sheet.SIGN -> Res.string.tool_sign
                            else -> Res.string.font
                        },
                    ),
                    style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f),
                )
                IconButton(onClick = { editor.sheet = Sheet.NONE }) { Icon(Icons.Default.Close, stringResource(Res.string.close)) }
            }
            HorizontalDivider()
            when (editor.sheet) {
                Sheet.INSPECTOR -> Inspector(app, editor, state)
                Sheet.CHANGES -> Changes(app, editor, state)
                Sheet.FIND -> FindReplace(editor, state)
                Sheet.FONTS -> FontPicker(app, editor, state, fonts, typeface)
                Sheet.PAGES -> PageList(app, state)
                Sheet.SIGN -> SignSheet(app, editor)
                else -> {}
            }
        }
    }
}

/** A text field in edit mode: while it has the focus, plain keys type into it instead of being shortcuts. */
fun Modifier.typing(editor: EditorState) = onFocusChanged { editor.typing = it.isFocused }

@Composable
private fun NumField(editor: EditorState, label: String, value: Double, tag: String, modifier: Modifier = Modifier, onCommit: (Double) -> Unit) {
    var text by remember(value) { mutableStateOf("%.1f".format(value)) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = androidx.compose.ui.text.input.ImeAction.Done),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { text.replace(',', '.').toDoubleOrNull()?.let(onCommit) }),
        modifier = modifier.typing(editor).testTag(tag),
    )
}

@Composable
private fun Inspector(app: AppState, editor: EditorState, state: ViewerState) {
    val sel = editor.boxOf(editor.selected)
    if (sel == null) {
        Text(stringResource(Res.string.inspector_none), Modifier.padding(16.dp))
        return
    }
    val (_, box) = sel
    val run = box.runs.first()
    val report = editor.report(box.id)
    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp, 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { editor.startEditing(box.id) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(Res.string.edit_text)) }
            TextButton(onClick = { editor.duplicate(state) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(Res.string.duplicate)) }
            TextButton(onClick = { editor.delete() }, modifier = Modifier.heightIn(min = 48.dp).testTag("inspector-delete")) { Text(stringResource(Res.string.delete)) }
        }
        Text(stringResource(Res.string.inspector_font, run.fontName, "%.1f".format(run.fontSize * hypot(run.matrix[2], run.matrix[3]))))
        if (report != null) {
            Text(stringResource(strategyLabel(report.strategy)), color = if (report.strategy == "none") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            for (w in report.warnings) Text(w, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NumField(editor, "X", box.bbox.x0, "inspector-x", Modifier.weight(1f)) { editor.moveTo(state, it, null, null) }
            NumField(editor, "Y", box.bbox.y1, "inspector-y", Modifier.weight(1f)) { editor.moveTo(state, null, it, null) }
            NumField(editor, "W", box.bbox.x1 - box.bbox.x0, "inspector-w", Modifier.weight(1f)) { editor.moveTo(state, null, null, it) }
        }
        Text(stringResource(Res.string.text_colour), style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((c, name) in SWATCHES) {
                val label = stringResource(name)
                Box(
                    Modifier.size(48.dp).clickable { editor.style(color = com.pagepatch.core.Color("rgb", c)) }.padding(8.dp)
                        .background(Color(c[0].toFloat(), c[1].toFloat(), c[2].toFloat()), CircleShape)
                        .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape).testTag("colour:${c.joinToString(",")}")
                        .semantics { contentDescription = label },
                )
            }
        }
        Text(stringResource(Res.string.alignment), style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((a, label) in listOf("left" to Res.string.align_left, "center" to Res.string.align_center, "right" to Res.string.align_right, "justify" to Res.string.align_justify)) {
                FilterChip(selected = box.align == a, onClick = { editor.style(align = a) }, label = { Text(stringResource(label)) }, modifier = Modifier.heightIn(min = 48.dp).testTag("align:$a"))
            }
        }
        NumField(editor, stringResource(Res.string.line_spacing), box.lineHeight / max(1e-6, run.fontSize * hypot(run.matrix[2], run.matrix[3])), "inspector-spacing") { editor.style(lineSpacing = it) }
    }
}

private val SWATCHES = listOf(
    listOf(0.0, 0.0, 0.0) to Res.string.colour_black, listOf(0.4, 0.4, 0.4) to Res.string.colour_grey, listOf(0.8, 0.1, 0.1) to Res.string.colour_red,
    listOf(0.1, 0.4, 0.8) to Res.string.colour_blue, listOf(0.1, 0.55, 0.2) to Res.string.colour_green, listOf(1.0, 1.0, 1.0) to Res.string.colour_white,
)

@Composable
private fun Changes(app: AppState, editor: EditorState, state: ViewerState) {
    val ops = app.history.ops
    val pages = app.pages.orEmpty()
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = editor.showChanges, onCheckedChange = { editor.showChanges = it }, modifier = Modifier.testTag("show-changes"))
        Text(stringResource(Res.string.show_on_page), Modifier.weight(1f))
        TextButton(onClick = { editor.confirmRevert = true }, enabled = ops.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp).testTag("revert-all")) { Text(stringResource(Res.string.revert_all)) }
    }
    if (ops.isEmpty()) Text(stringResource(Res.string.no_changes), Modifier.padding(16.dp).testTag("no-changes"))
    LazyColumn(Modifier.testTag("changes-list")) {
        itemsIndexed(ops) { i, op ->
            val id = opTarget(op)
            val page = opPage(op, pages, app.origPages)
            val name = if (pages.any { p -> p.tables.any { it.id == id } }) "table" else "box"
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { editor.goToChange(state, id, page) }.padding(start = 16.dp).testTag("change:$i"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(describeOp(op, name, ops.subList(0, i), app.origPages.size), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    page?.let { Text(stringResource(Res.string.page_n, it + 1), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                IconButton(onClick = { app.removeChange(i) }, modifier = Modifier.testTag("undo-change:$i")) { Icon(Icons.Default.Close, stringResource(Res.string.undo_change)) }
            }
        }
    }
    if (editor.confirmRevert) {
        AlertDialog(
            onDismissRequest = { editor.confirmRevert = false },
            title = { Text(stringResource(Res.string.revert_all_title)) },
            text = { Text(stringResource(Res.string.revert_all_text)) },
            confirmButton = { TextButton(onClick = { editor.confirmRevert = false; app.revertAll() }, modifier = Modifier.testTag("revert-confirm")) { Text(stringResource(Res.string.revert_all)) } },
            dismissButton = { TextButton(onClick = { editor.confirmRevert = false }) { Text(stringResource(Res.string.cancel)) } },
        )
    }
}

@Composable
private fun FindReplace(editor: EditorState, state: ViewerState) {
    val matches = editor.matches
    Column(Modifier.padding(16.dp, 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(editor.query, { editor.query = it; editor.showMatch(state, 0) }, Modifier.fillMaxWidth().typing(editor).testTag("find-input"), label = { Text(stringResource(Res.string.find)) }, singleLine = true)
        OutlinedTextField(editor.replacement, { editor.replacement = it }, Modifier.fillMaxWidth().typing(editor).testTag("replace-input"), label = { Text(stringResource(Res.string.replace_with)) }, singleLine = true)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (matches.isEmpty()) stringResource(Res.string.no_matches) else "${editor.matchIndex + 1} / ${matches.size}",
                Modifier.weight(1f).testTag("match-count"),
            )
            IconButton(onClick = { editor.showMatch(state, editor.matchIndex - 1) }, enabled = matches.isNotEmpty()) { Icon(Icons.Default.KeyboardArrowUp, stringResource(Res.string.find_previous)) }
            IconButton(onClick = { editor.showMatch(state, editor.matchIndex + 1) }, enabled = matches.isNotEmpty()) { Icon(Icons.Default.KeyboardArrowDown, stringResource(Res.string.find_next)) }
        }
        Row {
            TextButton(onClick = editor::replaceCurrent, enabled = matches.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp).testTag("replace")) { Text(stringResource(Res.string.replace)) }
            TextButton(onClick = editor::replaceAll, enabled = matches.isNotEmpty(), modifier = Modifier.heightIn(min = 48.dp).testTag("replace-all")) { Text(stringResource(Res.string.replace_all)) }
        }
    }
}

/**
 * Size, then the fonts the PDF uses (a sample cut from the rendered page), Helvetica, Times and Courier, and the
 * installed families (a sample in the face itself). Faces whose licence forbids embedding are shown disabled.
 */
@Composable
private fun FontPicker(app: AppState, editor: EditorState, state: ViewerState, fonts: List<FontFace>, typeface: (FontFace) -> FontFamily?) {
    val docFonts = remember(app.pages) { documentFonts(app.pages.orEmpty()) }
    LazyColumn(Modifier.testTag("font-list")) {
        item {
            NumField(editor, stringResource(Res.string.font_size), editor.fontSize, "font-size", Modifier.padding(16.dp, 4.dp).fillMaxWidth()) { if (it in 1.0..400.0) editor.fontSize = it }
        }
        items(docFonts, key = { "doc:" + it.name + (it.sample != null) }) { f ->
            FontRow(f.name, editor.fontFamily == f.name, onClick = { editor.pickFont(f.name, f.fontSize) }) {
                val run = f.sample
                val pb = run?.let { state.bitmaps[it.pageIndex] }
                if (run != null && pb != null) {
                    val r = viewRect(state, run.pageIndex, run.bbox)
                    val g = state.layout
                    val k = pb.bitmap.width / g.width(run.pageIndex)
                    val sx = ((r.left - (g.left(run.pageIndex) - state.scrollX)) * k).roundToInt().coerceIn(0, pb.bitmap.width - 1)
                    val sy = ((r.top - (g.top(run.pageIndex) - state.scrollY)) * k).roundToInt().coerceIn(0, pb.bitmap.height - 1)
                    val sw = (r.width * k).roundToInt().coerceIn(1, min(pb.bitmap.width - sx, (360 * k).roundToInt().coerceAtLeast(1)))
                    val sh = (r.height * k).roundToInt().coerceIn(1, pb.bitmap.height - sy)
                    val crop = remember(pb, sx, sy, sw, sh) { com.pagepatch.cropImage(pb.bitmap, sx, sy, sw, sh) }
                    Image(crop, null, Modifier.heightIn(max = 28.dp))
                } else {
                    Text(SAMPLE, fontFamily = when (f.name) { "Times-Roman" -> FontFamily.Serif; "Courier" -> FontFamily.Monospace; else -> FontFamily.SansSerif })
                }
            }
        }
        item { Text(stringResource(Res.string.installed_fonts), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(16.dp, 12.dp, 16.dp, 4.dp)) }
        if (app.canAddFonts) item {
            TextButton(onClick = app::requestFontFile, modifier = Modifier.padding(horizontal = 8.dp).heightIn(min = 48.dp).testTag("font-add")) {
                Icon(Icons.Default.Add, null)
                Text(stringResource(Res.string.add_font), Modifier.padding(start = 8.dp))
            }
        }
        items(fonts.distinctBy { it.postscriptName }, key = { "face:" + it.postscriptName }) { face ->
            FontRow(face.postscriptName, editor.fontFamily == face.postscriptName, enabled = face.embeddable, onClick = { editor.pickFont(face.postscriptName, null) }) {
                val tf by produceState<FontFamily?>(null, face) { value = withContext(Dispatchers.IO) { typeface(face) } }
                Text(SAMPLE, fontFamily = tf ?: FontFamily.Default, maxLines = 1)
            }
        }
    }
}

private const val SAMPLE = "The quick brown fox 123"

@Composable
private fun FontRow(name: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit, sample: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick).padding(16.dp, 6.dp).testTag("font:$name"),
    ) {
        Text(name, style = MaterialTheme.typography.bodySmall, color = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
        sample()
    }
}

/**
 * The page list: pages in display order with their tools (move, rotate, blank page after, duplicate, delete, and
 * Straighten on scans). Each change is one arrangePages or deskewPage op, so undo takes it back. Pages the flow
 * added come last and have no tools. A tap goes to the page.
 */
@Composable
private fun PageList(app: AppState, state: ViewerState) {
    val pages = app.pages ?: return
    val ops = app.history.ops
    val list = PageArrange(ops, pages)
    val widthPx = with(LocalDensity.current) { 56.dp.roundToPx() }
    val lineColor = MaterialTheme.colorScheme.primary
    val listState = rememberLazyListState()
    val current by rememberUpdatedState(list)
    // A long press picks a page up; it lands where its centre is dropped, among the arranged pages.
    // fingerY is in the list's item coordinates, grabY in the row's own: they hold while the list scrolls. The row
    // stays in its place, faded, and a copy of its top follows the finger above the list, since its place may scroll away.
    var dragged by remember { mutableStateOf<Int?>(null) }
    var fingerY by remember { mutableFloatStateOf(0f) }
    var grabY by remember { mutableFloatStateOf(0f) }
    var dragHeight by remember { mutableIntStateOf(0) }
    // From the list's item coordinates to the box's, fixed while the list scrolls.
    var itemToBox by remember { mutableFloatStateOf(0f) }
    var target by remember { mutableStateOf<Int?>(null) }
    var box by remember { mutableStateOf<LayoutCoordinates?>(null) }
    fun dropPlace(): Int? {
        val centre = fingerY - grabY + dragHeight / 2
        val over = listState.layoutInfo.visibleItemsInfo.firstOrNull { centre >= it.offset && centre < it.offset + it.size } ?: return target
        return over.index.coerceAtMost(current.order.count { it < current.base } - 1)
    }
    val edgePx = with(LocalDensity.current) { DRAG_EDGE.toPx() }
    LaunchedEffect(dragged) {
        if (dragged == null) return@LaunchedEffect
        autoScrollWhileDragging(listState, edgePx, { fingerY }, { listState.layoutInfo.let { it.viewportStartOffset to it.viewportEndOffset } }) { target = dropPlace() }
    }
    @Composable
    fun summary(k: Int, i: Int) {
        val m = pages[k]
        val changes = ops.count { opPage(it, pages, app.origPages) == k }
        Row(verticalAlignment = Alignment.CenterVertically) {
            val g = state.document.geometry.getOrNull(k)
            Canvas(
                Modifier.width(56.dp).aspectRatio(((g?.width ?: 1.0) / (g?.height ?: 1.0)).toFloat()).background(Color.White)
                    .graphicsLayer { rotationZ = list.rotation(k).toFloat() },
            ) {
                state.thumbnails[k]?.let { drawImage(it, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt())) }
            }
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(stringResource(if (m.added == true) Res.string.page_added_n else Res.string.page_n, i + 1))
                val notes = listOfNotNull(
                    list.rotation(k).takeIf { it != 0 }?.let { "$it°" },
                    changes.takeIf { it > 0 }?.let { pluralStringResource(Res.plurals.unsaved_changes, it, it) },
                    deskewOf(ops, k)?.let { stringResource(Res.string.straightened, String.format(java.util.Locale.ROOT, "%.2f", it.obj.getValue("angle").num)) },
                )
                if (notes.isNotEmpty()) Text(notes.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    Box(Modifier.onPlaced { box = it }) {
        LazyColumn(Modifier.testTag("page-list"), state = listState) {
            itemsIndexed(list.order, key = { _, k -> k }) { i, k ->
                val own = k < list.base
                val m = pages[k]
                LaunchedEffect(k) { if (k < state.pageCount) state.requestThumbnail(k, widthPx) }
                val line = target.takeIf { dragged != null && dragged != k && it == i }?.let { if (it > current.order.indexOf(dragged!!)) 1 else -1 }
                KeepComposedWhile(dragged == k)
                val placed = remember { arrayOfNulls<LayoutCoordinates>(1) }
                Column(
                    Modifier.fillMaxWidth().onPlaced { placed[0] = it }.then(if (dragged == k) Modifier.alpha(0.4f) else Modifier)
                        .drawWithContent {
                            drawContent()
                            if (line != null) drawRect(lineColor, Offset(0f, if (line > 0) size.height - 3.dp.toPx() else 0f), Size(size.width, 3.dp.toPx()))
                        }
                        .then(
                            if (!own) Modifier else Modifier.pointerInput(k) {
                                fun reset() { dragged = null; target = null }
                                detectReorderDrag(
                                    onDragStart = { at ->
                                        if (!app.busy) {
                                            val o = (listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == k }?.offset ?: 0).toFloat()
                                            itemToBox = (placed[0]?.let { me -> box?.localPositionOf(me, Offset.Zero)?.y } ?: o) - o
                                            grabY = at.y; fingerY = o + at.y; dragHeight = size.height; target = current.order.indexOf(k); dragged = k
                                        }
                                    },
                                    onDrag = { change, d -> if (dragged == k) { change.consume(); fingerY += d.y; target = dropPlace() } },
                                    onDragEnd = { val t = target; if (dragged == k && t != null) current.moveTo(k, t)?.let { app.edit(it) }; reset() },
                                    onDragCancel = { reset() },
                                )
                            },
                        )
                        .background(MaterialTheme.colorScheme.surface)
                        .clickable { if (k < state.pageCount) state.goToPage(k) }.padding(horizontal = 12.dp, vertical = 6.dp).testTag("page-row:$k"),
                ) {
                    summary(k, i)
                    if (own) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                            val enabled = !app.busy
                            @Composable
                            fun tool(label: org.jetbrains.compose.resources.StringResource, tag: String, on: Boolean = enabled, onClick: () -> Unit) =
                                TextButton(onClick = onClick, enabled = on, modifier = Modifier.heightIn(min = 48.dp).testTag("$tag:$k")) { Text(stringResource(label)) }
                            tool(Res.string.merge_earlier, "page-up", enabled && i > 0) { list.moveBy(k, -1)?.let { app.edit(it) } }
                            tool(Res.string.merge_later, "page-down", enabled && i < list.order.count { it < list.base } - 1) { list.moveBy(k, 1)?.let { app.edit(it) } }
                            tool(Res.string.merge_rotate, "page-rotate") { app.edit(list.rotate(k)) }
                            tool(Res.string.merge_blank, "page-blank") { app.edit(list.insertBlank(k)) }
                            tool(Res.string.merge_duplicate, "page-duplicate") { app.edit(list.duplicate(k)) }
                            tool(Res.string.merge_delete, "page-delete", enabled && list.order.count { it < list.base } > 1) { list.remove(k)?.let { app.edit(it) } }
                            if (isScan(m)) {
                                tool(Res.string.straighten, "page-straighten") { app.straighten(k) }
                                if (deskewOf(ops, k) != null) tool(Res.string.straighten_reset, "page-straighten-reset") { app.straighten(k, 0.0) }
                            }
                        }
                    }
                }
                HorizontalDivider()
            }
        }
        val k = dragged
        if (k != null) {
            Box(
                Modifier.offset { IntOffset(0, (fingerY - grabY + itemToBox).roundToInt()) }.fillMaxWidth().zIndex(1f).graphicsLayer { shadowElevation = 8f }
                    .background(MaterialTheme.colorScheme.surface).clearAndSetSemantics { }.padding(horizontal = 12.dp, vertical = 6.dp),
            ) { summary(k, list.order.indexOf(k)) }
        }
    }
}

/** The web editor's list of keyboard shortcuts, opened with `?`. */
@Composable
fun ShortcutsDialog(editor: EditorState) {
    if (!editor.help) return
    val rows = listOf(
        "V / T / B / G" to Res.string.shortcut_tools,
        "PageDown / PageUp, Home / End" to Res.string.shortcut_pages,
        "Ctrl + wheel, Ctrl + = / −" to Res.string.shortcut_zoom,
        "Ctrl + Z / Ctrl + Shift + Z" to Res.string.shortcut_undo,
        "Ctrl + S" to Res.string.shortcut_save,
        "Ctrl + F" to Res.string.shortcut_find,
        "Enter" to Res.string.shortcut_enter,
        "Arrows (Shift: 10 pt)" to Res.string.shortcut_arrows,
        "Tab / Shift + Tab" to Res.string.shortcut_tab,
        "Delete" to Res.string.shortcut_delete,
        "Esc" to Res.string.shortcut_escape,
        "Alt while dragging" to Res.string.shortcut_alt,
        "Ctrl + Enter / Esc" to Res.string.shortcut_apply,
        "Right-click" to Res.string.shortcut_menu,
        "?" to Res.string.shortcut_help,
    )
    AlertDialog(
        onDismissRequest = { editor.help = false },
        modifier = Modifier.testTag("shortcuts"),
        title = { Text(stringResource(Res.string.shortcuts)) },
        text = {
            // The dialog is a window of its own: it takes the keys, and Esc or ? closes it as on the web.
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            val title = stringResource(Res.string.shortcuts)
            Column(
                Modifier.focusRequester(focus).focusable().semantics { contentDescription = title }.onPreviewKeyEvent { e ->
                    val close = e.type == KeyEventType.KeyDown && (e.key == Key.Escape || e.utf16CodePoint == '?'.code)
                    if (close) editor.help = false
                    close
                }.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for ((keys, what) in rows) {
                    Row {
                        Text(keys, Modifier.width(160.dp), style = MaterialTheme.typography.labelLarge)
                        Text(stringResource(what), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { editor.help = false }, Modifier.testTag("shortcuts-close")) { Text(stringResource(Res.string.close)) } },
    )
}

/**
 * The page flow's questions: a new page (copying the header and footer, or empty) or Cancel for content pushed past
 * the last page, with whether a cut table repeats its header rows and a copied page number stays; Yes or No on
 * repeating header rows for a table cut onto an existing page.
 */
@Composable
fun FlowPromptDialog(app: AppState) {
    val p = app.prompt ?: return
    var repeat by remember(p) { mutableStateOf(true) }
    var omit by remember(p) { mutableStateOf(true) }
    val list = app.pages?.let { PageArrange(app.history.ops, it) }
    fun pageNo(k: Int) = (list?.order?.indexOf(k) ?: k) + 1
    when (p) {
        is FlowPrompt.NewPage -> AlertDialog(
            onDismissRequest = {},
            modifier = Modifier.testTag("flow-prompt"),
            text = {
                Column {
                    Text(stringResource(Res.string.flow_new_page, String.format(java.util.Locale.ROOT, "%.1f", p.by), pageNo(p.pageIndex)))
                    if (p.tableIds.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(repeat, { repeat = it }, Modifier.testTag("prompt-repeat"))
                        Text(stringResource(Res.string.flow_repeat_header))
                    }
                    if (p.pageNumber != null) Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(!omit, { omit = !it }, Modifier.testTag("prompt-keep-number"))
                        Text(stringResource(Res.string.flow_keep_number, p.pageNumber))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { app.answerNewPage("copy", repeat, omit) }, Modifier.testTag("prompt-copy")) { Text(stringResource(Res.string.flow_copy)) }
            },
            dismissButton = {
                TextButton(onClick = { app.answerNewPage(null, repeat, omit) }, Modifier.testTag("prompt-cancel")) { Text(stringResource(Res.string.cancel)) }
                TextButton(onClick = { app.answerNewPage("empty", repeat, omit) }, Modifier.testTag("prompt-empty")) { Text(stringResource(Res.string.flow_empty)) }
            },
        )
        is FlowPrompt.Continuation -> AlertDialog(
            onDismissRequest = {},
            modifier = Modifier.testTag("flow-prompt"),
            text = { Text(stringResource(Res.string.flow_continuation, pageNo(p.pageIndex))) },
            confirmButton = { TextButton(onClick = { app.answerContinuation(true) }, Modifier.testTag("prompt-yes")) { Text(stringResource(Res.string.yes)) } },
            dismissButton = { TextButton(onClick = { app.answerContinuation(false) }, Modifier.testTag("prompt-no")) { Text(stringResource(Res.string.no)) } },
        )
    }
}
