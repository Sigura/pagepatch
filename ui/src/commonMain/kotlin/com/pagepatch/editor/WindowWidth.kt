package com.pagepatch.editor

import androidx.compose.runtime.Composable
import com.pagepatch.windowWidthDp

/** Window width classes of the brief: side panels from 840 dp, bottom sheets below. */
val expandedWindow: Boolean @Composable get() = windowWidthDp() >= 840
