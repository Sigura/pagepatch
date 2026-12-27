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
