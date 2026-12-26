package com.pagepatch.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.analyzeDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

private sealed interface Summary {
    data object Loading : Summary
    class Ready(val pageCount: Int, val boxes: List<String>) : Summary
    class Failed(val message: String) : Summary
}

private fun summarize(path: String, checkCancel: () -> Unit): Summary = try {
    val doc = loadPdf(File(path).readBytes()).doc
    val pages = analyzeDocument(doc, checkCancel = checkCancel)
    println("pagepatch: $path has ${pages.size} pages")
    Summary.Ready(pages.size, pages.firstOrNull()?.model?.textBoxes?.map { it.text }.orEmpty())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    println("pagepatch: could not open $path: $e")
    Summary.Failed("${e::class.simpleName}: ${e.message}")
}

@Composable
private fun Content(path: String?) {
    var summary by remember { mutableStateOf<Summary>(Summary.Loading) }
    if (path != null) LaunchedEffect(path) { summary = withContext(Dispatchers.Default) { summarize(path) { ensureActive() } } }
    Column(Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState())) {
        when {
            path == null -> Text("Open a PDF: pagepatch FILE")
            else -> when (val s = summary) {
                Summary.Loading -> Text("Reading $path…")
                is Summary.Failed -> Text("Could not open $path\n${s.message}")
                is Summary.Ready -> {
                    Text("$path: ${s.pageCount} pages", style = MaterialTheme.typography.titleMedium)
                    Text("Text boxes on page 1: ${s.boxes.size}", Modifier.padding(top = 8.dp, bottom = 8.dp))
                    for (box in s.boxes) Text(box, Modifier.padding(bottom = 4.dp))
                }
            }
        }
    }
}

fun main(args: Array<String>) {
    val path = args.firstOrNull()
    if (path != null) println("pagepatch: opening $path")
    application {
        Window(onCloseRequest = ::exitApplication, title = "PagePatch") {
            MaterialTheme { Surface { Content(path) } }
        }
    }
}
