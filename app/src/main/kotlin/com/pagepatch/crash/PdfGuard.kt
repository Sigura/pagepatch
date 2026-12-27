package com.pagepatch.crash

import android.util.Log
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/**
 * A broken PDF can crash PdfRenderer in native code, which no exception handler catches. As in Media Viewer, each
 * renderer call writes a small marker file first and deletes it after; a marker left at the next start names a file
 * that took the app down. Such files are listed and not rendered again: opening one shows a message with "Try
 * again", so there is no crash loop. The renderer reads a private copy whose path changes on every open, so a file
 * is known by the SHA-256 of the bytes it renders; a changed file is tried again.
 */
object PdfGuard : com.pagepatch.document.RenderGuard {
    private const val TAG = "PagePatch"
    private val next = AtomicLong()

    @Volatile private var dir: File? = null
    private var crashed: MutableSet<String>? = null
    private var nativeCrash: Boolean? = null

    /**
     * Called once from `Application.onCreate` (each call is a new start for the tests); touches no files.
     * [lastExitNativeCrash]: how the last process ended, where Android says (API 30+); a process that was killed
     * or swiped away leaves markers that blame nothing. Without a call, nothing is guarded.
     */
    @Synchronized
    fun init(filesDir: File, lastExitNativeCrash: Boolean? = null) {
        dir = File(filesDir, "pdf_guard")
        crashed = null
        nativeCrash = lastExitNativeCrash
    }

    /** The key the guard knows a file by. Reads all of [bytes]: off the main thread. */
    override fun key(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** The list, with markers left by the last process moved into it. Disk I/O: never on the main thread. */
    @Synchronized
    private fun list(): MutableSet<String> {
        crashed?.let { return it }
        val d = dir ?: return mutableSetOf<String>().also { crashed = it }
        val listFile = File(d, "crashed.txt")
        val set = read(listFile).toMutableSet()
        val markers = d.listFiles { f -> f.name.endsWith(".open") }.orEmpty()
        val open = markers.mapNotNull { m ->
            val key = try {
                m.readText().trim()
            } catch (e: IOException) {
                Log.w(TAG, "Can't read the PDF marker $m", e)
                ""
            }
            m.delete()
            key.takeIf { it.isNotEmpty() }
        }.distinct()
        if (open.isNotEmpty() && nativeCrash != false) {
            // One file open: it did it. Several (a page and thumbnails at once): each is only a suspect, and a file
            // is listed when it was open at a second such crash.
            val suspectFile = File(d, "suspects.txt")
            val suspects = (if (open.size > 1) read(suspectFile) else emptyList()).toMutableSet()
            for (key in open) {
                if (open.size == 1 || !suspects.add(key)) {
                    Log.w(TAG, "A PDF crashed the renderer last time: $key")
                    set += key
                    suspects -= key
                }
            }
            save(listFile, set)
            if (open.size > 1) save(suspectFile, suspects)
        }
        crashed = set
        return set
    }

    private fun read(f: File): List<String> = if (f.exists()) f.readLines().filter { it.isNotBlank() } else emptyList()

    private fun save(listFile: File, set: Set<String>) {
        try {
            listFile.parentFile?.mkdirs()
            listFile.writeText(set.joinToString("\n"))
        } catch (e: IOException) {
            Log.w(TAG, "Can't save the list of PDFs that crashed", e)
        }
    }

    override fun isCrashed(key: String): Boolean = key in list()

    /** Called by the crash handler: an uncaught Java exception says nothing about the PDFs being rendered. */
    fun clearMarkers() {
        dir?.listFiles { f -> f.name.endsWith(".open") }?.forEach { it.delete() }
    }

    /** "Try again" on the message. */
    @Synchronized
    override fun forget(key: String) {
        val set = list()
        if (set.remove(key)) dir?.let { save(File(it, "crashed.txt"), set) }
    }

    /** Runs [block], a renderer call on the file [key] names, with its marker on disk. */
    override fun <T> guard(key: String, block: () -> T): T {
        list()
        val d = dir ?: return block()
        val marker = File(d, "${next.incrementAndGet()}-${android.os.Process.myPid()}.open")
        try {
            d.mkdirs()
            marker.writeText(key)
        } catch (e: IOException) {
            Log.w(TAG, "Can't write the PDF marker", e)
        }
        try {
            return block()
        } finally {
            marker.delete()
        }
    }
}
