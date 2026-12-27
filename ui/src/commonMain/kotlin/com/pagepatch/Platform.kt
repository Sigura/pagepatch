package com.pagepatch

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap

/** Android's log, or standard error on the desktop. */
expect fun logWarning(message: String, error: Throwable? = null)

/** The window's width in dp: the layouts follow it, never the device type. */
@Composable
expect fun windowWidthDp(): Int

/** A file size as the platform writes it ("1.2 MB"). */
@Composable
expect fun formatFileSize(bytes: Long): String

/** A PNG or JPEG file as an image; null when it can't be read. Reads the file: off the main thread. */
expect fun decodeImageFile(path: String): ImageBitmap?

/** An image of ARGB pixels, row by row. */
expect fun imageFromArgb(pixels: IntArray, width: Int, height: Int): ImageBitmap

/** The window's height in dp. */
@Composable
expect fun windowHeightDp(): Int

/** PNG, GIF or JPEG bytes as an image; null when they can't be decoded. */
expect fun decodeImageBytes(bytes: ByteArray): ImageBitmap?

/** The image as PNG bytes. */
expect fun encodePng(image: ImageBitmap): ByteArray

/** The system's back gesture or button, while [enabled]; the desktop has none, its screens have Back buttons. */
@Composable
expect fun BackHandler(enabled: Boolean = true, onBack: () -> Unit)

/**
 * The reader's screen: it stays on while a page is read, and the system bars follow the viewer's bars (Android's
 * immersive mode). The desktop has neither.
 */
@Composable
expect fun ReadingWindow(state: com.pagepatch.viewer.ViewerState)

/** A `width`×`height` part of the image from (`x`, `y`). */
fun cropImage(image: ImageBitmap, x: Int, y: Int, width: Int, height: Int): ImageBitmap {
    val out = ImageBitmap(width, height)
    androidx.compose.ui.graphics.Canvas(out).drawImage(image, androidx.compose.ui.geometry.Offset(-x.toFloat(), -y.toFloat()), androidx.compose.ui.graphics.Paint())
    return out
}
