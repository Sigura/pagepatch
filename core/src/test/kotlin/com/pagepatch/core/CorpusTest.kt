package com.pagepatch.core

import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * loadPdf on every fixture, each also cut at 25, 50 and 75 %, and on the PDFs of an optional folder
 * (`./gradlew :core:test -Dpagepatch.corpus=/path/to/pdfs`): it returns or throws PdfError, nothing else.
 * Encrypted files are tried with the fixtures' password too.
 */
class CorpusTest {
    private fun pdfs(dir: File): List<File> = dir.walkTopDown().filter { it.isFile && it.name.lowercase().endsWith(".pdf") }.sortedBy { it.path }.toList()

    private fun corpus(): List<File> {
        val extra = System.getProperty("pagepatch.corpus").orEmpty()
        return pdfs(File(Goldens.root, "fixtures")) + if (extra.isEmpty()) emptyList() else pdfs(File(extra))
    }

    private fun tryLoad(what: String, bytes: ByteArray, failures: MutableList<String>) {
        for (password in listOf(null, "secret")) {
            try {
                loadPdf(bytes, password)
            } catch (e: PdfError) {
                // The one exception loadPdf may throw.
            } catch (e: Throwable) {
                failures.add("$what (password $password): ${e::class.java.name}: ${e.message}")
            }
        }
    }

    @Test
    fun loadPdfThrowsOnlyPdfErrorOnWholeAndTruncatedFiles() {
        val files = corpus()
        if (files.size < 28) fail("expected the 28 fixtures, found ${files.size}")
        val failures = ArrayList<String>()
        for (f in files) {
            val bytes = f.readBytes()
            tryLoad(f.path, bytes, failures)
            for (percent in listOf(25, 50, 75)) tryLoad("${f.path} cut at $percent %", bytes.copyOf(bytes.size * percent / 100), failures)
        }
        if (failures.isNotEmpty()) fail("${failures.size} loads threw something other than PdfError:\n" + failures.joinToString("\n"))
    }
}
