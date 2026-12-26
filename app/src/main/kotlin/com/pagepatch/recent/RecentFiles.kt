package com.pagepatch.recent

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** A recently opened file and where the reader left it. `available` is false once its URI grant has lapsed; `pages` is 0 when not known. */
data class RecentFile(val uri: String, val name: String, val lastPage: Int, val zoom: Double, val openedAt: Long, val available: Boolean = true, val pages: Int = 0)

/**
 * The launcher's list, newest first, kept in SharedPreferences. `grantedUris` gives the URIs the app still
 * holds a persisted read grant for (ContentResolver.getPersistedUriPermissions in the app).
 */
class RecentFiles(
    private val prefs: SharedPreferences,
    private val grantedUris: () -> Set<String>,
    private val max: Int = 30,
    /** Where thumbnails are kept, one PNG per entry; null keeps none. */
    private val thumbDir: File? = null,
) {
    fun list(): List<RecentFile> {
        val granted = grantedUris()
        return read().map { it.copy(available = it.uri in granted) }
    }

    fun opened(uri: String, name: String, now: Long, pages: Int = 0) {
        val old = read().firstOrNull { it.uri == uri }
        write(listOf(RecentFile(uri, name, old?.lastPage ?: 0, old?.zoom ?: 1.0, now, pages = if (pages > 0) pages else old?.pages ?: 0)) + read().filter { it.uri != uri })
    }

    /** The entry's thumbnail, if one was saved. */
    fun thumbnail(uri: String): File? = thumbFile(uri)?.takeIf { it.exists() }

    /** Stores a thumbnail for a listed entry; call off the main thread. */
    fun saveThumbnail(uri: String, png: ByteArray) {
        val f = thumbFile(uri) ?: return
        if (read().none { it.uri == uri }) return
        f.parentFile?.mkdirs()
        val tmp = File.createTempFile("thumb", ".tmp", f.parentFile)
        tmp.writeBytes(png)
        if (!tmp.renameTo(f)) throw IOException("Could not store the thumbnail $f")
    }

    private fun thumbFile(uri: String): File? {
        val dir = thumbDir ?: return null
        val hash = MessageDigest.getInstance("SHA-1").digest(uri.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "$hash.png")
    }

    fun find(uri: String): RecentFile? = read().firstOrNull { it.uri == uri }

    fun savePosition(uri: String, page: Int, zoom: Double) {
        write(read().map { if (it.uri == uri) it.copy(lastPage = page, zoom = zoom) else it })
    }

    fun remove(uri: String) = write(read().filter { it.uri != uri })

    private fun read(): List<RecentFile> {
        val arr = JSONArray(prefs.getString(KEY, "[]"))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            RecentFile(o.getString("uri"), o.getString("name"), o.getInt("page"), o.getDouble("zoom"), o.getLong("at"), pages = o.optInt("pages", 0))
        }
    }

    private fun write(items: List<RecentFile>) {
        val arr = JSONArray()
        val kept = items.take(max)
        for (r in kept) {
            arr.put(JSONObject().put("uri", r.uri).put("name", r.name).put("page", r.lastPage).put("zoom", r.zoom).put("at", r.openedAt).put("pages", r.pages))
        }
        val dropped = read().map { it.uri }.toSet() - kept.map { it.uri }.toSet()
        prefs.edit().putString(KEY, arr.toString()).apply()
        for (uri in dropped) thumbFile(uri)?.delete()
    }

    private companion object {
        const val KEY = "recent"
    }
}
