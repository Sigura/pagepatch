package com.pagepatch.core

import com.pagepatch.core.crypto.EncryptParams
import com.pagepatch.core.crypto.CipherMethod
import com.pagepatch.core.crypto.computeLegacyKey
import com.pagepatch.core.crypto.computeLegacyO
import com.pagepatch.core.crypto.computeLegacyU
import com.pagepatch.core.crypto.rc4
import com.pagepatch.core.json.Json
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfString
import com.pagepatch.core.pdf.saveClassic
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

/** M1: the full writer round trip and the encrypted load, against golden/saves. */
class LoadSaveTest {
    private fun modelsJson(doc: PdfDocument): Json {
        val pages = analyzeDocument(doc).map { it.model.toJson() }
        return Json.parse(Json.obj("pageCount" to Json.Num(pages.size.toDouble()), "pages" to Json.Arr(pages)).stringify())
    }

    @Test
    fun untouchedFilesWrittenByTheFullWriterReparseToEqualModels() {
        val failures = ArrayList<String>()
        for (f in Goldens.fixtures()) {
            val name = f.nameWithoutExtension
            val saved = loadPdf(f.readBytes()).doc.saveClassic()
            assertArrayEquals("$name: bytes of pdf-lib's save", java.io.File(Goldens.root, "golden/saves/${f.name}").readBytes(), saved)
            if (modelsJson(loadPdf(saved).doc) != Goldens.model(name)) failures.add(name)
        }
        assertTrue("models differ after a round trip: $failures", failures.isEmpty())
    }

    @Test
    fun deeplyNestedObjectsDontOverflowTheStack() {
        val body = "[".repeat(200_000) + "]".repeat(200_000)
        val bytes = "%PDF-1.4\n1 0 obj\n$body\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n".toByteArray(Charsets.ISO_8859_1)
        // The parser gives up on the object, as on any object it can't read, so the file has no catalog.
        val doc = loadPdf(bytes).doc
        val e = runCatching { doc.pageCount() }.exceptionOrNull()
        assertEquals("Document has no catalog", (e as com.pagepatch.core.pdf.PdfLibError).message)
    }

    @Test
    fun encryptedFilesOpenWithTheUserOrOwnerPassword() {
        for (name in listOf("latin-standard14", "cyrillic-subset", "table")) {
            val enc = java.io.File(Goldens.root, "golden/saves/$name.rc4.pdf").readBytes()
            assertArrayEquals("$name: the encryptRc4 port writes the reference's bytes", enc, encryptRc4(Goldens.fixture(name).readBytes(), "user-pw", "owner-pw"))
            assertError(PdfError.Code.ENCRYPTED) { loadPdf(enc) }
            assertError(PdfError.Code.BAD_PASSWORD) { loadPdf(enc, "nope") }
            for (password in listOf("user-pw", "owner-pw")) {
                val a = analyzePdf(enc, password)
                assertTrue(a.decrypted)
                val pages = Json.parse(Json.Arr(a.pages.map { it.toJson() }).stringify())
                assertEquals("$name ($password)", Goldens.model(name).obj["pages"], pages)
                // The decrypted copy opens without a password and gives the same models.
                val decrypted = assertNotNullAnd(a.decryptedBytes)
                assertArrayEquals("$name: decrypted copy", java.io.File(Goldens.root, "golden/saves/$name.rc4-decrypted.pdf").readBytes(), decrypted)
                val plain = loadPdf(decrypted)
                assertEquals(false, plain.decrypted)
                assertEquals("$name decrypted copy", Goldens.model(name), modelsJson(plain.doc))
            }
        }
    }

    @Test
    fun aesEncryptedFilesOpenWithTheUserOrOwnerPassword() {
        for (name in listOf("latin-standard14", "cyrillic-subset", "table")) for (bits in listOf(128, 256)) for (objectStreams in listOf(false, true)) {
            val case = "$name AES-$bits${if (objectStreams) " with object streams" else ""}"
            val enc = encryptAes(Goldens.fixture(name).readBytes(), "user-pw", "owner-pw", bits, objectStreams)
            assertEquals(case, objectStreams, "/ObjStm" in String(enc, Charsets.ISO_8859_1))
            assertError(PdfError.Code.ENCRYPTED) { loadPdf(enc) }
            assertError(PdfError.Code.BAD_PASSWORD) { loadPdf(enc, "nope") }
            for (password in listOf("user-pw", "owner-pw")) {
                val a = analyzePdf(enc, password)
                assertTrue(a.decrypted)
                val pages = Json.parse(Json.Arr(a.pages.map { it.toJson() }).stringify())
                assertEquals("$case ($password)", Goldens.model(name).obj["pages"], pages)
                val plain = loadPdf(assertNotNullAnd(a.decryptedBytes))
                assertEquals(false, plain.decrypted)
                assertEquals("$case decrypted copy", Goldens.model(name), modelsJson(plain.doc))
            }
        }
    }

    private fun <T> assertNotNullAnd(v: T?): T { assertNotNull(v); return v!! }

    private fun assertError(code: PdfError.Code, f: () -> Unit) {
        try {
            f()
            fail("expected $code")
        } catch (e: PdfError) {
            assertEquals(code, e.code)
        }
    }
}
