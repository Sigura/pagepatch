package com.pagepatch.core.forms

import com.pagepatch.core.Goldens
import com.pagepatch.core.PdfError
import com.pagepatch.core.TestFonts
import com.pagepatch.core.edit.DecodedImage
import com.pagepatch.core.edit.EditOp
import com.pagepatch.core.edit.ImageDecoder
import com.pagepatch.core.edit.applyEdits
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfRawStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO

/**
 * The raw samples of a PNG, as UPNG's toRGBA8 gives them for 8-bit files (no gamma or colour management), and a GIF's
 * first frame through its palette, and a JPEG's RGB (both through getRGB).
 */
object PngDecoder : ImageDecoder {
    override fun decode(bytes: ByteArray, filter: String): DecodedImage? {
        if (filter == "GIF" || filter == "/DCTDecode") return gif(bytes)
        if (filter != "PNG") return null
        val img = ImageIO.read(ByteArrayInputStream(bytes)) ?: return null
        val r = img.raster
        val bands = r.numBands
        val n = img.width * img.height
        val data = ByteArray(n * 3)
        val alpha = if (img.colorModel.hasAlpha()) ByteArray(n) else null
        val px = IntArray(bands)
        for (y in 0 until img.height) for (x in 0 until img.width) {
            r.getPixel(x, y, px)
            val i = y * img.width + x
            for (c in 0 until 3) data[i * 3 + c] = px[if (bands >= 3) c else 0].toByte()
            if (alpha != null) alpha[i] = px[bands - 1].toByte()
        }
        return DecodedImage(img.width, img.height, 3, data, alpha)
    }

    private fun gif(bytes: ByteArray): DecodedImage? {
        val img = ImageIO.read(ByteArrayInputStream(bytes)) ?: return null
        val n = img.width * img.height
        val data = ByteArray(n * 3)
        val alpha = ByteArray(n)
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val p = img.getRGB(x, y)
            val i = y * img.width + x
            data[i * 3] = (p shr 16).toByte()
            data[i * 3 + 1] = (p shr 8).toByte()
            data[i * 3 + 2] = p.toByte()
            alpha[i] = (p ushr 24).toByte()
        }
        return DecodedImage(img.width, img.height, 3, data, alpha)
    }
}

/** The M12 gate in core: signatures and flattening give pdf-lib's bytes (golden/signatures/, from sign.mts). */
class SignaturesTest {
    private val cases = Json.parse(File(Goldens.root, "scripts/golden-cases.json").readText()).obj.getValue("signatures").arr.map { it.obj }

    /** "$file:<path>" in a case names a file of the repo, sent in the op as base64. */
    private fun resolve(j: Json): Json = when (j) {
        is Json.Obj -> Json.Obj(LinkedHashMap(j.obj.mapValues { (_, v) -> resolve(v) }))
        is Json.Arr -> Json.Arr(j.arr.map(::resolve))
        is Json.Str -> if (j.value.startsWith("\$file:")) Json.Str(Base64.getEncoder().encodeToString(File(Goldens.root, j.value.removePrefix("\$file:")).readBytes())) else j
        else -> j
    }

    private fun ops(case: Map<String, Json>) = case.getValue("ops").arr.map { EditOp.parse(resolve(it)) }

    private fun apply(original: ByteArray, ops: List<EditOp>) = applyEdits(original, ops, TestFonts, PngDecoder).bytes

    @Test fun everyCaseGivesPdfLibsBytes() {
        assertTrue(cases.size >= 6)
        for (c in cases) {
            val name = c.getValue("name").str
            val original = File(Goldens.root, c.getValue("fixture").str).readBytes()
            val golden = File(Goldens.root, "golden/signatures/$name.pdf").readBytes()
            val out = apply(original, ops(c))
            assertArrayEquals(name, original, out.copyOf(original.size))
            assertEquals(name, String(golden, Charsets.ISO_8859_1), String(out, Charsets.ISO_8859_1))
        }
    }

    @Test fun aFlattenedFormHasNoFieldsLeftAndDrawsEveryWidget() {
        val original = Goldens.fixture("forms").readBytes()
        val fill = Json.parse(File(Goldens.root, "scripts/golden-cases.json").readText()).obj.getValue("forms").obj.getValue("fill").obj
        val fills = fill.map { (k, v) -> EditOp.parse(Json.obj("type" to Json.Str("fillField"), "name" to Json.Str(k), "value" to v)) }
        val widgets = readFields(loadPdf(original).doc).fields.sumOf { it.widgets.size }
        val out = apply(original, fills + EditOp.FlattenForm)
        val doc = loadPdf(out).doc
        assertTrue(readFields(doc).fields.isEmpty())
        val page = doc.page(0).node
        assertEquals(0, (page.lookup("Annots") as PdfArray).size())
        val xObjects = ((page.lookup("Resources") as PdfDict).lookup("XObject") as PdfDict).keys().map { it.decodeText() }
        assertEquals(widgets, xObjects.count { it.startsWith("FlatWidget-") })
        // The filled values are what gets drawn: the city's new appearance, not the original's.
        val filledCity = readFields(loadPdf(apply(original, fills)).doc).fields.first { it.name == "city" }.widgets.single().dict
        val cityAp = (filledCity.lookup("AP") as PdfDict).get("N")
        assertTrue(xObjects.any { (((page.lookup("Resources") as PdfDict).lookup("XObject") as PdfDict).get(it)) == cityAp })
    }

    @Test fun theLastOpOfAnIdWinsAndRemoveSignatureTakesItOut() {
        val c = cases.first { it.getValue("name").str == "page-ink" }
        val original = File(Goldens.root, c.getValue("fixture").str).readBytes()
        val op = c.getValue("ops").arr.single().obj
        val moved = Json.Obj(LinkedHashMap(op + ("rect" to Json.obj("x0" to Json.Num(0.0), "y0" to Json.Num(0.0), "x1" to Json.Num(30.0), "y1" to Json.Num(10.0)))))
        val golden = File(Goldens.root, "golden/signatures/page-ink.pdf").readBytes()
        assertArrayEquals(golden, apply(original, listOf(EditOp.parse(moved), EditOp.parse(Json.Obj(LinkedHashMap(op))))))
        val removed = apply(original, listOf(EditOp.parse(Json.Obj(LinkedHashMap(op))), EditOp.parse(Json.obj("type" to Json.Str("removeSignature"), "id" to Json.Str("s1")))))
        assertArrayEquals(original, removed)
    }

    @Test fun aJpegGoesInAsItIsWithTheSizeOfItsFrame() {
        val scan = loadPdf(Goldens.fixture("paged-scan-jpeg").readBytes()).doc
        val res = scan.page(0).node.resources()!!.lookup("XObject") as PdfDict
        val image = res.keys().map { res.lookup(it) }.filterIsInstance<PdfRawStream>().first { it.dict.lookup("Filter") == PdfName.of("DCTDecode") }
        val op = Json.obj(
            "type" to Json.Str("placeSignature"), "id" to Json.Str("s1"), "pageIndex" to Json.Num(0.0),
            "rect" to Json.obj("x0" to Json.Num(72.0), "y0" to Json.Num(72.0), "x1" to Json.Num(272.0), "y1" to Json.Num(172.0)),
            "image" to Json.obj("format" to Json.Str("jpeg"), "data" to Json.Str(Base64.getEncoder().encodeToString(image.contents))),
        )
        val original = Goldens.fixture("signature").readBytes()
        val doc = loadPdf(apply(original, listOf(EditOp.parse(op)))).doc
        val xo = (doc.page(0).node.resources()!!.lookup("XObject") as PdfDict)
        val placed = xo.keys().map { xo.lookup(it) }.filterIsInstance<PdfRawStream>().single()
        assertArrayEquals(image.contents, placed.contents)
        for (k in listOf("Width", "Height", "BitsPerComponent")) assertEquals(k, (image.dict.lookup(k) as PdfNumber).value, (placed.dict.lookup(k) as PdfNumber).value, 0.0)
        assertEquals(image.dict.lookup("ColorSpace"), placed.dict.lookup("ColorSpace"))
        assertNull(placed.dict.lookup("SMask"))
    }

    @Test fun aGifGoesInLikeAPngWithItsTransparentColourAsTheSoftMask() {
        val gif = File(Goldens.root, "fixtures/signature.gif").readBytes()
        assertEquals(240 to 80, signatureImageSize("gif", gif))
        val op = Json.obj(
            "type" to Json.Str("placeSignature"), "id" to Json.Str("s1"), "pageIndex" to Json.Num(0.0),
            "rect" to Json.obj("x0" to Json.Num(72.0), "y0" to Json.Num(120.0), "x1" to Json.Num(252.0), "y1" to Json.Num(180.0)),
            "image" to Json.obj("format" to Json.Str("gif"), "data" to Json.Str(Base64.getEncoder().encodeToString(gif))),
        )
        val doc = loadPdf(apply(Goldens.fixture("signature").readBytes(), listOf(EditOp.parse(op)))).doc
        val xo = doc.page(0).node.resources()!!.lookup("XObject") as PdfDict
        val placed = xo.keys().map { xo.lookup(it) }.filterIsInstance<PdfRawStream>().single()
        val decoded = PngDecoder.decode(gif, "GIF")!!
        assertEquals(PdfName.of("DeviceRGB"), placed.dict.lookup("ColorSpace"))
        assertArrayEquals(decoded.data, java.util.zip.InflaterInputStream(placed.contents.inputStream()).readBytes())
        val mask = placed.dict.lookup("SMask") as PdfRawStream
        val alpha = java.util.zip.InflaterInputStream(mask.contents.inputStream()).readBytes()
        assertArrayEquals(decoded.alpha, alpha)
        assertEquals(setOf(0, 255), alpha.map { it.toInt() and 0xff }.toSet())
    }

    @Test fun whiteToTransparentTakesThePaperOutOfAJpegScan() {
        val scan = loadPdf(Goldens.fixture("paged-scan-jpeg").readBytes()).doc
        val res = scan.page(0).node.resources()!!.lookup("XObject") as PdfDict
        val jpeg = res.keys().map { res.lookup(it) }.filterIsInstance<PdfRawStream>().first { it.dict.lookup("Filter") == PdfName.of("DCTDecode") }.contents
        fun place(white: Boolean): PdfRawStream {
            val image = Json.obj("format" to Json.Str("jpeg"), "data" to Json.Str(Base64.getEncoder().encodeToString(jpeg)), "whiteToTransparent" to (if (white) Json.Bool(true) else null))
            val op = Json.obj(
                "type" to Json.Str("placeSignature"), "id" to Json.Str("s1"), "pageIndex" to Json.Num(0.0),
                "rect" to Json.obj("x0" to Json.Num(72.0), "y0" to Json.Num(72.0), "x1" to Json.Num(272.0), "y1" to Json.Num(172.0)), "image" to image,
            )
            val doc = loadPdf(apply(Goldens.fixture("signature").readBytes(), listOf(EditOp.parse(op)))).doc
            val xo = doc.page(0).node.resources()!!.lookup("XObject") as PdfDict
            return xo.keys().map { xo.lookup(it) }.filterIsInstance<PdfRawStream>().single()
        }
        assertNull(place(false).dict.lookup("SMask"))
        val placed = place(true)
        assertEquals(PdfName.of("FlateDecode"), placed.dict.lookup("Filter"))
        val rgb = java.util.zip.InflaterInputStream(placed.contents.inputStream()).readBytes()
        val alpha = java.util.zip.InflaterInputStream((placed.dict.lookup("SMask") as PdfRawStream).contents.inputStream()).readBytes()
        assertArrayEquals(whiteToAlpha(rgb, null), alpha)
        // The scan is mostly paper: most of it goes, the ink stays.
        val clear = alpha.count { it.toInt() == 0 }
        assertTrue("$clear of ${alpha.size}", clear > alpha.size / 2 && alpha.any { (it.toInt() and 0xff) == 255 })
    }

    @Test fun whiteToAlphaRampsFromPaperToInkAndKeepsTheImagesOwnAlpha() {
        val rgb = byteArrayOf(-1, -1, -1, 235.toByte(), -1, -1, 217.toByte(), -1, -1, 200.toByte(), 0, 0, 0, 0, 0)
        assertEquals(listOf(0, 0, 131, 255, 255), whiteToAlpha(rgb, null).map { it.toInt() and 0xff })
        assertEquals(listOf(0, 0, 131, 9, 255), whiteToAlpha(rgb, byteArrayOf(-1, -1, -1, 9, -1)).map { it.toInt() and 0xff })
    }

    @Test fun theImageFormatComesFromTheBytes() {
        val scan = loadPdf(Goldens.fixture("paged-scan-jpeg").readBytes()).doc
        val res = scan.page(0).node.resources()!!.lookup("XObject") as PdfDict
        val jpeg = res.keys().map { res.lookup(it) }.filterIsInstance<PdfRawStream>().first { it.dict.lookup("Filter") == PdfName.of("DCTDecode") }.contents
        assertEquals("png", signatureImageFormat(File(Goldens.root, "fixtures/signature.png").readBytes()))
        assertEquals("gif", signatureImageFormat(File(Goldens.root, "fixtures/signature.gif").readBytes()))
        assertEquals("jpeg", signatureImageFormat(jpeg))
        assertNull(signatureImageFormat(Goldens.fixture("signature").readBytes()))
    }

    @Test fun anOpWithBothInkAndAnImageOrNeitherIsRefused() {
        val ink = Json.obj("width" to Json.Num(10.0), "height" to Json.Num(10.0), "lineWidth" to Json.Num(1.0), "color" to Json.Arr(listOf(Json.Num(0.0), Json.Num(0.0), Json.Num(0.0))), "strokes" to Json.Arr(listOf(Json.Arr(listOf(Json.Num(1.0), Json.Num(1.0))))))
        val image = Json.obj("format" to Json.Str("png"), "data" to Json.Str(""))
        for (extra in listOf(mapOf("ink" to ink, "image" to image), emptyMap())) {
            val op = Json.Obj(LinkedHashMap(mapOf("type" to Json.Str("placeSignature"), "id" to Json.Str("s"), "field" to Json.Str("signature")) + extra))
            assertEquals(PdfError.Code.INVALID_EDIT, (runCatching { EditOp.parse(op) }.exceptionOrNull() as PdfError).code)
        }
        val noPlace = Json.obj("type" to Json.Str("placeSignature"), "id" to Json.Str("s"), "ink" to ink)
        assertEquals(PdfError.Code.INVALID_EDIT, (runCatching { EditOp.parse(noPlace) }.exceptionOrNull() as PdfError).code)
    }
}
