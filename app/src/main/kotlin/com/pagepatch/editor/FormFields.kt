package com.pagepatch.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import com.pagepatch.core.forms.FieldFallback
import kotlin.math.roundToInt
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.pagepatch.AppState
import com.pagepatch.ui.res.*
import com.pagepatch.core.forms.FieldType
import com.pagepatch.core.json.Json
import com.pagepatch.viewer.ViewerState

private val FieldAccent = Color(0xFF1E88E5)
private val RequiredMark = Color(0xFFE53935)
private val ReadOnlyMark = Color(0xFF9E9E9E)

/**
 * Outlines of the form's widgets on the visible pages: fillable fields in blue, required ones in red, read-only
 * ones dashed grey, the focused field thicker. The fields' own appearance is the page's rendering.
 */
@Composable
fun FieldsOverlay(app: AppState, editor: EditorState, state: ViewerState) {
    if (app.fields.isEmpty()) return
    val visible = state.layout.visiblePages(state.scrollY).toSet()
    Canvas(Modifier.fillMaxSize().testTag("fields-overlay")) {
        for (f in app.fields) for (w in f.widgets) {
            if (w.pageIndex !in visible) continue
            val a = state.toViewport(w.pageIndex, w.rect[0], w.rect[1])
            val b = state.toViewport(w.pageIndex, w.rect[2], w.rect[3])
            val r = androidx.compose.ui.geometry.Rect(minOf(a[0], b[0]).toFloat(), minOf(a[1], b[1]).toFloat(), maxOf(a[0], b[0]).toFloat(), maxOf(a[1], b[1]).toFloat())
            val focused = f.name == editor.field
            when {
                f.readOnly -> drawRect(ReadOnlyMark, r.topLeft, r.size, style = Stroke(1.5f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f))))
                focused -> {
                    drawRect(FieldAccent.copy(alpha = 0.10f), r.topLeft, r.size)
                    drawRect(FieldAccent, r.topLeft, r.size, style = Stroke(3f))
                }
                f.required -> drawRect(RequiredMark, r.topLeft, r.size, style = Stroke(1.5f))
                else -> drawRect(FieldAccent.copy(alpha = 0.6f), r.topLeft, r.size, style = Stroke(1f))
            }
        }
    }
}

/** Badges of filled fields drawn with a fallback font: tap for the font that lacked a char and the one used. */
@Composable
fun FieldBadges(app: AppState, state: ViewerState) {
    if (app.fieldFallbacks.isEmpty()) return
    var open by remember { mutableStateOf<FieldFallback?>(null) }
    val visible = state.layout.visiblePages(state.scrollY).toSet()
    for (fb in app.fieldFallbacks) {
        val w = app.fields.firstOrNull { it.name == fb.name }?.widgets?.firstOrNull { it.pageIndex in visible } ?: continue
        val p = state.toViewport(w.pageIndex, w.rect[2], w.rect[3])
        Box(
            Modifier.offset { IntOffset(p[0].roundToInt() - 4, (p[1] - 20.dp.toPx()).roundToInt()) }
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp).clickable { open = fb }.testTag("field-badge:${fb.name}"),
            contentAlignment = Alignment.TopStart,
        ) {
            Text(
                stringResource(Res.string.field_fallback), color = Color.White, fontSize = 10.sp,
                modifier = Modifier.background(if (fb.substitute == null) RequiredMark else Color(0xFF43A047), RoundedCornerShape(4.dp)).padding(4.dp, 1.dp),
            )
        }
    }
    open?.let { fb ->
        AlertDialog(
            onDismissRequest = { open = null },
            modifier = Modifier.testTag("field-badge-dialog"),
            title = { Text(fb.name) },
            text = {
                Column {
                    Text(stringResource(Res.string.field_missing, fb.font, fb.missing))
                    Text(fb.substitute?.let { stringResource(Res.string.field_drawn_with, it) } ?: stringResource(Res.string.field_left_out))
                }
            },
            confirmButton = { TextButton(onClick = { open = null }) { Text(stringResource(Res.string.ok)) } },
        )
    }
}

/** The input of the focused text, combo or list field: a text field, the options, Done and Cancel. */
@Composable
fun FieldBar(app: AppState, editor: EditorState, modifier: Modifier = Modifier) {
    val f = editor.formField() ?: return
    if (f.type == FieldType.CHECKBOX || f.type == FieldType.RADIO) return
    val focus = remember { FocusRequester() }
    val typed = f.type == FieldType.TEXT || f.editableChoice
    LaunchedEffect(f.name) { if (typed) focus.requestFocus() }
    fun done() {
        editor.commitField(Json.Str(editor.fieldText))
        editor.closeField()
    }
    Surface(modifier.fillMaxWidth().imePadding(), tonalElevation = 6.dp, shadowElevation = 6.dp) {
        Column(Modifier.padding(8.dp).testTag("field-bar")) {
            Text(
                f.name + if (f.required) " · " + stringResource(Res.string.field_required) else "",
                style = MaterialTheme.typography.labelLarge,
                color = if (f.required) RequiredMark else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
            )
            if (typed) {
                OutlinedTextField(
                    value = editor.fieldText,
                    onValueChange = { editor.fieldText = if (f.maxLength > 0) it.take(f.maxLength) else it },
                    singleLine = !f.multiline,
                    keyboardOptions = KeyboardOptions(imeAction = if (f.multiline) ImeAction.Default else ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { done() }),
                    supportingText = if (f.maxLength > 0) ({ Text("${editor.fieldText.length} / ${f.maxLength}") }) else null,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp).focusRequester(focus).typing(editor).testTag("field-input"),
                )
            }
            if (f.type == FieldType.COMBO || f.type == FieldType.LIST) {
                val chosen = if (f.type == FieldType.LIST) f.values else listOf(editor.fieldText)
                LazyColumn(Modifier.heightIn(max = 200.dp)) {
                    // No key: a PDF may give two options the same export value, and duplicate keys crash a LazyColumn.
                    items(f.items) { item ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                                editor.fieldText = item.exportValue
                                editor.commitField(Json.Str(item.exportValue))
                                editor.closeField()
                            }.testTag("field-option:${item.exportValue}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = item.exportValue in chosen, onClick = null)
                            Text(item.displayValue, Modifier.padding(start = 8.dp))
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = editor::closeField, modifier = Modifier.heightIn(min = 48.dp).testTag("field-cancel")) { Text(stringResource(Res.string.cancel)) }
                if (typed) TextButton(onClick = ::done, modifier = Modifier.heightIn(min = 48.dp).testTag("field-done")) { Text(stringResource(Res.string.done)) }
            }
        }
    }
}
