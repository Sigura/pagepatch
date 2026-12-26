package com.pagepatch.render

import android.graphics.BitmapFactory
import com.pagepatch.core.edit.DecodedImage
import com.pagepatch.core.edit.ImageDecoder

/**
 * JPEG (DCTDecode) data for core's image cropper, decoded by BitmapFactory into RGB samples; and PNG or GIF signatures
 * (M12) into RGB and unpremultiplied alpha.
 */
object BitmapImageDecoder : ImageDecoder {
    override fun decode(bytes: ByteArray, filter: String): DecodedImage? {
        if (filter == "PNG" || filter == "GIF") return withAlpha(bytes)
        if (filter != "/DCTDecode") return null
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        val data = ByteArray(w * h * 3)
        for (i in px.indices) {
            val p = px[i]
            data[i * 3] = (p shr 16).toByte()
            data[i * 3 + 1] = (p shr 8).toByte()
            data[i * 3 + 2] = p.toByte()
        }
        return DecodedImage(w, h, 3, data)
    }

    private fun withAlpha(bytes: ByteArray): DecodedImage? {
        val opts = BitmapFactory.Options().apply { inPremultiplied = false }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        val data = ByteArray(w * h * 3)
        val alpha = ByteArray(w * h)
        for (i in px.indices) {
            val p = px[i]
            data[i * 3] = (p shr 16).toByte()
            data[i * 3 + 1] = (p shr 8).toByte()
            data[i * 3 + 2] = p.toByte()
            alpha[i] = (p ushr 24).toByte()
        }
        return DecodedImage(w, h, 3, data, alpha)
    }
}
