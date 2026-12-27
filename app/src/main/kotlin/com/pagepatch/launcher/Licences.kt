package com.pagepatch.launcher

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.pagepatch.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A licence the app ships under: a bundled font family (its OFL text from the assets), or code it ports or links. */
private class Notice(val name: String, val detail: String, val read: (Context) -> String)

/** The bundled font families, as their asset folders list them, then the code. Reads the assets: call off the main thread. */
private fun notices(context: Context): List<Notice> {
    val assets = context.assets
    // As in AppFonts: a device lists the top-level folders, Robolectric every path.
    val dirs = assets.list("").orEmpty().map { it.substringBefore('/') }.distinct()
    val fonts = dirs.filter { "LICENSE_FONT" in assets.list(it).orEmpty() }.sorted().map { dir ->
        // The family as the font names itself ("IBM Plex Sans"), which the folder name can't spell.
        val file = assets.list(dir).orEmpty().sorted().first { it.endsWith(".ttf") }
        val family = com.pagepatch.core.fonts.describeFile(assets.open("$dir/$file").use { it.readBytes() }, file, "bundled").first().family
        Notice(family, context.getString(R.string.licence_ofl)) { c ->
            c.assets.open("$dir/LICENSE_FONT").bufferedReader().use { it.readText() }
        }
    }
    fun raw(id: Int): (Context) -> String = { c -> c.resources.openRawResource(id).bufferedReader().use { it.readText() } }
    return fonts + listOf(
        Notice("pdf-lib 1.17.1", context.getString(R.string.licence_pdf_lib), raw(R.raw.licence_pdf_lib)),
        Notice("@pdf-lib/standard-fonts 1.0.0", context.getString(R.string.licence_standard_fonts), raw(R.raw.licence_pdf_lib_standard_fonts)),
        Notice("fontkit 2.0.4", context.getString(R.string.licence_fontkit), raw(R.raw.licence_fontkit)),
        Notice("PDF.js 5.4.624, Mozilla Foundation", context.getString(R.string.licence_pdfjs), raw(R.raw.licence_apache_2_0)),
        Notice("AndroidX, Jetpack Compose, Kotlin, kotlinx.coroutines", context.getString(R.string.licence_androidx), raw(R.raw.licence_apache_2_0)),
    )
}

/** The licence screen: one row per notice, a tap shows its text. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LicencesDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val list by produceState<List<Notice>?>(null) { value = withContext(Dispatchers.IO) { notices(context) } }
    var open by remember { mutableStateOf<Notice?>(null) }
    val text by produceState<String?>(null, open) { value = open?.let { n -> withContext(Dispatchers.IO) { n.read(context) } } }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().testTag("licences-screen")) {
            Column {
                TopAppBar(
                    title = { Text(open?.name ?: stringResource(R.string.about_licences)) },
                    navigationIcon = {
                        TextButton(onClick = { if (open != null) open = null else onClose() }, modifier = Modifier.testTag("licences-back")) { Text(stringResource(R.string.back)) }
                    },
                )
                val shown = open
                if (shown != null) {
                    Text(
                        text.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp).testTag("licence-text"),
                    )
                } else {
                    LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxWidth().testTag("licences-list")) {
                        item(key = "version") {
                            val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
                            Text(stringResource(R.string.about_version, version), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp, 12.dp).testTag("about-version"))
                        }
                        items(list.orEmpty(), key = { it.name }) { n ->
                            Column(Modifier.fillMaxWidth().clickable { open = n }.padding(16.dp, 12.dp).testTag("licence:${n.name}")) {
                                Text(n.name, style = MaterialTheme.typography.titleSmall)
                                Text(n.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}
