package com.pagepatch.launcher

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
import androidx.compose.ui.platform.testTag
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import com.pagepatch.core.fonts.describeFile
import com.pagepatch.fonts.FontLibrary
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.pagepatch.ui.res.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A licence the app ships under: a bundled font family, or code it ports or links. */
class Notice(val name: String, val detail: StringResource, val read: suspend () -> String)

/** A licence text in the shared resources' files/. */
fun resourceText(file: String): suspend () -> String = { Res.readBytes("files/$file").decodeToString() }

/**
 * The bundled font families (named as each font names itself, "IBM Plex Sans", which the folder can't spell),
 * the code both apps port, then `platform`'s own. Reads the fonts: call off the main thread.
 */
suspend fun notices(fonts: FontLibrary, platform: List<Notice>): List<Notice> {
    val families = fonts.bundled().groupBy { it.family }.toSortedMap().mapNotNull { (_, files) ->
        val first = files.firstOrNull { it.name.endsWith(".ttf", ignoreCase = true) } ?: return@mapNotNull null
        val family = describeFile(first.read(), first.name, "bundled").first().family
        Notice(family, Res.string.licence_ofl) { first.license().orEmpty() }
    }
    return families + listOf(
        Notice("pdf-lib 1.17.1", Res.string.licence_pdf_lib, resourceText("licence_pdf_lib.txt")),
        Notice("@pdf-lib/standard-fonts 1.0.0", Res.string.licence_standard_fonts, resourceText("licence_pdf_lib_standard_fonts.txt")),
        Notice("fontkit 2.0.4", Res.string.licence_fontkit, resourceText("licence_fontkit.txt")),
        Notice("PDF.js 5.4.624, Mozilla Foundation", Res.string.licence_pdfjs, resourceText("licence_apache_2_0.txt")),
    ) + platform
}

/** The licence screen: one row per notice, a tap shows its text. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LicencesDialog(version: String, notices: suspend () -> List<Notice>, onClose: () -> Unit) {
    val list by produceState<List<Notice>?>(null) { value = withContext(Dispatchers.IO) { notices() } }
    var open by remember { mutableStateOf<Notice?>(null) }
    val text by produceState<String?>(null, open) { value = open?.let { n -> withContext(Dispatchers.IO) { n.read() } } }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().testTag("licences-screen")) {
            Column {
                TopAppBar(
                    title = { Text(open?.name ?: stringResource(Res.string.about_licences)) },
                    navigationIcon = {
                        TextButton(onClick = { if (open != null) open = null else onClose() }, modifier = Modifier.testTag("licences-back")) { Text(stringResource(Res.string.back)) }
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
                            Text(stringResource(Res.string.about_version, version), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp, 12.dp).testTag("about-version"))
                        }
                        items(list.orEmpty(), key = { it.name }) { n ->
                            Column(Modifier.fillMaxWidth().clickable { open = n }.padding(16.dp, 12.dp).testTag("licence:${n.name}")) {
                                Text(n.name, style = MaterialTheme.typography.titleSmall)
                                Text(stringResource(n.detail), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}
