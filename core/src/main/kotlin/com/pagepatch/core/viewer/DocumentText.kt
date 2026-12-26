package com.pagepatch.core.viewer

import com.pagepatch.core.model.FontCache
import com.pagepatch.core.pdf.PdfDocument

/** A find result: the page and the matched range of its text. */
class SearchHit(val pageIndex: Int, val range: TextRange)

/**
 * Page texts of a document, extracted only when asked for and kept in a small cache, so that opening a large
 * file or stepping through find results does not analyse every page. Safe to call from several threads.
 */
class DocumentText(private val doc: PdfDocument, private val maxCached: Int = 32) {
    private val fonts = FontCache()
    private val cache = object : LinkedHashMap<Int, PageText>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, PageText>?) = size > maxCached
    }

    val pageCount: Int get() = doc.pages().size

    /** Number of pages extracted so far, cache misses only. */
    @Volatile var extractCount = 0
        private set

    @Synchronized
    fun page(pageIndex: Int, checkCancel: () -> Unit = {}): PageText = cache[pageIndex] ?: PageText.extract(doc, pageIndex, fonts, checkCancel).also {
        extractCount++
        cache[pageIndex] = it
    }

    /**
     * The first match after `afterOffset` on `fromPage` (or before it when `backward`), then on the following
     * pages, wrapping around the document once. Pages are extracted one at a time, only as far as needed.
     */
    fun findNext(
        query: String,
        fromPage: Int,
        afterOffset: Int = -1,
        backward: Boolean = false,
        matchCase: Boolean = false,
        matchDiacritics: Boolean = false,
        checkCancel: () -> Unit = {},
    ): SearchHit? {
        val n = pageCount
        if (n == 0) return null
        var startHits: List<TextRange>? = null
        for (step in 0..n) {
            checkCancel()
            val p = Math.floorMod(if (backward) fromPage - step else fromPage + step, n)
            // The wrap ends on the start page again: reuse its hits rather than extract it a second time.
            val hits = if (step == n) startHits!! else page(p, checkCancel).find(query, matchCase, matchDiacritics)
            if (step == 0) startHits = hits
            val hit = when {
                step == 0 && !backward -> hits.firstOrNull { it.start > afterOffset }
                step == 0 -> hits.lastOrNull { afterOffset < 0 || it.start < afterOffset }
                step == n && !backward -> hits.firstOrNull { it.start <= afterOffset }
                step == n -> hits.lastOrNull { it.start >= afterOffset }
                backward -> hits.lastOrNull()
                else -> hits.firstOrNull()
            }
            if (hit != null) return SearchHit(p, hit)
        }
        return null
    }

    /** Every match, page by page from the first; `onPage` gets each page's matches as soon as they are known. */
    fun findAll(
        query: String,
        matchCase: Boolean = false,
        matchDiacritics: Boolean = false,
        checkCancel: () -> Unit = {},
        onPage: (pageIndex: Int, hits: List<TextRange>) -> Unit,
    ) {
        for (p in 0 until pageCount) {
            checkCancel()
            onPage(p, page(p, checkCancel).find(query, matchCase, matchDiacritics))
        }
    }
}
