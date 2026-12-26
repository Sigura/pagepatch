package com.pagepatch.core.model

import com.pagepatch.core.Goldens
import com.pagepatch.core.json.Json
import com.pagepatch.core.pdf.PdfDocument
import org.junit.Assert.assertTrue
import org.junit.Test

/** The M1 gate: core's page models equal golden/models for every fixture, compared as parsed JSON. */
class ModelGoldenTest {
    @Test
    fun pageModelsMatchGoldens() {
        val failures = ArrayList<String>()
        for (f in Goldens.fixtures()) {
            val name = f.nameWithoutExtension
            val started = System.nanoTime()
            val pages = analyzeDocument(PdfDocument.load(f.readBytes())).map { it.model.toJson() }
            val ms = (System.nanoTime() - started) / 1_000_000
            val actual = Json.parse(Json.obj("pageCount" to Json.Num(pages.size.toDouble()), "pages" to Json.Arr(pages)).stringify())
            val diff = Goldens.firstDiff(name, actual, Goldens.model(name))
            println("$name: ${if (diff == null) "ok" else "DIFF"} (${ms} ms)")
            if (diff != null) failures.add(diff)
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }
}
