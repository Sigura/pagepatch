package com.pagepatch.launcher

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.produceState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import org.jetbrains.compose.resources.pluralStringResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.Surface
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.pagepatch.ui.res.*
import com.pagepatch.document.WorkspaceState
import com.pagepatch.recent.RecentFile
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LauncherScreen(
    recent: List<RecentFile>,
    onOpenPicker: () -> Unit,
    onOpenRecent: (RecentFile) -> Unit,
    onRemove: (RecentFile) -> Unit,
    thumbnail: (RecentFile) -> File? = { null },
    recoverable: List<WorkspaceState> = emptyList(),
    onRestore: (WorkspaceState) -> Unit = {},
    onDiscard: (WorkspaceState) -> Unit = {},
    /** Merge & Pages; null leaves the button out. */
    onMerge: (() -> Unit)? = {},
    onClearRecent: () -> Unit = {},
    /** The licence screen, with its way back; null leaves the menu item out. */
    licencesDialog: (@Composable (onClose: () -> Unit) -> Unit)? = null,
) {
    var licences by remember { mutableStateOf(false) }
    if (licences && licencesDialog != null) licencesDialog { licences = false }
    var clearing by remember { mutableStateOf(false) }
    if (clearing) {
        AlertDialog(
            onDismissRequest = { clearing = false },
            modifier = Modifier.testTag("clear-recent-dialog"),
            text = { Text(stringResource(Res.string.clear_recent_question)) },
            confirmButton = { TextButton(onClick = { clearing = false; onClearRecent() }, modifier = Modifier.testTag("clear-recent-confirm")) { Text(stringResource(Res.string.clear_recent)) } },
            dismissButton = { TextButton(onClick = { clearing = false }) { Text(stringResource(Res.string.cancel)) } },
        )
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.app_name)) },
                actions = {
                    if (onMerge != null) TextButton(onClick = onMerge, modifier = Modifier.testTag("merge-pdfs")) { Text(stringResource(Res.string.merge_title)) }
                    var menu by remember { mutableStateOf(false) }
                    Box {
                        IconButton(onClick = { menu = true }, modifier = Modifier.testTag("launcher-more")) {
                            Icon(Icons.Default.MoreVert, stringResource(Res.string.more))
                        }
                        androidx.compose.material3.DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            if (recent.isNotEmpty()) androidx.compose.material3.DropdownMenuItem(
                                text = { Text(stringResource(Res.string.clear_recent)) },
                                onClick = { menu = false; clearing = true },
                                modifier = Modifier.testTag("clear-recent"),
                            )
                            if (licencesDialog != null) androidx.compose.material3.DropdownMenuItem(
                                text = { Text(stringResource(Res.string.about_licences)) },
                                onClick = { menu = false; licences = true },
                                modifier = Modifier.testTag("licences"),
                            )
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = onOpenPicker, modifier = Modifier.testTag("open-pdf")) { Text(stringResource(Res.string.open_pdf)) }
        },
    ) { padding ->
        if (recent.isEmpty() && recoverable.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text(stringResource(Res.string.no_recent_files), modifier = Modifier.testTag("no-recent"))
            }
            return@Scaffold
        }
        // On wide windows the list keeps a readable width instead of stretching.
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxWidth().testTag("recent-list")) {
                if (recoverable.isNotEmpty()) {
                    item { SectionTitle(stringResource(Res.string.unsaved_section)) }
                    items(recoverable, key = { "ws:" + it.id }) { ws -> RecoverRow(ws, onRestore, onDiscard) }
                    if (recent.isNotEmpty()) item { SectionTitle(stringResource(Res.string.recent_section)) }
                }
                items(recent, key = { it.uri }) { entry -> RecentRow(entry, thumbnail, onOpenRecent, onRemove) }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(16.dp, 16.dp, 16.dp, 4.dp))
}

/** A document whose edits were not saved when the app was closed: restore it or throw the edits away. */
@Composable
private fun RecoverRow(ws: WorkspaceState, onRestore: (WorkspaceState) -> Unit, onDiscard: (WorkspaceState) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onRestore(ws) }.padding(16.dp, 8.dp).testTag("recover:${ws.name}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(ws.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                pluralStringResource(Res.plurals.unsaved_changes, ws.ops.size, ws.ops.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = { onDiscard(ws) }) { Text(stringResource(Res.string.discard)) }
        TextButton(onClick = { onRestore(ws) }) { Text(stringResource(Res.string.restore)) }
    }
}

/** Page 1 of the file, top-aligned on white, with the page count on it, as Media Viewer's PDF tiles. */
@Composable
private fun Thumbnail(entry: RecentFile, thumbnail: (RecentFile) -> File?) {
    val image by produceState<ImageBitmap?>(null, entry.uri, entry.openedAt) {
        value = withContext(Dispatchers.IO) { thumbnail(entry)?.let { com.pagepatch.decodeImageFile(it.path) } }
    }
    Box(
        Modifier.padding(end = 16.dp).size(48.dp, 64.dp).clip(RoundedCornerShape(4.dp)).background(Color.White)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp)),
    ) {
        image?.let { Image(it, null, Modifier.fillMaxWidth().testTag("thumb:${entry.name}"), contentScale = ContentScale.FillWidth, alignment = Alignment.TopCenter) }
        if (entry.pages > 0) {
            Text(
                stringResource(Res.string.page_count_badge, entry.pages),
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier.align(Alignment.BottomEnd).background(Color(0x99000000), RoundedCornerShape(topStart = 4.dp)).padding(3.dp, 1.dp),
            )
        }
    }
}

@Composable
private fun RecentRow(entry: RecentFile, thumbnail: (RecentFile) -> File?, onOpen: (RecentFile) -> Unit, onRemove: (RecentFile) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = entry.available) { onOpen(entry) }
            .padding(16.dp, 12.dp)
            .testTag("recent:${entry.name}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Thumbnail(entry, thumbnail)
        Column(Modifier.weight(1f)) {
            val color = if (entry.available) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
            Text(entry.name, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val opened = remember(entry.openedAt) { java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(entry.openedAt)) }
            Text(
                if (entry.available) stringResource(Res.string.recent_page_opened, entry.lastPage + 1, opened) else stringResource(Res.string.recent_unavailable),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = { onRemove(entry) }, modifier = Modifier.testTag("remove:${entry.name}")) {
            Icon(Icons.Default.Close, stringResource(Res.string.remove_from_list))
        }
    }
}

@Composable
fun OpeningScreen(name: String, progress: Float?, onCancel: () -> Unit) {
    Column(Modifier.fillMaxSize().testTag("opening"), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        if (progress != null) CircularProgressIndicator(progress = { progress }) else CircularProgressIndicator()
        Text(stringResource(Res.string.opening, name), Modifier.padding(16.dp))
        TextButton(onClick = onCancel) { Text(stringResource(Res.string.cancel)) }
    }
}

@Composable
fun PasswordDialog(name: String, wrong: Boolean, onSubmit: (String) -> Unit, onCancel: () -> Unit) {
    var password by remember { mutableStateOf("") }
    var shown by remember { mutableStateOf(false) }
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    AlertDialog(
        onDismissRequest = onCancel,
        modifier = Modifier.testTag("password-dialog"),
        title = { Text(stringResource(Res.string.password_title)) },
        text = {
            Column {
                Text(stringResource(Res.string.password_text, name))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    placeholder = { Text(stringResource(Res.string.password_hint)) },
                    singleLine = true,
                    isError = wrong,
                    supportingText = if (wrong) ({ Text(stringResource(Res.string.password_wrong)) }) else null,
                    visualTransformation = if (shown) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onSubmit(password) }),
                    trailingIcon = {
                        IconButton(onClick = { shown = !shown }, modifier = Modifier.testTag("password-show")) {
                            Icon(
                                org.jetbrains.compose.resources.painterResource(if (shown) Res.drawable.ic_visibility_off else Res.drawable.ic_visibility),
                                stringResource(if (shown) Res.string.password_hide else Res.string.password_show),
                            )
                        }
                    },
                    modifier = Modifier.padding(top = 8.dp).focusRequester(focus).testTag("password-field"),
                )
                // Here, not beside `remember`: the dialog's content composes in its own window, after the caller's effects run.
                androidx.compose.runtime.LaunchedEffect(Unit) { focus.requestFocus() }
            }
        },
        confirmButton = { TextButton(onClick = { onSubmit(password) }) { Text(stringResource(Res.string.open)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(Res.string.cancel)) } },
    )
}

@Composable
fun DamagedScreen(name: String, reason: String, onBack: () -> Unit, onRetry: (() -> Unit)? = null) {
    Column(
        Modifier.fillMaxSize().padding(24.dp).testTag("damaged"),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (onRetry != null) {
            // A file that crashed the renderer: it isn't shown again unless asked.
            Text(stringResource(Res.string.crashed_title), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(Res.string.crashed_text, name), Modifier.padding(top = 8.dp))
            Row(Modifier.padding(top = 24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = onRetry, modifier = Modifier.testTag("crashed-retry")) { Text(stringResource(Res.string.crashed_retry)) }
                Button(onClick = onBack) { Text(stringResource(Res.string.back)) }
            }
            return@Column
        }
        Text(stringResource(Res.string.damaged_title), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(Res.string.damaged_text, name), Modifier.padding(top = 8.dp))
        Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        Button(onClick = onBack, modifier = Modifier.padding(top = 24.dp)) { Text(stringResource(Res.string.back)) }
    }
}
