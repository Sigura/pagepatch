package com.pagepatch.core.render

import com.pagepatch.core.content.Operand
import com.pagepatch.core.edit.ImageDecoder
import com.pagepatch.core.edit.unpredict
import com.pagepatch.core.pdf.Filters
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfBool
import com.pagepatch.core.pdf.PdfContext
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNull
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.getNum
import com.pagepatch.core.pdf.numbers

/** ARGB pixels (not premultiplied), rows top first. */
class ImagePixels(val width: Int, val height: Int, val argb: IntArray)

/** Images over this many pixels are left out rather than risk running out of memory. */
private const val MAX_PIXELS = 64L * 1024 * 1024

private val INLINE_KEYS = mapOf(
    "W" to "Width", "H" to "Height", "BPC" to "BitsPerComponent", "CS" to "ColorSpace", "F" to "Filter",
    "DP" to "DecodeParms", "IM" to "ImageMask", "D" to "Decode", "I" to "Interpolate", "L" to "Length",
)
private val INLINE_FILTERS = mapOf(
    "AHx" to "ASCIIHexDecode", "A85" to "ASCII85Decode", "LZW" to "LZWDecode", "Fl" to "FlateDecode",
    "RL" to "RunLengthDecode", "DCT" to "DCTDecode", "CCF" to "CCITTFaxDecode",
)

private fun operandToObject(ctx: PdfContext, o: Operand, filterNames: Boolean = false): PdfObject = when (o) {
    is Operand.Num -> PdfNumber(o.v)
    is Operand.Name -> PdfName.of(if (filterNames) INLINE_FILTERS[o.v] ?: o.v else o.v)
    is Operand.Bool -> if (o.v) PdfBool.TRUE else PdfBool.FALSE
    is Operand.Str -> PdfHexString.ofBytes(o.v)
    is Operand.Arr -> PdfArray(ctx, o.v.map { operandToObject(ctx, it, filterNames) }.toMutableList())
    is Operand.Dict -> PdfDict(ctx, LinkedHashMap(o.v.entries.associate { PdfName.of(it.key) to operandToObject(ctx, it.value) }))
    Operand.Null -> PdfNull
}

/** An inline image (BI … ID … EI) as the stream it abbreviates. */
fun inlineImageStream(ctx: PdfContext, params: Operand?, data: ByteArray): PdfRawStream {
    val dict = PdfDict(ctx)
    (params as? Operand.Dict)?.v?.forEach { (k, v) ->
        val key = INLINE_KEYS[k] ?: k
        dict.set(key, operandToObject(ctx, v, filterNames = key == "Filter"))
    }
    return PdfRawStream(dict, data)
}

private val IMAGE_FILTERS = setOf("DCTDecode", "JPXDecode", "CCITTFaxDecode", "JBIG2Decode")

private fun filterList(d: PdfDict): List<String> = when (val f = d.lookup("Filter")) {
    is PdfArray -> (0 until f.size()).mapNotNull { (f.lookup(it) as? PdfName)?.decodeText() }
    is PdfName -> listOf(f.decodeText())
    else -> emptyList()
}

private fun parmsAt(d: PdfDict, i: Int): PdfDict? = when (val p = d.lookup("DecodeParms")) {
    is PdfArray -> if (i < p.size()) p.lookup(i) as? PdfDict else null
    is PdfDict -> if (i == 0) p else null
    else -> null
}

/** Undoes a TIFF predictor (2) on 8-bit samples. */
private fun untiff(data: ByteArray, rowBytes: Int, comps: Int, h: Int): ByteArray {
    val out = data.copyOf()
    for (y in 0 until h) {
        val row = y * rowBytes
        for (i in comps until rowBytes) {
            if (row + i >= out.size) break
            out[row + i] = (out[row + i] + out[row + i - comps]).toByte()
        }
    }
    return out
}

class ImageReader(private val ctx: PdfContext, private val decoder: ImageDecoder?, private val warn: (String) -> Unit) {
    private class Decoded(val data: ByteArray, val bpc: Int, val comps: Int, val cs: ColorSpace?, val alpha: ByteArray?, val external: Boolean)

    /** The stream's samples, with the filters undone; null (after a warning) when they can't be decoded here. */
    private fun decode(s: PdfRawStream, w: Int, h: Int, bpc: Int, comps: Int): Decoded? {
        val d = s.dict
        val names = filterList(d)
        val last = names.lastOrNull()
        if (last != null && last in IMAGE_FILTERS) {
            val pre = if (names.size == 1) s.contents else {
                val dict = PdfDict(ctx, LinkedHashMap(d.map))
                dict.set("Filter", PdfArray(ctx, names.dropLast(1).map { PdfName.of(it) as PdfObject }.toMutableList()))
                dict.delete(PdfName.of("DecodeParms"))
                Filters.decode(PdfRawStream(dict, s.contents))
            }
            if (last != "DCTDecode" || decoder == null) { warn("$last images are not drawn yet"); return null }
            val img = decoder.decode(pre, "DCTDecode") ?: run { warn("a JPEG image could not be decoded"); return null }
            if (img.width != w || img.height != h) { warn("a JPEG image's size differs from its dictionary"); return null }
            val cs = if (img.comps == 1) ColorSpace.Gray else ColorSpace.Rgb
            return Decoded(img.data, 8, img.comps, cs, img.alpha, external = true)
        }
        if (names.any { it !in setOf("FlateDecode", "LZWDecode", "ASCII85Decode", "ASCIIHexDecode", "RunLengthDecode") }) {
            warn("image filter ${names.joinToString()} is not supported"); return null
        }
        var raw = Filters.decode(s)
        val rowBytes = ((w.toLong() * comps * bpc + 7) / 8).toInt()
        val parms = if (names.isEmpty()) null else parmsAt(d, names.size - 1)
        val predictor = getNum(parms, "Predictor", 1.0).toInt()
        if (predictor >= 10) {
            raw = unpredict(raw, rowBytes, maxOf(1, (comps * bpc + 7) / 8), h) ?: run { warn("an image's predictor data is short"); return null }
        } else if (predictor == 2 && bpc == 8) {
            raw = untiff(raw, rowBytes, comps, h)
        }
        return Decoded(raw, bpc, comps, null, null, external = false)
    }

    /** Pixels of an image XObject or inline image; a stencil mask (/ImageMask) paints `fill`. */
    fun read(s: PdfRawStream, named: PdfDict?, fill: Int, smaskAllowed: Boolean = true): ImagePixels? {
        val d = s.dict
        val w = getNum(d, "Width", 0.0).toInt()
        val h = getNum(d, "Height", 0.0).toInt()
        if (w <= 0 || h <= 0) return null
        if (w.toLong() * h > MAX_PIXELS) { warn("an image of ${w}x$h pixels is too large to draw"); return null }
        val isMask = (d.lookup("ImageMask") as? PdfBool)?.value == true
        if (isMask) {
            val decoded = decode(s, w, h, 1, 1) ?: return null
            val decode = numbers(d.lookup("Decode") as? PdfArray)
            val paintOn = if (decode.size >= 2 && decode[0] > decode[1]) 1L else 0L
            val out = IntArray(w * h)
            val rowBits = ((w + 7) / 8) * 8L
            for (y in 0 until h) for (x in 0 until w) {
                if (readBits(decoded.data, y * rowBits + x, 1) == paintOn) out[y * w + x] = fill
            }
            return ImagePixels(w, h, out)
        }
        val csObj = d.lookup("ColorSpace")
        var cs = ColorSpace.parse(csObj, named)
        val bpcDecl = getNum(d, "BitsPerComponent", 8.0).toInt()
        val names = filterList(d)
        if (cs == null && names.lastOrNull() != "JPXDecode" && names.lastOrNull() != "DCTDecode") { warn("an image has no usable colour space"); return null }
        val decoded = decode(s, w, h, bpcDecl, cs?.comps ?: 3) ?: return null
        val bpc = decoded.bpc
        if (decoded.external) cs = if (cs is ColorSpace.Indexed || cs == null || cs.comps != decoded.comps) decoded.cs else cs
        val space = cs ?: return null
        val comps = space.comps
        val decodeArr = numbers(d.lookup("Decode") as? PdfArray).takeIf { it.size == comps * 2 && !decoded.external } ?: space.defaultDecode(bpc)
        val max = ((1L shl bpc) - 1).toDouble()
        val rowBits = ((w.toLong() * comps * bpc + 7) / 8) * 8
        if (!decoded.external && decoded.data.size * 8L < rowBits * h - 7) warn("an image's data is shorter than its size")
        val colorKey = (d.lookup("Mask") as? PdfArray)?.let { numbers(it) }?.takeIf { it.size == comps * 2 }
        val out = IntArray(w * h)
        val c = DoubleArray(comps)
        val raw = LongArray(comps)
        val cache = HashMap<Long, Int>()
        val packable = comps * bpc <= 32
        for (y in 0 until h) {
            var bit = y * rowBits
            for (x in 0 until w) {
                var key = 0L
                for (k in 0 until comps) {
                    val v = readBits(decoded.data, bit, bpc)
                    bit += bpc
                    raw[k] = v
                    key = (key shl bpc) or v
                }
                var argb = if (packable) cache[key] ?: -1 else -1
                if (argb == -1 || !packable) {
                    for (k in 0 until comps) c[k] = decodeArr[2 * k] + raw[k] * (decodeArr[2 * k + 1] - decodeArr[2 * k]) / max
                    argb = space.toRgb(c)
                    if (packable) cache[key] = argb
                }
                if (colorKey != null && (0 until comps).all { raw[it] >= colorKey[2 * it] && raw[it] <= colorKey[2 * it + 1] }) argb = 0
                out[y * w + x] = argb
            }
        }
        decoded.alpha?.let { a -> for (i in out.indices) out[i] = (out[i] and 0xffffff) or ((a.getOrNull(i)?.toInt() ?: -1) and 0xff shl 24) }
        if (smaskAllowed) applyMasks(d, out, w, h, named)
        return ImagePixels(w, h, out)
    }

    /** /SMask (grey alpha) or a /Mask stencil stream, scaled to the image's size by nearest sample. */
    private fun applyMasks(d: PdfDict, out: IntArray, w: Int, h: Int, named: PdfDict?) {
        val smask = d.lookup("SMask") as? PdfRawStream
        val mask = d.lookup("Mask") as? PdfRawStream
        val m = smask ?: mask ?: return
        val pixels = if (smask != null) {
            val sd = PdfDict(ctx, LinkedHashMap(smask.dict.map)).also { it.set("ColorSpace", PdfName.of("DeviceGray")) }
            read(PdfRawStream(sd, smask.contents), named, 0, smaskAllowed = false)
        } else {
            // A stencil: where it would paint, the image shows.
            read(m, named, -0x1000000, smaskAllowed = false)
        } ?: return
        for (y in 0 until h) {
            val my = (y.toLong() * pixels.height / h).toInt()
            for (x in 0 until w) {
                val mx = (x.toLong() * pixels.width / w).toInt()
                val mp = pixels.argb[my * pixels.width + mx]
                val a = if (smask != null) mp and 0xff else (mp ushr 24)
                val i = y * w + x
                val own = out[i] ushr 24
                out[i] = (out[i] and 0xffffff) or ((own * a / 255) shl 24)
            }
        }
    }
}
