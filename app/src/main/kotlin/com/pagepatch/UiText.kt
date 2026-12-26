package com.pagepatch

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

/**
 * A message for the user from code that has no Context: a string resource with its arguments (a UiText argument
 * is resolved too), or text from elsewhere, such as an exception's message, shown as it is.
 */
class UiText private constructor(private val id: Int?, private val args: List<Any>, private val raw: String?) {
    fun text(context: Context): String =
        raw ?: context.getString(id!!, *args.map { if (it is UiText) it.text(context) else it }.toTypedArray())

    @Composable
    fun text(): String = text(LocalContext.current)

    companion object {
        fun res(id: Int, vararg args: Any) = UiText(id, args.toList(), null)
        fun raw(text: String) = UiText(null, emptyList(), text)
        /** The exception's message when it has one, else the resource. */
        fun of(message: String?, fallback: Int) = if (message != null) raw(message) else res(fallback)
    }
}
