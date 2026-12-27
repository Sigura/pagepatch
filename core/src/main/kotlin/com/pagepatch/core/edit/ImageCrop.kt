package com.pagepatch.core.edit

import com.pagepatch.core.Matrix
import com.pagepatch.core.Rect
import com.pagepatch.core.apply
import com.pagepatch.core.invert
import com.pagepatch.core.mul
import com.pagepatch.core.pdf.Filters
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfBool
import com.pagepatch.core.pdf.PdfContext
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfRef

/**
 * Decodes image data that pdf-lib's filters can't (JPEG). `app` implements it with BitmapFactory, the JVM tests with
 * javax.imageio. Returns null for data it can't decode; such images are drawn whole under the clip.
 */
fun interface ImageDecoder {
    /** `bytes`: the stream data before `filter` (e.g. DCTDecode) is undone, or a whole PNG or GIF file when `filter` is "PNG" or "GIF" (8-bit samples, the alpha unpremultiplied). */
    fun decode(bytes: ByteArray, filter: String): DecodedImage?
}

/** 8-bit samples, `comps` 1 (grey) or 3 (RGB) per pixel, rows top first; `alpha` one byte per pixel or null when opaque. */
class DecodedImage(val width: Int, val height: Int, val comps: Int, val data: ByteArray, val alpha: ByteArray? = null)

/** Port of edit/imageCrop.ts: pieces cut out of a scan so a viewer paints only what a clip shows. */

private class Samples(val data: ByteArray, val w: Int, val h: Int, val bpc: Int, val comps: Int)

/** The filters pdf-lib decodes. */
private val DECODABLE = setOf("/FlateDecode", "/LZWDecode", "/ASCII85Decode", "/ASCIIHexDecode", "/RunLengthDecode")

private fun numOf(o: PdfObject?) = (o as? PdfNumber)?.value

private fun components(ctx: PdfContext, cs: PdfObject?): Int? {
    val o = ctx.lookup(cs)
    if (o is PdfName) return mapOf("DeviceGray" to 1, "CalGray" to 1, "DeviceRGB" to 3, "CalRGB" to 3, "Lab" to 3, "DeviceCMYK" to 4)[o.decodeText()]
    if (o !is PdfArray || o.size() == 0) return null
    return when ((o.lookup(0) as? PdfName)?.decodeText()) {
        "Indexed" -> 1
        "ICCBased" -> numOf((o.lookup(1) as? PdfRawStream)?.dict?.lookup("N"))?.toInt()
        "CalGray" -> 1
        "CalRGB", "Lab" -> 3
        "Separation" -> 1
        "DeviceN" -> (o.lookup(1) as? PdfArray)?.size()
        else -> null
    }
}

/** Undoes PNG predictors (Predictor ≥ 10) of the decoded rows. */
internal fun unpredict(raw: ByteArray, rowBytes: Int, bpp: Int, h: Int): ByteArray? {
    val out = ByteArray(rowBytes * h)
    for (y in 0 until h) {
        val at = y * (rowBytes + 1)
        if (at + rowBytes + 1 > raw.size) return null
        val type = raw[at].toInt() and 0xff
        val row = y * rowBytes
        val up = (y - 1) * rowBytes
        for (i in 0 until rowBytes) {
            val x = raw[at + 1 + i].toInt() and 0xff
            val a = if (i >= bpp) out[row + i - bpp].toInt() and 0xff else 0
            val b = if (y > 0) out[up + i].toInt() and 0xff else 0
            val c = if (i >= bpp && y > 0) out[up + i - bpp].toInt() and 0xff else 0
            val v = when (type) {
                0 -> x
                1 -> x + a
                2 -> x + b
                3 -> x + ((a + b) shr 1)
                4 -> {
                    val p = a + b - c
                    val pa = Math.abs(p - a)
                    val pb = Math.abs(p - b)
                    val pc = Math.abs(p - c)
                    x + if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                }
                else -> return null
            }
            out[row + i] = v.toByte()
        }
    }
    return out
}

private fun filterNames(d: PdfDict): List<String> = when (val f = d.lookup("Filter")) {
    is PdfArray -> f.items.map { it.toString() }
    null -> emptyList()
    else -> listOf(f.toString())
}

private fun isTrue(o: PdfObject?) = o is PdfBool && o.value

/** The image's samples, or null when its filter can't be decoded here (DCT, JPX, CCITT, JBIG2) or it isn't a plain sampled image. */
private fun samplesOf(ctx: PdfContext, s: PdfRawStream): Samples? {
    val d = s.dict
    val w = numOf(d.lookup("Width"))?.toInt()
    val h = numOf(d.lookup("Height"))?.toInt()
    val mask = isTrue(d.lookup("ImageMask"))
    val bpc = if (mask) 1 else numOf(d.lookup("BitsPerComponent"))?.toInt()
    val comps = if (mask) 1 else components(ctx, d.get("ColorSpace"))
    if (w == null || h == null || bpc == null || comps == null || w == 0 || h == 0 || bpc == 0 || comps == 0) return null
    val names = filterNames(d)
    if (!names.all { it in DECODABLE }) return null
    val raw = Filters.decode(s)
    val rowBytes = Math.ceil((w.toDouble() * comps * bpc) / 8).toInt()
    val parmsObj = d.lookup("DecodeParms")
    val parms = if (parmsObj is PdfArray) parmsObj.lookup(parmsObj.size() - 1) as? PdfDict else parmsObj as? PdfDict
    val predictor = if (parms != null && names.isNotEmpty()) numOf(parms.lookup("Predictor"))?.toInt() ?: 1 else 1
    if (predictor >= 10) {
        // The predictor works on its own declared layout; it has to match the image's.
        val colors = numOf(parms!!.lookup("Colors"))?.toInt() ?: 1
        val pbpc = numOf(parms.lookup("BitsPerComponent"))?.toInt() ?: 8
        val columns = numOf(parms.lookup("Columns"))?.toInt() ?: 1
        if (colors != comps || pbpc != bpc || columns != w) return null
        val un = unpredict(raw, rowBytes, Math.max(1, Math.ceil((comps * bpc) / 8.0).toInt()), h) ?: return null
        return Samples(un, w, h, bpc, comps)
    }
    if (predictor != 1 || raw.size < rowBytes * h) return null
    return Samples(raw, w, h, bpc, comps)
}

private fun cropSamples(s: Samples, x0: Int, y0: Int, w: Int, h: Int): ByteArray {
    val bitsPx = s.comps * s.bpc
    val srcRow = Math.ceil((s.w.toDouble() * bitsPx) / 8).toInt()
    val dstRow = Math.ceil((w.toDouble() * bitsPx) / 8).toInt()
    val out = ByteArray(dstRow * h)
    for (y in 0 until h) {
        val src = (y0 + y) * srcRow
        if (bitsPx % 8 == 0) {
            val bx = (x0 * bitsPx) / 8
            System.arraycopy(s.data, src + bx, out, y * dstRow, Math.min(dstRow, s.data.size - (src + bx)))
            continue
        }
        val total = w * bitsPx
        for (b in 0 until total) {
            val sb = x0 * bitsPx + b
            if (((s.data[src + (sb shr 3)].toInt() and 0xff) shr (7 - (sb and 7))) and 1 != 0) {
                val i = y * dstRow + (b shr 3)
                out[i] = (out[i].toInt() or (0x80 shr (b and 7))).toByte()
            }
        }
    }
    return out
}

private const val MARGIN = 4
private const val ALIGN = 8
private fun alignDown(n: Int) = Math.floorDiv(n, ALIGN) * ALIGN
private fun alignUp(n: Int) = -Math.floorDiv(-n, ALIGN) * ALIGN

class ImageCrop(val ref: PdfRef, val ctm: Matrix)

/** Samples to cut and the image dictionary entries a piece gets (besides its size); `mask`: the soft mask (or stencil mask) cut along. */
private class Source(val samples: Samples, val entries: List<Pair<PdfName, PdfObject>>, val mask: Source? = null, val maskKey: String? = null)

/** The image's own samples, decoded here: the pieces keep its colour space, decode array and masks. */
private fun rawSource(ctx: PdfContext, stream: PdfRawStream): Source? {
    val main = samplesOf(ctx, stream) ?: return null
    fun entriesOf(s: PdfRawStream): List<Pair<PdfName, PdfObject>> {
        val dict = PdfDict(ctx, LinkedHashMap(s.dict.map))
        for (k in listOf("Filter", "DecodeParms", "Length", "SMask", "Mask", "Metadata", "Width", "Height")) dict.delete(PdfName.of(k))
        val mask = s.dict.lookup("Mask")
        if (mask is PdfArray) dict.set("Mask", mask)
        return dict.entries()
    }
    val key = if (stream.dict.has(PdfName.of("SMask"))) "SMask" else "Mask"
    val maskObj = stream.dict.lookup(key) as? PdfRawStream ?: return Source(main, entriesOf(stream))
    val mask = samplesOf(ctx, maskObj) ?: return null
    if (mask.w != main.w || mask.h != main.h) return null
    return Source(main, entriesOf(stream), Source(mask, entriesOf(maskObj)), key)
}

/**
 * The image decoded by `decoder` (a JPEG, which pdf-lib can't decode), for pieces stored losslessly: grey or RGB,
 * with its alpha as a soft mask. Filters before the image filter are undone here first.
 */
private fun decodedSource(ctx: PdfContext, stream: PdfRawStream, decoder: ImageDecoder): Source? {
    val names = filterNames(stream.dict)
    val last = names.lastOrNull() ?: return null
    if (!names.dropLast(1).all { it in DECODABLE }) return null
    val data = if (names.size == 1) stream.contents else {
        val pre = PdfDict(ctx, LinkedHashMap(stream.dict.map))
        pre.set("Filter", PdfArray(ctx, names.dropLast(1).map { PdfName.of(it.removePrefix("/")) as PdfObject }.toMutableList()))
        pre.delete(PdfName.of("DecodeParms"))
        Filters.decode(PdfRawStream(pre, stream.contents))
    }
    val img = decoder.decode(data, last.removePrefix("/")) ?: return null
    if (img.comps != 1 && img.comps != 3) return null
    fun entries(cs: String) = listOf(
        PdfName.of("Type") to PdfName.of("XObject"), PdfName.of("Subtype") to PdfName.of("Image"),
        PdfName.of("ColorSpace") to PdfName.of(cs), PdfName.of("BitsPerComponent") to PdfNumber(8.0),
    )
    val main = Source(Samples(img.data, img.width, img.height, 8, img.comps), entries(if (img.comps == 1) "DeviceGray" else "DeviceRGB"))
    val alpha = img.alpha?.takeIf { a -> a.any { it != 0xff.toByte() } } ?: return main
    return Source(main.samples, main.entries, Source(Samples(alpha, img.width, img.height, 8, 1), entries("DeviceGray")), "SMask")
}

/**
 * Cuts pieces out of an image painted with `ctm`: each piece is a new image XObject holding the source samples whole
 * (cut at pixel boundaries, with a margin), placed so its pixels land exactly on the original ones. A rotated or skewed
 * placement is cut in the image's own pixel grid (the bounding box of the area there), so no pixel is resampled; the
 * caller's clip trims the piece. Returns null when the image can't be cut (a degenerate placement, an image mask or a
 * filter neither pdf-lib's filters nor `decoder` handle, a mask of another size).
 */
fun imageCropper(ctx: PdfContext, ref: PdfRef, ctm: Matrix, decoder: ImageDecoder?): ((Rect) -> ImageCrop?)? {
    val inv = invert(ctm) ?: return null
    val stream = ctx.lookup(ref) as? PdfRawStream ?: return null
    val mask = isTrue(stream.dict.lookup("ImageMask"))
    val source = rawSource(ctx, stream) ?: (if (mask || decoder == null) null else decodedSource(ctx, stream, decoder)) ?: return null
    val bigW = source.samples.w
    val bigH = source.samples.h
    val cache = HashMap<String, ImageCrop>()

    fun make(src: Source, x0: Int, y0: Int, w: Int, h: Int, extra: Pair<String, PdfRef>?): PdfRef {
        // ctx.flateStream(samples, { ...entries, [mask]: ref, Width, Height }) sets Filter last.
        val dict = PdfDict(ctx)
        for ((k, v) in src.entries) dict.set(k, v)
        if (extra != null) dict.set(extra.first, extra.second)
        dict.set("Width", PdfNumber(w.toDouble()))
        dict.set("Height", PdfNumber(h.toDouble()))
        dict.set("Filter", PdfName.of("FlateDecode"))
        return ctx.register(PdfRawStream(dict, deflate(cropSamples(src.samples, x0, y0, w, h))))
    }

    return { user ->
        // Image space: u right, v up over the unit square; pixel row 0 is the top (v = 1).
        val corners = listOf(apply(inv, user.x0, user.y0), apply(inv, user.x1, user.y0), apply(inv, user.x0, user.y1), apply(inv, user.x1, user.y1))
        val us = corners.map { it[0] }
        val vs = corners.map { it[1] }
        val x0 = Math.max(0, alignDown(Math.floor(us.min() * bigW).toInt() - MARGIN))
        val x1 = Math.min(bigW, alignUp(Math.ceil(us.max() * bigW).toInt() + MARGIN))
        val y0 = Math.max(0, alignDown(Math.floor((1 - vs.max()) * bigH).toInt() - MARGIN))
        val y1 = Math.min(bigH, alignUp(Math.ceil((1 - vs.min()) * bigH).toInt() + MARGIN))
        if (x1 <= x0 || y1 <= y0) null
        else cache.getOrPut("$x0,$y0,$x1,$y1") {
            val w = x1 - x0
            val h = y1 - y0
            val maskRef = source.mask?.let { make(it, x0, y0, w, h, null) }
            val pieceRef = make(source, x0, y0, w, h, maskRef?.let { source.maskKey!! to it })
            ImageCrop(pieceRef, mul(doubleArrayOf(w.toDouble() / bigW, 0.0, 0.0, h.toDouble() / bigH, x0.toDouble() / bigW, 1 - y1.toDouble() / bigH), ctm))
        }
    }
}
