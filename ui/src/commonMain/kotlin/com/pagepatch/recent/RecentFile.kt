package com.pagepatch.recent

/** A recently opened file and where the reader left it. `available` is false once its URI grant has lapsed; `pages` is 0 when not known. */
data class RecentFile(val uri: String, val name: String, val lastPage: Int, val zoom: Double, val openedAt: Long, val available: Boolean = true, val pages: Int = 0, val bookmarks: List<Int> = emptyList())
