package com.pagepatch.desktop

import com.pagepatch.core.json.Json
import com.pagepatch.logWarning
import com.pagepatch.recent.RecentFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * The launcher's list, newest first, in `<dir>/recent.json`, with one PNG thumbnail per entry in `<dir>/thumbs/`.
 * An entry's `uri` is the file's absolute path; `available` is false once the file is gone.
 */
class RecentStore(private val dir: File, private val max: Int = 30) {
    private val file = File(dir, "recent.json")
    private val thumbDir = File(dir, "thumbs")

    fun list(): List<RecentFile> = read().map { it.copy(available = File(it.uri).isFile) }

    fun find(path: String): RecentFile? = read().firstOrNull { it.uri == path }

    fun opened(path: String, name: String, now: Long, pages: Int) {
        val old = find(path)
        write(listOf(RecentFile(path, name, old?.lastPage ?: 0, old?.zoom ?: 1.0, now, pages = pages, bookmarks = old?.bookmarks.orEmpty())) + read().filter { it.uri != path })
    }

    fun savePosition(path: String, page: Int, zoom: Double) = write(read().map { if (it.uri == path) it.copy(lastPage = page, zoom = zoom) else it })

    fun setBookmarks(path: String, pages: List<Int>) = write(read().map { if (it.uri == path) it.copy(bookmarks = pages.distinct().sorted()) else it })

    fun remove(path: String) = write(read().filter { it.uri != path })

    fun clear() = write(emptyList())

    fun thumbnail(path: String): File? = thumbFile(path).takeIf { it.exists() }

    /** Stores a thumbnail for a listed entry; call off the main thread. */
    fun saveThumbnail(path: String, png: ByteArray) {
        if (read().none { it.uri == path }) return
        val f = thumbFile(path)
        thumbDir.mkdirs()
        val tmp = File.createTempFile("thumb", ".tmp", thumbDir)
        tmp.writeBytes(png)
        if (!tmp.renameTo(f)) throw IOException("Could not store the thumbnail $f")
    }

    private fun thumbFile(path: String): File {
        val hash = MessageDigest.getInstance("SHA-1").digest(path.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(thumbDir, "$hash.png")
    }

    private fun read(): List<RecentFile> {
        if (!file.exists()) return emptyList()
        val items = try {
            Json.parse(file.readText()).arr
        } catch (e: IOException) {
            logWarning("Can't read $file", e)
            return emptyList()
        } catch (e: IllegalArgumentException) {
            // A list cut short by a crash mid-write starts over instead of keeping the app from starting.
            logWarning("Can't read $file", e)
            return emptyList()
        }
        return items.map { j ->
            val o = j.obj
            RecentFile(
                o.getValue("uri").str, o.getValue("name").str, o.getValue("page").num.toInt(), o.getValue("zoom").num, o.getValue("at").num.toLong(),
                pages = o["pages"]?.num?.toInt() ?: 0, bookmarks = o["marks"]?.arr?.map { it.num.toInt() }.orEmpty(),
            )
        }
    }

    private fun write(items: List<RecentFile>) {
        val kept = items.take(max)
        val dropped = read().map { it.uri }.toSet() - kept.map { it.uri }.toSet()
        val json = Json.Arr(
            kept.map { r ->
                Json.obj(
                    "uri" to Json.Str(r.uri), "name" to Json.Str(r.name), "page" to Json.Num(r.lastPage.toDouble()), "zoom" to Json.Num(r.zoom),
                    "at" to Json.Num(r.openedAt.toDouble()), "pages" to Json.Num(r.pages.toDouble()), "marks" to Json.Arr(r.bookmarks.map { Json.Num(it.toDouble()) }),
                )
            },
        )
        dir.mkdirs()
        val tmp = File.createTempFile("recent", ".tmp", dir)
        tmp.writeText(json.stringify())
        if (!tmp.renameTo(file)) throw IOException("Could not write $file")
        for (path in dropped) thumbFile(path).delete()
    }

    companion object {
        /** `$XDG_DATA_HOME/pagepatch`, by default `~/.local/share/pagepatch`. */
        fun defaultDir(): File {
            val data = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: (System.getProperty("user.home") + "/.local/share")
            return File(data, "pagepatch")
        }
    }
}
