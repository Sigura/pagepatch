package com.pagepatch.desktop

import androidx.compose.runtime.Composable
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.MenuBar
import com.pagepatch.AppState
import com.pagepatch.Screen
import com.pagepatch.Source
import com.pagepatch.core.json.Json
import com.pagepatch.document.Mode
import com.pagepatch.logWarning
import com.pagepatch.ui.res.*
import org.jetbrains.compose.resources.stringResource
import java.io.File
import java.io.IOException

/** The window's title: the open file, with a dot while it has unsaved changes, or the screen's name. */
fun windowTitle(app: AppState, appName: String, mergeTitle: String): String = when (app.screen) {
    is Screen.Viewer -> app.documentName?.let { (if (app.unsaved) "● " else "") + "$it — $appName" } ?: appName
    is Screen.Merge -> "$mergeTitle — $appName"
    else -> appName
}

/** The window's size and place when it was last closed; x and y are null when it was never moved. */
data class WindowPrefs(val width: Int, val height: Int, val x: Int?, val y: Int?, val maximized: Boolean)

/** `<dir>/window.json`; null when there is none or it can't be read. */
fun loadWindowPrefs(dir: File): WindowPrefs? {
    val f = File(dir, "window.json")
    if (!f.isFile) return null
    return try {
        val o = Json.parse(f.readText()).obj
        WindowPrefs(o.getValue("width").num.toInt(), o.getValue("height").num.toInt(), o["x"]?.num?.toInt(), o["y"]?.num?.toInt(), o["maximized"]?.bool == true)
            .takeIf { it.width > 0 && it.height > 0 }
    } catch (e: IOException) {
        logWarning("Can't read $f", e)
        null
    } catch (e: IllegalArgumentException) {
        logWarning("Can't read $f", e)
        null
    } catch (e: NoSuchElementException) {
        logWarning("Can't read $f", e)
        null
    } catch (e: ClassCastException) {
        logWarning("Can't read $f", e)
        null
    }
}

fun saveWindowPrefs(dir: File, p: WindowPrefs) {
    val json = Json.obj(
        "width" to Json.Num(p.width.toDouble()), "height" to Json.Num(p.height.toDouble()),
        "x" to p.x?.let { Json.Num(it.toDouble()) }, "y" to p.y?.let { Json.Num(it.toDouble()) }, "maximized" to Json.Bool(p.maximized),
    )
    try {
        dir.mkdirs()
        val tmp = File.createTempFile("window", ".tmp", dir)
        tmp.writeText(json.stringify())
        if (!tmp.renameTo(File(dir, "window.json"))) throw IOException("Could not write window.json in $dir")
    } catch (e: IOException) {
        logWarning("Can't keep the window's size", e)
    }
}

/**
 * The saved place if the window's title bar would be on one of the [screens] (x, y, width, height): a screen taken
 * away since leaves the window to the desktop to place.
 */
fun placeOnScreens(p: WindowPrefs, screens: List<IntArray>): WindowPrefs {
    val x = p.x ?: return p
    val y = p.y ?: return p
    val visible = screens.any { (sx, sy, sw, sh) -> x + 100 > sx && x < sx + sw - 100 && y >= sy && y < sy + sh - 40 }
    return if (visible) p else p.copy(x = null, y = null)
}

/** Entries of File > Open recent. */
private const val RECENT_IN_MENU = 10

/** What the menus do beyond the app's own actions. */
class MenuActions(
    val open: () -> Unit,
    val merge: () -> Unit,
    val licences: () -> Unit,
    val quit: () -> Unit,
)

/**
 * The window's menu bar: File, Edit, View and Help. Items act on the shared [AppState] as the screens' buttons do,
 * and are greyed out where those buttons aren't offered. Only Open, Save, Close and Quit have shortcuts here: the
 * screens handle their own keys (Ctrl+Z, Ctrl+F, Ctrl+plus, and Ctrl+S with or without Shift in edit mode), and a
 * menu shortcut for those would act a second time. A second Save does nothing while the first is writing.
 */
@Composable
fun FrameWindowScope.DesktopMenuBar(app: AppState, actions: MenuActions) {
    val viewer = app.screen as? Screen.Viewer
    val v = viewer?.state
    val editing = viewer?.mode == Mode.EDIT
    val merge = (app.screen as? Screen.Merge)?.state
    val recent = app.recentFiles.filter { it.available }.take(RECENT_IN_MENU)
    MenuBar {
        Menu(stringResource(Res.string.menu_file), mnemonic = 'F') {
            Item(stringResource(Res.string.menu_open), onClick = actions.open, shortcut = KeyShortcut(Key.O, ctrl = true))
            Menu(stringResource(Res.string.menu_open_recent), enabled = recent.isNotEmpty()) {
                for (r in recent) Item(r.name, onClick = { app.open(Source(r.uri, r.name)) })
            }
            Item(stringResource(Res.string.menu_merge), onClick = actions.merge)
            Separator()
            if (merge != null) {
                // Merge & Pages saves through its exports, as its own Save button and menu do.
                val (all, selected, files, _) = merge.exports(1)
                val ready = merge.hasPages && !merge.busy
                Item(stringResource(Res.string.save), onClick = { app.startExport(all) }, enabled = ready, shortcut = KeyShortcut(Key.S, ctrl = true))
                Item(stringResource(Res.string.merge_export_selected, merge.selected.size), onClick = { app.startExport(selected) }, enabled = ready && merge.pages.any { !it.blank && it.key in merge.selected })
                Item(stringResource(Res.string.merge_export_files), onClick = { app.startExport(files) }, enabled = ready)
            } else {
                Item(stringResource(Res.string.save), onClick = app::save, enabled = viewer != null && app.unsaved && !app.writing, shortcut = KeyShortcut(Key.S, ctrl = true))
                Item(stringResource(Res.string.menu_save_as), onClick = app::saveAsNew, enabled = viewer != null && !app.writing)
                Item(stringResource(Res.string.save_page), onClick = app::savePage, enabled = viewer != null && app.canSavePage && !app.writing)
            }
            Item(stringResource(Res.string.menu_print), onClick = app::print, enabled = viewer != null && app.canPrint && v?.viewOnly != true && !app.writing)
            Separator()
            Item(stringResource(Res.string.close), onClick = app::closeViewer, enabled = viewer != null, shortcut = KeyShortcut(Key.W, ctrl = true))
            Item(stringResource(Res.string.menu_quit), onClick = actions.quit, shortcut = KeyShortcut(Key.Q, ctrl = true))
        }
        Menu(stringResource(Res.string.edit), mnemonic = 'E') {
            Item(stringResource(Res.string.undo), onClick = { if (merge != null) merge.undo() else app.undo() }, enabled = merge?.canUndo ?: (editing && app.history.canUndo))
            Item(stringResource(Res.string.redo), onClick = app::redo, enabled = editing && app.history.canRedo)
            Separator()
            Item(stringResource(Res.string.find), onClick = { v?.openFind() }, enabled = v != null && !editing)
        }
        Menu(stringResource(Res.string.menu_view), mnemonic = 'V') {
            Item(stringResource(Res.string.menu_zoom_in), onClick = { v?.let { it.setZoom(it.zoom * 1.25) } }, enabled = v != null)
            Item(stringResource(Res.string.menu_zoom_out), onClick = { v?.let { it.setZoom(it.zoom / 1.25) } }, enabled = v != null)
            Item(stringResource(Res.string.menu_zoom_actual), onClick = { v?.setZoom(1.0) }, enabled = v != null)
            Separator()
            Item(stringResource(Res.string.night_reading), onClick = { v?.toggleNight() }, enabled = v != null)
        }
        Menu(stringResource(Res.string.menu_help), mnemonic = 'H') {
            Item(stringResource(Res.string.about_licences), onClick = actions.licences)
        }
    }
}
