package com.pagepatch

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.pagepatch.viewer.BARS_AUTO_HIDE_MS
import com.pagepatch.viewer.ViewerState
import kotlinx.coroutines.delay

actual fun logWarning(message: String, error: Throwable?) {
    Log.w("Pagepatch", message, error)
}

@Composable
actual fun windowWidthDp(): Int = LocalConfiguration.current.screenWidthDp

@Composable
actual fun formatFileSize(bytes: Long): String = android.text.format.Formatter.formatFileSize(LocalContext.current, bytes)

actual fun decodeImageFile(path: String): ImageBitmap? = BitmapFactory.decodeFile(path)?.asImageBitmap()

actual fun imageFromArgb(pixels: IntArray, width: Int, height: Int): ImageBitmap =
    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { setPixels(pixels, 0, width, 0, 0, width, height) }.asImageBitmap()


@Composable
actual fun windowHeightDp(): Int = LocalConfiguration.current.screenHeightDp

actual fun decodeImageBytes(bytes: ByteArray): ImageBitmap? = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()

actual fun encodePng(image: ImageBitmap): ByteArray =
    java.io.ByteArrayOutputStream().also { image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

@Composable
actual fun BackHandler(enabled: Boolean, onBack: () -> Unit) = androidx.activity.compose.BackHandler(enabled, onBack)

@Composable
actual fun ReadingWindow(state: ViewerState) {
    // Reading a page takes longer than the screen timeout.
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    ImmersiveBars(state)
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

/**
 * Immersive reading: the system bars follow the app bars. With the default behaviour an edge swipe shows the
 * system bars for good (a transient swipe would leave the insets unchanged, so the app could not tell), and the
 * app bars then come back with them and hide again after BARS_AUTO_HIDE_MS.
 */
@Composable
private fun ImmersiveBars(state: ViewerState) {
    val show = state.showBars
    val view = LocalView.current
    val density = LocalDensity.current
    val insets = WindowInsets.systemBars
    val dir = LocalLayoutDirection.current
    val visible = insets.getTop(density) > 0 || insets.getBottom(density) > 0 || insets.getLeft(density, dir) > 0 || insets.getRight(density, dir) > 0
    LaunchedEffect(visible) { if (visible && !state.showBars) state.systemBarsRevealed() }
    LaunchedEffect(state.barsRevealed) {
        if (state.barsRevealed) {
            delay(BARS_AUTO_HIDE_MS)
            state.autoHideBars()
        }
    }
    val window = view.context.activity()?.window ?: return
    val controller = remember(window, view) { WindowCompat.getInsetsController(window, view) }
    LaunchedEffect(show) {
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        if (show) controller.show(WindowInsetsCompat.Type.systemBars()) else controller.hide(WindowInsetsCompat.Type.systemBars())
    }
    DisposableEffect(controller) { onDispose { controller.show(WindowInsetsCompat.Type.systemBars()) } }
}

