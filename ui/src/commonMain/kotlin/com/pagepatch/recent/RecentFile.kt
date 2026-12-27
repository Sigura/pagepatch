package com.pagepatch.recent

/** A recently opened file and where the reader left it. `available` is false once its URI grant has lapsed; `pages` is 0 when not known. */
data class RecentFile(val uri: String, val name: String, val lastPage: Int, val zoom: Double, val openedAt: Long, val available: Boolean = true, val pages: Int = 0, val bookmarks: List<Int> = emptyList())

/** The launcher's list, newest first, with a thumbnail per entry and the files this app saved itself. */
interface RecentList {
    fun list(): List<RecentFile>
    fun opened(uri: String, name: String, now: Long, pages: Int = 0)
    /** The entry's thumbnail, if one was saved. */
    fun thumbnail(uri: String): java.io.File?
    /** Stores a thumbnail for a listed entry; call off the main thread. */
    fun saveThumbnail(uri: String, png: ByteArray)
    fun find(uri: String): RecentFile?
    fun savePosition(uri: String, page: Int, zoom: Double)
    fun remove(uri: String)
    fun setBookmarks(uri: String, pages: List<Int>)
    fun clear()
    /** Notes a file this app saved, by its bytes. Call off the main thread. */
    fun savedHere(bytes: ByteArray)
    /** Whether these bytes are a file this app saved (see [savedHere]). Call off the main thread. */
    fun wasSavedHere(bytes: ByteArray): Boolean
}
