package com.pagepatch

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

/**
 * A message for the user from code outside composition: a string resource with its arguments (a UiText argument
 * is resolved too), or text from elsewhere, such as an exception's message, shown as it is.
 */
class UiText private constructor(private val id: StringResource?, private val args: List<Any>, private val raw: String?) {
    @Composable
    fun text(): String = raw ?: stringResource(id!!, *args.map { if (it is UiText) it.text() else it }.toTypedArray())

    suspend fun load(): String = raw ?: getString(id!!, *args.map { if (it is UiText) it.load() else it }.toTypedArray())

    companion object {
        fun res(id: StringResource, vararg args: Any) = UiText(id, args.toList(), null)
        fun raw(text: String) = UiText(null, emptyList(), text)
        /** The exception's message when it has one, else the resource. */
        fun of(message: String?, fallback: StringResource) = if (message != null) raw(message) else res(fallback)
    }
}
