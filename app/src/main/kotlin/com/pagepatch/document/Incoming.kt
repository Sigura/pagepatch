package com.pagepatch.document

import android.content.Intent
import android.net.Uri
import android.os.Build

enum class Mode { VIEW, EDIT }

/** What an intent hands the app, per the intent table of the brief. */
sealed interface Incoming {
    class Open(val uri: Uri, val mode: Mode, val writable: Boolean) : Incoming
    /** Merge & Pages with the PDFs in the order received; `skipped` other files were left out. */
    class Merge(val uris: List<Uri>, val skipped: Int) : Incoming
    /** The app icon's shortcuts: the file picker, or the picker for Merge & Pages. */
    data object PickFile : Incoming
    data object PickForMerge : Incoming
}

const val ACTION_OPEN_FILE = "com.pagepatch.action.OPEN_FILE"
const val ACTION_MERGE = "com.pagepatch.action.MERGE"

private const val PDF = "application/pdf"

/** A PDF by its type, or by a `.pdf` path when the type is missing or `application/octet-stream`. */
fun isPdf(type: String?, uri: Uri): Boolean = when (type?.lowercase()) {
    PDF -> true
    null, "", "application/octet-stream" -> uri.path?.lowercase()?.endsWith(".pdf") == true
    else -> false
}

@Suppress("DEPRECATION")
private fun Intent.stream(): Uri? =
    if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else getParcelableExtra(Intent.EXTRA_STREAM)

@Suppress("DEPRECATION")
private fun Intent.streams(): List<Uri> {
    val extra = if (Build.VERSION.SDK_INT >= 33) getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else getParcelableArrayListExtra(Intent.EXTRA_STREAM)
    if (!extra.isNullOrEmpty()) return extra
    val clip = clipData ?: return emptyList()
    return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
}

/**
 * The file an intent opens, or null for the launcher (and for intents without a usable PDF). `typeOf` is the
 * provider's type for a URI, which tells PDFs apart in `ACTION_SEND_MULTIPLE`.
 */
fun parseIntent(intent: Intent, typeOf: (Uri) -> String?): Incoming? {
    val writable = intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0
    return when (intent.action) {
        Intent.ACTION_VIEW, Intent.ACTION_EDIT -> {
            val uri = intent.data ?: return null
            if (!isPdf(intent.type, uri)) return null
            Incoming.Open(uri, if (intent.action == Intent.ACTION_EDIT) Mode.EDIT else Mode.VIEW, writable)
        }
        Intent.ACTION_SEND -> {
            val uri = intent.stream() ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri ?: return null
            if (!isPdf(intent.type, uri)) return null
            Incoming.Open(uri, Mode.EDIT, writable)
        }
        Intent.ACTION_SEND_MULTIPLE -> {
            val all = intent.streams()
            val pdfs = all.filter { isPdf(if (intent.type?.lowercase() == PDF) PDF else typeOf(it), it) }
            if (pdfs.isEmpty()) null else Incoming.Merge(pdfs, all.size - pdfs.size)
        }
        ACTION_OPEN_FILE -> Incoming.PickFile
        ACTION_MERGE -> Incoming.PickForMerge
        else -> null
    }
}
