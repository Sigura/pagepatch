package com.pagepatch

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

actual fun logWarning(message: String, error: Throwable?) {
    System.err.println("pagepatch: $message" + (error?.let { ": $it" } ?: ""))
}

@Composable
actual fun windowWidthDp(): Int = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp().value.toInt() }

@Composable
actual fun formatFileSize(bytes: Long): String = when {
    bytes < 1000 -> "$bytes B"
    bytes < 1_000_000 -> "%.1f kB".format(bytes / 1e3)
    bytes < 1_000_000_000 -> "%.1f MB".format(bytes / 1e6)
    else -> "%.2f GB".format(bytes / 1e9)
}

actual fun decodeImageFile(path: String): ImageBitmap? = try {
    decodeImageBytes(File(path).readBytes())
} catch (e: IOException) {
    null
}

actual fun imageFromArgb(pixels: IntArray, width: Int, height: Int): ImageBitmap {
    // An ARGB int written little-endian is B, G, R, A in memory.
    val bytes = ByteBuffer.allocate(pixels.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    bytes.asIntBuffer().put(pixels)
    val bitmap = Bitmap()
    bitmap.allocPixels(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.PREMUL))
    bitmap.installPixels(bytes.array())
    return bitmap.asComposeImageBitmap()
}

@Composable
actual fun windowHeightDp(): Int = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp().value.toInt() }

actual fun decodeImageBytes(bytes: ByteArray): ImageBitmap? = try {
    Image.makeFromEncoded(bytes).toComposeImageBitmap()
} catch (e: IllegalArgumentException) {
    // Skia's answer to bytes it can't decode.
    null
}

actual fun encodePng(image: ImageBitmap): ByteArray =
    Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)?.bytes ?: throw java.io.IOException("Skia could not encode a PNG")

@Composable
actual fun BackHandler(enabled: Boolean, onBack: () -> Unit) = Unit

@Composable
actual fun ReadingWindow(state: com.pagepatch.viewer.ViewerState) = Unit
