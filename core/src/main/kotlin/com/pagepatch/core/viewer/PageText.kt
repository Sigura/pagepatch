package com.pagepatch.core.viewer

import com.pagepatch.core.Rect
import com.pagepatch.core.jsHypot
import com.pagepatch.core.apply
import com.pagepatch.core.invert
import com.pagepatch.core.model.FontCache
import com.pagepatch.core.model.RunInternal
import com.pagepatch.core.model.interpretPage
import com.pagepatch.core.model.pageContentBytes
import com.pagepatch.core.mul
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.rectFromPoints
import java.text.Normalizer
import java.util.Locale

/** Four corners in user space: baseline start, baseline end, then the top edge from end back to start. */
class Quad(val points: DoubleArray) {
    val bounds: Rect get() = rectFromPoints(listOf(points.copyOfRange(0, 2), points.copyOfRange(2, 4), points.copyOfRange(4, 6), points.copyOfRange(6, 8)))
}

/** A line of text: chars `start until end` of the page text; origin, width and size in user space. */
class TextLine(val start: Int, val end: Int, val origin: DoubleArray, val width: Double, val size: Double, val angle: Double)

/** Chars `start until end` of the page text and one quad for each run they cover. */
class TextRange(val start: Int, val end: Int, val text: String, val quads: List<Quad>)

private class Glyph(val run: RunInternal, val x0: Double, val x1: Double)

/**
 * The text of one page in content order, from the interpreter's runs: lines are joined with "\n", and a
 * space is added where a gap on a line has none. Every char that comes from a glyph knows its glyph box.
 */
class PageText private constructor(
    val pageIndex: Int,
    val text: String,
    val lines: List<TextLine>,
    private val glyphs: List<Glyph>,
    /** Glyph index of each char of `text`; -1 for the separators added between runs. */
    private val charGlyph: IntArray,
) {
    fun range(start: Int, end: Int): TextRange {
        val s = start.coerceIn(0, text.length)
        val e = end.coerceIn(s, text.length)
        val quads = ArrayList<Quad>()
        var first = -1
        var last = -1
        fun flush() {
            if (first >= 0) quads.add(quad(glyphs[first].run, glyphs[first].x0, glyphs[last].x1))
            first = -1
        }
        for (i in s until e) {
            val g = charGlyph[i]
            if (g < 0 || g == last) continue
            if (first >= 0 && glyphs[g].run !== glyphs[first].run) flush()
            if (first < 0) first = g
            last = g
        }
        flush()
        return TextRange(s, e, text.substring(s, e), quads)
    }

    /**
     * Matches of `query` in reading order. Runs of white space, line breaks included, match any white space;
     * by default case and diacritics are ignored (NFD, combining marks dropped), as in pdf.js's find bar.
     */
    fun find(query: String, matchCase: Boolean = false, matchDiacritics: Boolean = false): List<TextRange> {
        val needle = fold(query, matchCase, matchDiacritics).text.trim()
        if (needle.isEmpty()) return emptyList()
        val hay = fold(text, matchCase, matchDiacritics)
        val out = ArrayList<TextRange>()
        var from = 0
        while (true) {
            val at = hay.text.indexOf(needle, from)
            if (at < 0) break
            out.add(range(hay.start[at], hay.end[at + needle.length - 1]))
            from = at + needle.length
        }
        return out
    }

    /** Caret offset in `text` nearest to a point in user space: before or after the closest glyph. */
    fun offsetAt(x: Double, y: Double): Int? {
        var best = -1
        var bestDist = Double.POSITIVE_INFINITY
        var after = false
        for ((ci, gi) in charGlyph.withIndex()) {
            if (gi < 0 || (ci > 0 && charGlyph[ci - 1] == gi)) continue
            val g = glyphs[gi]
            val p = local(g.run, x, y) ?: continue
            val dx = if (p[0] < g.x0) g.x0 - p[0] else if (p[0] > g.x1) p[0] - g.x1 else 0.0
            val (lo, hi) = vertical(g.run)
            val dy = if (p[1] < lo) lo - p[1] else if (p[1] > hi) p[1] - hi else 0.0
            // Distances in text space are scaled to user space by the font size.
            val d = jsHypot(dx, dy) * g.run.userSize / g.run.state.size.coerceAtLeast(1e-9)
            if (d < bestDist) {
                bestDist = d
                best = ci
                after = p[0] > (g.x0 + g.x1) / 2
            }
        }
        if (best < 0) return null
        if (!after) return best
        var end = best
        while (end < charGlyph.size && charGlyph[end] == charGlyph[best]) end++
        return end
    }

    /** The word around a caret offset: letters, digits and marks on either side; empty when there is none. */
    fun wordAt(offset: Int): IntRange {
        fun isWord(i: Int) = i in text.indices && text[i].let { it.isLetterOrDigit() || Character.getType(it) == Character.NON_SPACING_MARK.toInt() }
        var s = offset.coerceIn(0, text.length)
        if (!isWord(s) && isWord(s - 1)) s--
        if (!isWord(s)) return IntRange.EMPTY
        var e = s
        while (isWord(s - 1)) s--
        while (isWord(e + 1)) e++
        return s..e
    }

    private fun vertical(r: RunInternal): Pair<Double, Double> {
        val fs = r.state.size
        return (r.font.descent / 1000 * fs + r.state.rise) to (r.font.ascent / 1000 * fs + r.state.rise)
    }

    /** A point in the run's text space (before Tm's own translation of the run start), or null if degenerate. */
    private fun local(r: RunInternal, x: Double, y: Double): DoubleArray? {
        val inv = invert(mul(r.tm, r.ctm)) ?: return null
        return apply(inv, x, y)
    }

    private fun quad(r: RunInternal, x0: Double, x1: Double): Quad {
        val m = mul(r.tm, r.ctm)
        val (lo, hi) = vertical(r)
        return Quad(apply(m, x0, lo) + apply(m, x1, lo) + apply(m, x1, hi) + apply(m, x0, hi))
    }

    private class Folded(val text: String, val start: IntArray, val end: IntArray)

    private fun fold(s: String, matchCase: Boolean, matchDiacritics: Boolean): Folded {
        val sb = StringBuilder()
        val start = ArrayList<Int>()
        val end = ArrayList<Int>()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val n = Character.charCount(cp)
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                if (sb.isEmpty() || sb.last() != ' ') { sb.append(' '); start.add(i); end.add(i + n) } else end[end.size - 1] = i + n
            } else {
                var f = String(Character.toChars(cp))
                if (!matchDiacritics) f = DIACRITICS.replace(Normalizer.normalize(f, Normalizer.Form.NFD), "")
                if (!matchCase) f = f.lowercase(Locale.ROOT)
                for (c in f) { sb.append(c); start.add(i); end.add(i + n) }
            }
            i += n
        }
        return Folded(sb.toString(), start.toIntArray(), end.toIntArray())
    }

    companion object {
        private val DIACRITICS = Regex("\\p{Mn}+")

        /** Interprets the page; `checkCancel` throws to cancel. */
        fun extract(doc: PdfDocument, pageIndex: Int, fonts: FontCache, checkCancel: () -> Unit = {}): PageText {
            val page = doc.page(pageIndex)
            val runs = interpretPage(doc.context, pageIndex, pageContentBytes(page), page.node.resources(), fonts, checkCancel).runs
            return fromRuns(pageIndex, runs.filter { it.codes.isNotEmpty() })
        }

        private fun fromRuns(pageIndex: Int, runs: List<RunInternal>): PageText {
            val sb = StringBuilder()
            val charGlyph = ArrayList<Int>()
            val glyphs = ArrayList<Glyph>()
            val lines = ArrayList<TextLine>()
            var lineStart = 0
            var lineFirst: RunInternal? = null
            var prev: RunInternal? = null
            fun endLine() {
                val first = lineFirst ?: return
                val last = prev!!
                val dx = last.end[0] - first.origin[0]
                val dy = last.end[1] - first.origin[1]
                lines.add(TextLine(lineStart, sb.length, first.origin, dx * Math.cos(first.angle) + dy * Math.sin(first.angle), first.userSize, first.angle))
            }
            for (r in runs) {
                val p = prev
                if (p != null) {
                    when (separator(p, r)) {
                        '\n' -> { endLine(); sb.append('\n'); charGlyph.add(-1); lineStart = sb.length; lineFirst = null }
                        ' ' -> if (sb.isNotEmpty() && !sb.last().isWhitespace() && r.text.firstOrNull()?.isWhitespace() != true) { sb.append(' '); charGlyph.add(-1) }
                    }
                }
                if (lineFirst == null) lineFirst = r
                for ((i, g) in r.codes.withIndex()) {
                    val x0 = r.glyphX[i]
                    val x1 = if (i + 1 < r.glyphX.size) r.glyphX[i + 1] else r.advance
                    glyphs.add(Glyph(r, x0, x1))
                    for (c in g.unicode) { sb.append(c); charGlyph.add(glyphs.size - 1) }
                }
                prev = r
            }
            endLine()
            return PageText(pageIndex, sb.toString(), lines, glyphs, charGlyph.toIntArray())
        }

        /** '\n' when `next` starts a new line after `prev`, ' ' when it continues it after a gap, null otherwise. */
        private fun separator(prev: RunInternal, next: RunInternal): Char? {
            val size = minOf(prev.userSize, next.userSize).coerceAtLeast(1e-9)
            if (Math.abs(next.angle - prev.angle) > 0.01) return '\n'
            val dx = next.origin[0] - prev.end[0]
            val dy = next.origin[1] - prev.end[1]
            val along = dx * Math.cos(prev.angle) + dy * Math.sin(prev.angle)
            val across = -dx * Math.sin(prev.angle) + dy * Math.cos(prev.angle)
            return when {
                Math.abs(across) > size / 2 || along < -size -> '\n'
                along > size * 0.1 -> ' '
                else -> null
            }
        }
    }
}
