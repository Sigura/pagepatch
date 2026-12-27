package com.pagepatch.desktop

import com.pagepatch.core.edit.DecodedImage
import com.pagepatch.core.edit.ImageDecoder
import java.io.ByteArrayInputStream
import java.io.IOException
import javax.imageio.ImageIO

/**
 * JPEG through javax.imageio, like core's JVM tests. ImageIO can't convert CMYK JPEGs, so those are read as raw
 * samples and taken as Adobe's inverted CMYK (YCCK ones come out in wrong colours).
 */
object JpegDecoder : ImageDecoder {
    override fun decode(bytes: ByteArray, filter: String): DecodedImage? {
        if (filter != "DCTDecode") return null
        return try {
            rgb(bytes)
        } catch (e: IOException) {
            try { cmyk(bytes) } catch (e2: IOException) { null }
        }
    }

    private fun rgb(bytes: ByteArray): DecodedImage? {
        val img = ImageIO.read(ByteArrayInputStream(bytes)) ?: return null
        val w = img.width
        val h = img.height
        val grey = img.colorModel.numColorComponents == 1
        val data = ByteArray(w * h * (if (grey) 1 else 3))
        val row = IntArray(w)
        for (y in 0 until h) {
            img.getRGB(0, y, w, 1, row, 0, w)
            for (x in 0 until w) {
                val p = row[x]
                val i = y * w + x
                if (grey) data[i] = (p and 0xff).toByte() else {
                    data[i * 3] = (p shr 16).toByte(); data[i * 3 + 1] = (p shr 8).toByte(); data[i * 3 + 2] = p.toByte()
                }
            }
        }
        return DecodedImage(w, h, if (grey) 1 else 3, data)
    }

    private fun cmyk(bytes: ByteArray): DecodedImage? {
        val reader = ImageIO.getImageReadersByFormatName("jpeg").asSequence().firstOrNull() ?: return null
        try {
            ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
                reader.input = input
                val raster = reader.readRaster(0, null)
                if (raster.numBands != 4) return null
                val w = raster.width
                val h = raster.height
                val px = IntArray(4)
                val data = ByteArray(w * h * 3)
                for (y in 0 until h) for (x in 0 until w) {
                    raster.getPixel(x, y, px)
                    val i = (y * w + x) * 3
                    val k = px[3] / 255.0
                    data[i] = (px[0] * k).toInt().toByte()
                    data[i + 1] = (px[1] * k).toInt().toByte()
                    data[i + 2] = (px[2] * k).toInt().toByte()
                }
                return DecodedImage(w, h, 3, data)
            }
        } finally {
            reader.dispose()
        }
    }
}

/** Edit mode's decoder: JPEG pieces of scanned tables as [JpegDecoder] reads them, and PNG or GIF signatures through Skia. */
object SkiaImageDecoder : ImageDecoder {
    override fun decode(bytes: ByteArray, filter: String): DecodedImage? {
        if (filter != "PNG" && filter != "GIF") return JpegDecoder.decode(bytes, filter)
        val image = try {
            org.jetbrains.skia.Image.makeFromEncoded(bytes)
        } catch (e: IllegalArgumentException) {
            return null
        }
        val w = image.width
        val h = image.height
        val bitmap = org.jetbrains.skia.Bitmap()
        bitmap.allocPixels(org.jetbrains.skia.ImageInfo(w, h, org.jetbrains.skia.ColorType.RGBA_8888, org.jetbrains.skia.ColorAlphaType.UNPREMUL))
        if (!image.readPixels(bitmap)) return null
        val rgba = bitmap.readPixels() ?: return null
        val data = ByteArray(w * h * 3)
        val alpha = ByteArray(w * h)
        for (i in 0 until w * h) {
            data[i * 3] = rgba[i * 4]
            data[i * 3 + 1] = rgba[i * 4 + 1]
            data[i * 3 + 2] = rgba[i * 4 + 2]
            alpha[i] = rgba[i * 4 + 3]
        }
        return DecodedImage(w, h, 3, data, alpha)
    }
}
