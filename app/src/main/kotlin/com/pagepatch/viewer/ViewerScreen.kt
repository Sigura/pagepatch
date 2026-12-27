package com.pagepatch.viewer

import android.app.Activity
import android.graphics.Typeface
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.filled.Edit
import com.pagepatch.AppState
import com.pagepatch.core.fonts.FontFace
import com.pagepatch.editor.DraftBar
import com.pagepatch.editor.EditOverlay
import com.pagepatch.editor.EditToolbar
import com.pagepatch.editor.EditTopBar
import com.pagepatch.editor.EditorSheet
import com.pagepatch.editor.CellBar
import com.pagepatch.editor.TableOverlay
import com.pagepatch.editor.EditorState
import com.pagepatch.editor.editGestures
import com.pagepatch.editor.expandedWindow
import android.content.Context
import android.content.ContextWrapper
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
import androidx.compose.ui.graphics.asImageBitmap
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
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
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.pagepatch.ui.res.*
import com.pagepatch.core.viewer.OutlineItem
import com.pagepatch.core.viewer.Quad
import com.pagepatch.core.viewer.pageIndicator
import kotlinx.coroutines.delay
import kotlin.math.roundToInt


@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewerScreen(
    state: ViewerState,
    onClose: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onCopy: (String) -> Unit,
    unsaved: Boolean = false,
    onSave: () -> Unit = {},
    onShare: () -> Unit = {},
    /** The page on screen as a picture to the share sheet. */
    onSharePage: () -> Unit = {},
    /** The system print dialog for the document as Save would write it (Ctrl+P). */
    onPrint: () -> Unit = {},
    /** Opens edit mode; null where the document can't be edited. */
    onEdit: (() -> Unit)? = null,
    /** Edit mode: the app state with the ops, the editor, the installed fonts, and the way back to viewing. */
    edit: EditMode? = null,
    /** Save, Share or Print is running: the others are off until it ends. */
    writing: Boolean = false,
    /** The file a save has just written, said once in a snackbar. */
    savedName: String? = null,
    onSavedShown: () -> Unit = {},
) {
    val focus = remember { FocusRequester() }
    val snackbar = remember { SnackbarHostState() }
    // Two columns are for wide windows: a window made narrower goes back to one.
    val wide = com.pagepatch.editor.expandedWindow
    LaunchedEffect(wide) { if (!wide) state.showTwoPages(false) }
    // Reading a page takes longer than the screen timeout.
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val savedText = savedName?.let { stringResource(Res.string.saved_as, it) }
    LaunchedEffect(savedText) {
        if (savedText != null) {
            snackbar.showSnackbar(savedText)
            onSavedShown()
        }
    }
    val messageText = state.message?.let { stringResource(it) }
    LaunchedEffect(messageText) {
        if (messageText != null) {
            snackbar.showSnackbar(messageText)
            state.dismissMessage()
        }
    }
    // The keys stay with the screen: when a focused field goes away (an applied draft), the focus comes back here.
    var focused by remember { mutableStateOf(true) }
    LaunchedEffect(focused) { if (!focused) focus.requestFocus() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    ImmersiveBars(state)
    var barsHeight by remember { mutableStateOf(0) }

    Box(
        Modifier
            .fillMaxSize()
            .background(if (state.night) Color(0xFF202020) else Color(0xFFE0E0E0))
            .onFocusChanged { focused = it.hasFocus }
            .focusRequester(focus)
            .focusable()
            .semantics { contentDescription = state.document.name }
            .onPreviewKeyEvent { e ->
                e.type == KeyEventType.KeyDown &&
                    (
                        edit?.editor?.press(e.key, e.isCtrlPressed, e.isShiftPressed, state, e.utf16CodePoint) == true ||
                            (edit?.editor?.typing != true || e.isCtrlPressed) && handleKey(state, e.key, e.isCtrlPressed, e.isShiftPressed, onCopy, onPrint)
                        )
            },
    ) {
        val expanded = expandedWindow
        var bottomHeight by remember { mutableStateOf(0) }
        val density = androidx.compose.ui.platform.LocalDensity.current
        // In edit mode the bars stay, so the pages sit between them instead of under them.
        val pagesPadding = if (edit == null) Modifier else with(density) { Modifier.padding(top = barsHeight.toDp(), bottom = bottomHeight.toDp()) }
        Row(Modifier.fillMaxSize().then(pagesPadding)) {
            if (wideWindow && state.panel != Panel.NONE) SidePanel(state, Modifier.width(320.dp).fillMaxHeight())
            Box(Modifier.weight(1f).fillMaxHeight()) {
                Pages(state, edit?.editor)
                if (edit != null) {
                    EditOverlay(edit.app, edit.editor, state)
                    com.pagepatch.editor.FieldsOverlay(edit.app, edit.editor, state)
                    com.pagepatch.editor.FieldBadges(edit.app, state)
                    com.pagepatch.editor.SignaturesOverlay(edit.app, edit.editor, state)
                    TableOverlay(edit.app, edit.editor, state)
                } else {
                    SelectionHandles(state)
                }
                // The handle's track starts below the bars, which would otherwise cover it at the top.
                ScrollHandle(state, if (state.showBars && edit == null) barsHeight else 0, Modifier.align(Alignment.CenterEnd))
            }
            if (edit != null && expanded) EditorSheet(edit.app, edit.editor, state, edit.fonts, edit.typeface, Modifier.fillMaxHeight())
        }
        Column(Modifier.fillMaxWidth().align(Alignment.TopCenter).onSizeChanged { barsHeight = it.height }) {
            if (edit != null) {
                EditTopBar(edit.app, state, edit.onDone)
                if (expanded) EditToolbar(edit.editor)
            } else {
                if (state.showBars) ViewerTopBar(state, onClose, unsaved, writing, onSave, onShare, onPrint, onEdit, onSharePage)
                if (state.findOpen) FindBar(state)
            }
        }
        if (edit != null) {
            Column(Modifier.fillMaxWidth().align(Alignment.BottomCenter)) {
                // Sheets and the text field cover the pages; only the tool bar takes room from them.
                val fieldOpen = edit.editor.formField()?.let { it.type != com.pagepatch.core.forms.FieldType.CHECKBOX && it.type != com.pagepatch.core.forms.FieldType.RADIO } == true
                if (!expanded && edit.editor.draft == null && edit.editor.tables.editing == null && !fieldOpen) EditorSheet(edit.app, edit.editor, state, edit.fonts, edit.typeface)
                when {
                    fieldOpen && !expanded -> com.pagepatch.editor.FieldBar(edit.app, edit.editor)
                    edit.editor.draft != null && !expanded -> DraftBar(edit.editor, state)
                    edit.editor.tables.editing != null && !expanded -> CellBar(edit.app, edit.editor.tables)
                    !expanded -> EditToolbar(edit.editor, Modifier.onSizeChanged { bottomHeight = it.height }.windowInsetsPadding(WindowInsets.navigationBars))
                }
            }
            if (expanded && edit.editor.draft != null) Box(Modifier.align(Alignment.BottomCenter).widthIn(max = 720.dp)) { DraftBar(edit.editor, state) }
            if (expanded) Box(Modifier.align(Alignment.BottomCenter).widthIn(max = 720.dp)) { com.pagepatch.editor.FieldBar(edit.app, edit.editor) }
            if (expanded && edit.editor.tables.editing != null) Box(Modifier.align(Alignment.BottomCenter).widthIn(max = 720.dp)) { CellBar(edit.app, edit.editor.tables) }
            val msg = edit.editor.message?.let { stringResource(it) }
            LaunchedEffect(msg) {
                if (msg != null) {
                    snackbar.showSnackbar(msg)
                    edit.editor.message = null
                }
            }
        }
        if (state.selection != null && edit == null) SelectionBar(state, onCopy, Modifier.align(Alignment.BottomCenter))
        if (!wideWindow && state.panel != Panel.NONE) SidePanel(state, Modifier.fillMaxSize())
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.navigationBars))
    }
    ViewerDialogs(state, onCopy, onOpenUrl)
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/**
 * Immersive reading: the system bars follow the app bars. With the default behaviour an edge swipe shows the
 * system bars for good (a transient swipe would leave the insets unchanged, so the app could not tell), and the
 * app bars then come back with them and hide again after BARS_AUTO_HIDE_MS.
 */
@Composable
private fun ImmersiveBars(state: ViewerState) {
    val show = state.showBars
    val view = LocalView.current
    val density = LocalDensity.current
    val insets = WindowInsets.systemBars
    val dir = LocalLayoutDirection.current
    val visible = insets.getTop(density) > 0 || insets.getBottom(density) > 0 || insets.getLeft(density, dir) > 0 || insets.getRight(density, dir) > 0
    LaunchedEffect(visible) { if (visible && !state.showBars) state.systemBarsRevealed() }
    LaunchedEffect(state.barsRevealed) {
        if (state.barsRevealed) {
            delay(BARS_AUTO_HIDE_MS)
            state.autoHideBars()
        }
    }
    val window = view.context.activity()?.window ?: return
    val controller = remember(window, view) { WindowCompat.getInsetsController(window, view) }
    LaunchedEffect(show) {
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        if (show) controller.show(WindowInsetsCompat.Type.systemBars()) else controller.hide(WindowInsetsCompat.Type.systemBars())
    }
    DisposableEffect(controller) { onDispose { controller.show(WindowInsetsCompat.Type.systemBars()) } }
}

const val BARS_AUTO_HIDE_MS = 3000L

/** What the viewer needs for edit mode. */
class EditMode(val app: AppState, val editor: EditorState, val fonts: List<FontFace>, val typeface: (FontFace) -> Typeface?, val onDone: () -> Unit)

