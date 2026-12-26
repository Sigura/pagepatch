package com.pagepatch.document

import java.io.InputStream
import java.io.OutputStream

/** The files behind the URIs the app was given (a ContentResolver in the app). */
interface UriAccess {
    /** The size in bytes, or null when the provider doesn't say. */
    fun size(uri: String): Long?
    fun openInput(uri: String): InputStream
    /** Opens the file for writing from its start, truncating it. */
    fun openOutput(uri: String): OutputStream
    /** The app holds a lasting write grant for the file (a temporary one comes with the intent). */
    fun canWrite(uri: String): Boolean
}
