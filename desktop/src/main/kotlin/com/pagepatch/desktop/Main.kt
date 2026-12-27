package com.pagepatch.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import com.pagepatch.core.loadPdf
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.render.PageDrawer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/** One thread draws: the drawer's font and glyph caches are not shared between threads. */
private val drawing = Dispatchers.Default.limitedParallelism(1)

private class OpenPdf(val doc: PdfDocument, val drawer: PageDrawer) {
    val pageCount = doc.pageCount()

    /** Width over height of a page as shown, rotated and cropped. */
    fun aspect(i: Int): Float {
        val page = doc.page(i)
        val cb = page.cropBox()
        val r = ((page.rotation().toInt() % 360) + 360) % 360
        val ratio = if (r == 90 || r == 270) cb[3] / cb[2] else cb[2] / cb[3]
        return if (ratio.isFinite() && ratio > 0) ratio.toFloat() else 1f
    }
}

private sealed interface State {
    data object Loading : State
    class Ready(val pdf: OpenPdf) : State
    class Failed(val message: String) : State
}

private fun open(path: String): State = try {
    val doc = loadPdf(File(path).readBytes()).doc
    val pdf = OpenPdf(doc, PageDrawer(doc, DesktopFonts(), JpegDecoder))
    println("pagepatch: $path has ${pdf.pageCount} pages")
    State.Ready(pdf)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    println("pagepatch: could not open $path: $e")
    State.Failed("${e::class.simpleName}: ${e.message}")
}

@Composable
private fun Page(pdf: OpenPdf, index: Int, widthPx: Int) {
    var image by remember(index, widthPx) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(index, widthPx) {
        image = withContext(drawing) {
            val d = pdf.drawer.draw(index) { ensureActive() }
            d.warnings.forEach { println("pagepatch: page ${index + 1}: $it") }
            val v = d.view
            val pageWidth = if (d.rotate == 90 || d.rotate == 270) v[3] - v[1] else v[2] - v[0]
            renderPage(d, widthPx / pageWidth).toComposeImageBitmap()
        }
    }
    Box(Modifier.fillMaxWidth().aspectRatio(pdf.aspect(index)).background(Color.White)) {
        image?.let { Image(it, contentDescription = "Page ${index + 1}", modifier = Modifier.fillMaxSize()) }
    }
}

@Composable
private fun Content(path: String?) {
    var state by remember { mutableStateOf<State>(State.Loading) }
    if (path != null) LaunchedEffect(path) { state = withContext(Dispatchers.IO) { open(path) } }
    when {
        path == null -> Text("Open a PDF: pagepatch FILE", Modifier.padding(16.dp))
        else -> when (val s = state) {
            State.Loading -> Text("Reading $path…", Modifier.padding(16.dp))
            is State.Failed -> Text("Could not open $path\n${s.message}", Modifier.padding(16.dp))
            is State.Ready -> BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xFFE0E0E0))) {
                val widthPx = with(LocalDensity.current) { (maxWidth - 32.dp).roundToPx() }.coerceAtLeast(1)
                LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item { Text("$path: ${s.pdf.pageCount} pages", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium) }
                    items(s.pdf.pageCount) { i -> Page(s.pdf, i, widthPx) }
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
