package com.pagepatch.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The goldens from scripts/export-goldens.sh are complete: later milestones compare the port against them. */
class GoldenFilesTest {
    private val root = File(System.getProperty("pagepatch.root") ?: error("pagepatch.root is not set"))
    private fun names(dir: String, ext: String) =
        File(root, dir).listFiles { f -> f.name.endsWith(ext) }.orEmpty().map { it.name.removeSuffix(ext) }.toSortedSet()

    @Test
    fun everyFixtureHasPageModels() {
        val fixtures = names("fixtures", ".pdf")
        assertTrue(
            "fixtures/ holds the 16 reference fixtures, merged-300.pdf, links.pdf, forms.pdf, signature.pdf and the 10 XFA fixtures",
            fixtures.size == 30 && listOf("merged-300", "links", "forms", "signature", "xfa-breaks", "xfa-hybrid", "xfa-dynamic", "xfa-extras", "xfa-flow", "xfa-picture", "xfa-position", "xfa-rich", "xfa-rotate", "xfa-table").all { it in fixtures },
        )
        assertEquals(fixtures, names("golden/models", ".json"))
    }

    @Test
    fun everyFixtureHasViewerData() {
        assertEquals(names("fixtures", ".pdf"), names("golden/viewer", ".json"))
    }

    @Test
    fun everyEditAndMergeHasItsOutputAndResult() {
        for (dir in listOf("golden/edits", "golden/merges")) {
            val pdfs = names(dir, ".pdf")
            assertTrue("$dir is empty", pdfs.isNotEmpty())
            assertEquals(dir, pdfs, names(dir, ".json"))
        }
    }

    @Test
    fun everyFixtureHasItsUntouchedSave() {
        assertEquals(names("fixtures", ".pdf"), names("golden/saves", ".pdf").filterNot { it.endsWith(".rc4") || it.endsWith(".rc4-decrypted") }.toSortedSet())
    }

    @Test
    fun goldenPdfsStartWithAPdfHeader() {
        for (dir in listOf("fixtures", "golden/edits", "golden/merges", "golden/saves"))
            for (f in File(root, dir).listFiles { f -> f.name.endsWith(".pdf") }.orEmpty())
                assertEquals(f.path, "%PDF-", f.readBytes().copyOfRange(0, 5).toString(Charsets.ISO_8859_1))
    }
}
