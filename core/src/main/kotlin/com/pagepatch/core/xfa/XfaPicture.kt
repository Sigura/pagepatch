package com.pagepatch.core.xfa

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DateTimeException
import java.time.LocalDate
import java.time.temporal.IsoFields
import java.util.Locale

/** A locale's calendar names, patterns and symbols, as a localeSet packet gives them. */
class XfaLocale(
    val name: String,
    val months: List<String>,
    val monthsAbbr: List<String>,
    val days: List<String>,
    val daysAbbr: List<String>,
    val meridiems: List<String>,
    val eras: List<String>,
    val datePatterns: Map<String, String>,
    val timePatterns: Map<String, String>,
    val numberPatterns: Map<String, String>,
    val decimal: String,
    val grouping: String,
    val minus: String,
    val percent: String,
    val currency: String,
)

/** en_US as Designer writes it into a form's localeSet: used when the form has no table for the locale. */
val XFA_EN_US = XfaLocale(
    "en_US",
    listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"),
    listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"),
    listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"),
    listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"),
    listOf("AM", "PM"),
    listOf("BC", "AD"),
    mapOf("full" to "EEEE, MMMM D, YYYY", "long" to "MMMM D, YYYY", "med" to "MMM D, YYYY", "short" to "M/D/YY"),
    mapOf("full" to "h:MM:SS A Z", "long" to "h:MM:SS A Z", "med" to "h:MM:SS A", "short" to "h:MM A"),
    mapOf("numeric" to "z,zzz,zzz,zz9.zzz", "currency" to "\$z,zzz,zzz,zz9.99|(\$z,zzz,zzz,zz9.99)", "percent" to "z,zzz,zzz,zz9%"),
    ".", ",", "-", "%", "$",
)

/**
 * The locales of a form: its localeSet's, then en_US. A locale the form names but has no table for is looked up as
 * en_US and listed in [missing].
 */
class XfaLocales(private val byName: Map<String, XfaLocale>) {
    val missing = LinkedHashSet<String>()

    operator fun get(name: String?): XfaLocale {
        val n = name?.trim()?.replace('-', '_')
        val fallback = byName["en_US"] ?: XFA_EN_US
        if (n.isNullOrEmpty() || n == "ambient") return fallback
        byName[n]?.let { return it }
        if (n != "en_US") missing.add(n)
        return fallback
    }
}

/** The locales of the document's localeSet packet (see [XfaLocales]). */
fun xfaLocales(doc: XfaDocument): XfaLocales {
    val out = LinkedHashMap<String, XfaLocale>()
    for (l in doc.localeSet?.children("locale").orEmpty()) {
        val name = l.attr("name")?.trim()?.takeUnless { it.isEmpty() } ?: continue
        val cal = l.children("calendarSymbols").firstOrNull { it.attr("name").let { n -> n == null || n == "gregorian" } }
        fun names(tag: String, abbr: Boolean, base: List<String>): List<String> =
            cal?.children("${tag}Names")?.firstOrNull { (it.attr("abbr")?.trim() == "1") == abbr }?.children(tag)?.map { it.text() }
                ?.takeIf { it.size == base.size } ?: base
        fun named(group: String, tag: String, base: Map<String, String>): Map<String, String> {
            val m = l.child(group)?.children(tag)?.mapNotNull { p -> p.attr("name")?.let { it to p.text() } }?.toMap().orEmpty()
            return base + m
        }
        fun symbol(group: String, tag: String, key: String, base: String) =
            l.child(group)?.children(tag)?.firstOrNull { it.attr("name") == key }?.text()?.takeUnless { it.isEmpty() } ?: base
        val en = XFA_EN_US
        out[name] = XfaLocale(
            name,
            names("month", false, en.months), names("month", true, en.monthsAbbr),
            names("day", false, en.days), names("day", true, en.daysAbbr),
            names("meridiem", false, en.meridiems), names("era", false, en.eras),
            named("datePatterns", "datePattern", en.datePatterns), named("timePatterns", "timePattern", en.timePatterns),
            named("numberPatterns", "numberPattern", en.numberPatterns),
            symbol("numberSymbols", "numberSymbol", "decimal", en.decimal), symbol("numberSymbols", "numberSymbol", "grouping", en.grouping),
            symbol("numberSymbols", "numberSymbol", "minus", en.minus), symbol("numberSymbols", "numberSymbol", "percent", en.percent),
            symbol("currencySymbols", "currencySymbol", "symbol", en.currency),
        )
    }
    return XfaLocales(out)
}

/** What a picture without a category (`MMM D, YYYY`) formats: the field's kind of value. */
enum class XfaValueKind { DATE, TIME, DATETIME, NUM, TEXT }

private sealed class Part {
    class Literal(val text: String) : Part()
    class Clause(val category: String, val sub: String?, val locale: String?, val pattern: String) : Part()
}

private val CLAUSE = Regex("(date|time|num|text|null|zero)(\\.[A-Za-z]+)?(\\(([^)]*)\\))?\\{")

// Splits at top-level '|', outside braces and quotes.
private fun alternatives(s: String): List<String> {
    val out = ArrayList<String>()
    var depth = 0
    var quoted = false
    var start = 0
    for ((i, c) in s.withIndex()) when {
        c == '\'' -> quoted = !quoted
        quoted -> {}
        c == '{' -> depth++
        c == '}' -> if (depth > 0) depth--
        c == '|' && depth == 0 -> { out.add(s.substring(start, i)); start = i + 1 }
    }
    out.add(s.substring(start))
    return out
}

// One alternative: a bare pattern, or clauses (date{…}time{…} for a date and time) with literal text between them.
private fun parts(alt: String): List<Part>? {
    if (CLAUSE.matchAt(alt, 0) == null) return listOf(Part.Clause("", null, null, alt))
    val out = ArrayList<Part>()
    var i = 0
    while (i < alt.length) {
        val m = CLAUSE.matchAt(alt, i)
        if (m == null) {
            val next = CLAUSE.find(alt, i)?.range?.first ?: alt.length
            out.add(Part.Literal(alt.substring(i, next)))
            i = next
            continue
        }
        var j = m.range.last + 1
        var quoted = false
        while (j < alt.length && (quoted || alt[j] != '}')) { if (alt[j] == '\'') quoted = !quoted; j++ }
        if (j >= alt.length) return null
        out.add(Part.Clause(m.groupValues[1], m.groupValues[2].removePrefix(".").ifEmpty { null }, m.groupValues[4].ifEmpty { null }, alt.substring(m.range.last + 1, j)))
        i = j + 1
    }
    return out
}

private class Token(val symbol: String?, val literal: String)

private val DATE_RUNS = setOf("D", "DD", "J", "JJJ", "M", "MM", "MMM", "MMMM", "E", "EEE", "EEEE", "YY", "YYYY", "G", "WW")
private val TIME_RUNS = setOf("h", "hh", "K", "KK", "H", "HH", "k", "kk", "M", "MM", "S", "SS", "FFF", "A")
private val NUM_SYMBOLS = setOf('9', 'z', 'Z', 's', 'S', '$', ',', '.', 'V', 'v', '(', ')', '%')
private val TEXT_SYMBOLS = setOf('A', 'X', 'O', '0', '9')

// A pattern's symbols and literals; quoted text ('' is a quote) is literal. Null where a run of symbol letters isn't one.
private fun tokens(pattern: String, kind: XfaValueKind): List<Token>? {
    val out = ArrayList<Token>()
    var i = 0
    val letters = when (kind) {
        XfaValueKind.DATE -> "DJMEYGW"
        XfaValueKind.TIME -> "hKHkMSFAZz"
        else -> ""
    }
    while (i < pattern.length) {
        val c = pattern[i]
        if (c == '\'') {
            if (i + 1 < pattern.length && pattern[i + 1] == '\'') { out.add(Token(null, "'")); i += 2; continue }
            val sb = StringBuilder()
            var j = i + 1
            while (j < pattern.length) {
                if (pattern[j] == '\'') { if (j + 1 < pattern.length && pattern[j + 1] == '\'') { sb.append('\''); j += 2; continue } else break }
                sb.append(pattern[j]); j++
            }
            out.add(Token(null, sb.toString()))
            i = j + 1
            continue
        }
        when (kind) {
            XfaValueKind.DATE, XfaValueKind.TIME -> if (c in letters) {
                var j = i
                while (j < pattern.length && pattern[j] == c) j++
                val run = pattern.substring(i, j)
                if (run !in (if (kind == XfaValueKind.DATE) DATE_RUNS else TIME_RUNS)) return null
                out.add(Token(run, ""))
                i = j
                continue
            }
            XfaValueKind.NUM -> {
                val two = pattern.substring(i, minOf(i + 2, pattern.length))
                if (two in setOf("CR", "cr", "DB", "db")) { out.add(Token(two, "")); i += 2; continue }
                if (c in NUM_SYMBOLS) { out.add(Token(c.toString(), "")); i++; continue }
            }
            XfaValueKind.TEXT -> if (c in TEXT_SYMBOLS) { out.add(Token(c.toString(), "")); i++; continue }
            XfaValueKind.DATETIME -> return null
        }
        out.add(Token(null, c.toString()))
        i++
    }
    return out
}

private fun kindOf(category: String, default: XfaValueKind?): XfaValueKind? = when (category) {
    "date" -> XfaValueKind.DATE
    "time" -> XfaValueKind.TIME
    "num" -> XfaValueKind.NUM
    "text" -> XfaValueKind.TEXT
    else -> default
}

// The patterns a clause stands for: its own, or the locale's (date{}, date.long{}, num.currency{}…), with their alternatives.
private fun patterns(c: Part.Clause, kind: XfaValueKind, locale: XfaLocale): List<String> {
    if (c.pattern.isNotEmpty() || kind == XfaValueKind.TEXT) return listOf(c.pattern)
    val sub = c.sub ?: "default"
    val p = when (kind) {
        XfaValueKind.DATE -> locale.datePatterns[if (sub == "medium" || sub == "default") "med" else sub]
        XfaValueKind.TIME -> locale.timePatterns[if (sub == "medium" || sub == "default") "med" else sub]
        XfaValueKind.NUM -> when (sub) {
            "integer" -> "z,zzz,zzz,zz9"
            "decimal", "default" -> locale.numberPatterns["numeric"]
            else -> locale.numberPatterns[sub]
        }
        else -> null
    } ?: return emptyList()
    return alternatives(p)
}

/** A pattern as a picture of [category] (`date{…}`), unless it is a picture with its own categories already. */
fun categoryPicture(category: String, pattern: String): String = if (CLAUSE.matchAt(pattern, 0) != null) pattern else "$category{$pattern}"

private class Picture(val alternatives: List<List<Part>>)

private fun picture(s: String): Picture = Picture(alternatives(s).mapNotNull { parts(it) })

private fun literalOf(pattern: String): String = tokens(pattern, XfaValueKind.TEXT)?.joinToString("") { it.symbol ?: it.literal } ?: pattern

private fun isZero(value: String) = value.trim().toBigDecimalOrNull()?.signum() == 0

/**
 * [value] (canonical: `YYYY-MM-DD`, `HH:MM:SS`, a plain number or text) formatted with [picture] for display, in
 * [locale] unless a clause names its own: the first alternative that fits it, with null{} for an empty value and
 * zero{} for zero before the others. A bare pattern formats as [default], or as the first of date, time, number and
 * text that fits. Null when none fits, as when the value isn't a date for a date picture.
 */
fun formatPicture(picture: String, value: String, locales: XfaLocales, locale: String?, default: XfaValueKind?): String? {
    val p = picture(picture)
    for (alt in p.alternatives) {
        val c = alt.singleOrNull() as? Part.Clause ?: continue
        if (c.category == "null" && value.isEmpty()) return literalOf(c.pattern)
        if (c.category == "zero" && isZero(value)) return literalOf(c.pattern)
    }
    if (value.isEmpty()) return null
    for (alt in p.alternatives) {
        if ((alt.singleOrNull() as? Part.Clause)?.category.let { it == "null" || it == "zero" }) continue
        formatAlternative(alt, value, locales, locale, default)?.let { return it }
    }
    return null
}

private fun formatAlternative(alt: List<Part>, value: String, locales: XfaLocales, locale: String?, default: XfaValueKind?): String? {
    val clauses = alt.filterIsInstance<Part.Clause>()
    val dateTime = clauses.size == 2 && clauses[0].category == "date" && clauses[1].category == "time"
    if (clauses.size != 1 && !dateTime) return null
    val (date, time) = if (dateTime) value.substringBefore('T') to value.substringAfter('T', "") else value to value
    val out = StringBuilder()
    for (part in alt) when (part) {
        is Part.Literal -> out.append(part.text)
        is Part.Clause -> {
            val loc = locales[part.locale ?: locale]
            val kinds = kindOf(part.category, default)?.let { listOf(it) } ?: listOf(XfaValueKind.DATE, XfaValueKind.TIME, XfaValueKind.NUM, XfaValueKind.TEXT)
            val v = if (!dateTime) value else if (part.category == "date") date else time
            out.append(kinds.firstNotNullOfOrNull { k -> patterns(part, k, loc).firstNotNullOfOrNull { format(it, k, v, loc) } } ?: return null)
        }
    }
    return out.toString()
}

/**
 * [text] parsed with [picture] (see [formatPicture]): the canonical value of the first alternative it matches, ""
 * for null{}'s text and "0" for zero{}'s. Null when it matches none.
 */
fun parsePicture(picture: String, text: String, locales: XfaLocales, locale: String?, default: XfaValueKind?): String? {
    for (alt in picture(picture).alternatives) {
        val single = alt.singleOrNull() as? Part.Clause
        if (single?.category == "null") { if (text == literalOf(single.pattern)) return ""; continue }
        if (single?.category == "zero") { if (text == literalOf(single.pattern)) return "0"; continue }
        parseAlternative(alt, text, locales, locale, default)?.let { return it }
    }
    return null
}

private fun parseAlternative(alt: List<Part>, text: String, locales: XfaLocales, locale: String?, default: XfaValueKind?): String? {
    val clauses = alt.filterIsInstance<Part.Clause>()
    val dateTime = clauses.size == 2 && clauses[0].category == "date" && clauses[1].category == "time"
    if (clauses.size != 1 && !dateTime) return null
    if (!dateTime) {
        val c = clauses[0]
        val loc = locales[c.locale ?: locale]
        val kinds = kindOf(c.category, default)?.let { listOf(it) } ?: listOf(XfaValueKind.DATE, XfaValueKind.TIME, XfaValueKind.NUM, XfaValueKind.TEXT)
        val lead = (alt.first() as? Part.Literal)?.text.orEmpty()
        val trail = (alt.last() as? Part.Literal)?.text.orEmpty()
        if (!text.startsWith(lead) || !text.endsWith(trail) || text.length < lead.length + trail.length) return null
        val inner = text.substring(lead.length, text.length - trail.length)
        return kinds.firstNotNullOfOrNull { k -> patterns(c, k, loc).firstNotNullOfOrNull { parse(it, k, inner, loc) } }
    }
    // A date and a time: every split of the text between the two clauses is tried.
    val (d, t) = clauses
    val before = alt.takeWhile { it !== d }.joinToString("") { (it as Part.Literal).text }
    val between = alt.dropWhile { it !== d }.drop(1).takeWhile { it !== t }.joinToString("") { (it as Part.Literal).text }
    val after = alt.dropWhile { it !== t }.drop(1).joinToString("") { (it as Part.Literal).text }
    if (!text.startsWith(before) || !text.endsWith(after) || text.length < before.length + after.length) return null
    val inner = text.substring(before.length, text.length - after.length)
    val splits = if (between.isEmpty()) (0..inner.length).toList()
        else generateSequence(inner.indexOf(between).takeIf { it >= 0 }) { inner.indexOf(between, it + 1).takeIf { i -> i >= 0 } }.toList()
    val dl = locales[d.locale ?: locale]
    val tl = locales[t.locale ?: locale]
    for (at in splits) {
        val date = patterns(d, XfaValueKind.DATE, dl).firstNotNullOfOrNull { parse(it, XfaValueKind.DATE, inner.substring(0, at), dl) } ?: continue
        val time = patterns(t, XfaValueKind.TIME, tl).firstNotNullOfOrNull { parse(it, XfaValueKind.TIME, inner.substring(at + between.length), tl) } ?: continue
        return "${date}T$time"
    }
    return null
}

private fun format(pattern: String, kind: XfaValueKind, value: String, l: XfaLocale): String? {
    val toks = tokens(pattern, kind) ?: return null
    return when (kind) {
        XfaValueKind.DATE -> formatDate(toks, canonicalDate(value) ?: return null, l)
        XfaValueKind.TIME -> formatTime(toks, canonicalTime(value) ?: return null, l)
        XfaValueKind.NUM -> formatNum(toks, value.trim().toBigDecimalOrNull() ?: return null, l)
        XfaValueKind.TEXT -> formatText(toks, value)
        XfaValueKind.DATETIME -> null
    }
}

private fun parse(pattern: String, kind: XfaValueKind, text: String, l: XfaLocale): String? {
    val toks = tokens(pattern, kind) ?: return null
    return when (kind) {
        XfaValueKind.DATE -> parseDate(toks, text, l)
        XfaValueKind.TIME -> parseTime(toks, text, l)
        XfaValueKind.NUM -> parseNum(toks, text.trim(), l)
        XfaValueKind.TEXT -> parseText(toks, text)
        XfaValueKind.DATETIME -> null
    }
}

private val ISO_DATE = Regex("^(\\d{4})-?(\\d{2})-?(\\d{2})$")
private val ISO_TIME = Regex("^(\\d{2}):?(\\d{2})(?::?(\\d{2})(?:[.,](\\d{1,3}))?)?$")

/** A canonical date, `YYYY-MM-DD` or `YYYYMMDD`; null when it isn't one or names no day. */
fun canonicalDate(s: String): LocalDate? {
    val m = ISO_DATE.matchEntire(s.trim()) ?: return null
    return try { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) } catch (_: DateTimeException) { null }
}

/** A canonical time as milliseconds after midnight: `HH:MM[:SS[.FFF]]`, or without colons. */
fun canonicalTime(s: String): Int? {
    val m = ISO_TIME.matchEntire(s.trim()) ?: return null
    val h = m.groupValues[1].toInt()
    val min = m.groupValues[2].toInt()
    val sec = m.groupValues[3].ifEmpty { "0" }.toInt()
    val ms = m.groupValues[4].padEnd(3, '0').toInt()
    if (h > 23 || min > 59 || sec > 59) return null
    return ((h * 60 + min) * 60 + sec) * 1000 + ms
}

fun dateText(d: LocalDate) = String.format(Locale.ROOT, "%04d-%02d-%02d", d.year, d.monthValue, d.dayOfMonth)

fun timeText(ms: Int): String {
    val base = String.format(Locale.ROOT, "%02d:%02d:%02d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60)
    return if (ms % 1000 == 0) base else base + String.format(Locale.ROOT, ".%03d", ms % 1000)
}

private fun formatDate(toks: List<Token>, d: LocalDate, l: XfaLocale): String? {
    val sb = StringBuilder()
    val weekday = d.dayOfWeek.value % 7
    for (t in toks) sb.append(when (t.symbol) {
        null -> t.literal
        "D" -> d.dayOfMonth.toString()
        "DD" -> String.format(Locale.ROOT, "%02d", d.dayOfMonth)
        "J" -> d.dayOfYear.toString()
        "JJJ" -> String.format(Locale.ROOT, "%03d", d.dayOfYear)
        "M" -> d.monthValue.toString()
        "MM" -> String.format(Locale.ROOT, "%02d", d.monthValue)
        "MMM" -> l.monthsAbbr[d.monthValue - 1]
        "MMMM" -> l.months[d.monthValue - 1]
        "E" -> (weekday + 1).toString()
        "EEE" -> l.daysAbbr[weekday]
        "EEEE" -> l.days[weekday]
        "YY" -> String.format(Locale.ROOT, "%02d", d.year % 100)
        "YYYY" -> if (d.year in 0..9999) String.format(Locale.ROOT, "%04d", d.year) else return null
        "G" -> l.eras.getOrNull(if (d.year > 0) 1 else 0) ?: return null
        "WW" -> String.format(Locale.ROOT, "%02d", d.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR))
        else -> return null
    })
    return sb.toString()
}

/** Reads the text against a pattern's tokens; each symbol's reader returns how many chars it took, or -1. */
private class Reader(val text: String) {
    var at = 0
    fun literal(s: String): Boolean {
        if (!text.regionMatches(at, s, 0, s.length, ignoreCase = true)) return false
        at += s.length
        return true
    }
    fun digits(min: Int, max: Int): Int? {
        var j = at
        while (j < text.length && j - at < max && text[j].isDigit()) j++
        if (j - at < min) return null
        return text.substring(at, j).toInt().also { at = j }
    }
    // The longest of the names that the text has here, case ignored: its index.
    fun name(names: List<String>): Int? {
        val i = names.indices.filter { names[it].isNotEmpty() && text.regionMatches(at, names[it], 0, names[it].length, ignoreCase = true) }.maxByOrNull { names[it].length } ?: return null
        at += names[i].length
        return i
    }
    val done get() = at == text.length
}

private fun parseDate(toks: List<Token>, text: String, l: XfaLocale): String? {
    val r = Reader(text)
    var day: Int? = null
    var dayOfYear: Int? = null
    var month: Int? = null
    var year: Int? = null
    for (t in toks) {
        when (t.symbol) {
            null -> if (!r.literal(t.literal)) return null
            "D" -> day = r.digits(1, 2) ?: return null
            "DD" -> day = r.digits(2, 2) ?: return null
            "J" -> dayOfYear = r.digits(1, 3) ?: return null
            "JJJ" -> dayOfYear = r.digits(3, 3) ?: return null
            "M" -> month = r.digits(1, 2) ?: return null
            "MM" -> month = r.digits(2, 2) ?: return null
            "MMM" -> month = (r.name(l.monthsAbbr) ?: return null) + 1
            "MMMM" -> month = (r.name(l.months) ?: return null) + 1
            "E" -> r.digits(1, 1) ?: return null
            "EEE" -> r.name(l.daysAbbr) ?: return null
            "EEEE" -> r.name(l.days) ?: return null
            // The XFA spec's century split: 00 to 29 are 2000 to 2029, 30 to 99 are 1930 to 1999.
            "YY" -> year = (r.digits(2, 2) ?: return null).let { if (it < 30) 2000 + it else 1900 + it }
            "YYYY" -> year = r.digits(4, 4) ?: return null
            "G" -> r.name(l.eras) ?: return null
            "WW" -> r.digits(2, 2) ?: return null
            else -> return null
        }
    }
    if (!r.done || year == null) return null
    return try {
        dateText(if (dayOfYear != null && month == null) LocalDate.ofYearDay(year, dayOfYear) else LocalDate.of(year, month ?: return null, day ?: return null))
    } catch (_: DateTimeException) {
        null
    }
}

private fun formatTime(toks: List<Token>, ms: Int, l: XfaLocale): String? {
    val h = ms / 3_600_000
    val m = ms / 60_000 % 60
    val s = ms / 1000 % 60
    val sb = StringBuilder()
    for (t in toks) sb.append(when (t.symbol) {
        null -> t.literal
        "h" -> (if (h % 12 == 0) 12 else h % 12).toString()
        "hh" -> String.format(Locale.ROOT, "%02d", if (h % 12 == 0) 12 else h % 12)
        "K" -> (h % 12).toString()
        "KK" -> String.format(Locale.ROOT, "%02d", h % 12)
        "H" -> h.toString()
        "HH" -> String.format(Locale.ROOT, "%02d", h)
        "k" -> (if (h == 0) 24 else h).toString()
        "kk" -> String.format(Locale.ROOT, "%02d", if (h == 0) 24 else h)
        "M" -> m.toString()
        "MM" -> String.format(Locale.ROOT, "%02d", m)
        "S" -> s.toString()
        "SS" -> String.format(Locale.ROOT, "%02d", s)
        "FFF" -> String.format(Locale.ROOT, "%03d", ms % 1000)
        "A" -> l.meridiems.getOrNull(if (h < 12) 0 else 1) ?: return null
        else -> return null
    })
    return sb.toString()
}

private fun parseTime(toks: List<Token>, text: String, l: XfaLocale): String? {
    val r = Reader(text)
    var hour: Int? = null
    var twelve = false
    var pm: Boolean? = null
    var minute = 0
    var second = 0
    var millis = 0
    for (t in toks) {
        when (t.symbol) {
            null -> if (!r.literal(t.literal)) return null
            "h", "hh" -> { hour = r.digits(if (t.symbol == "h") 1 else 2, 2)?.takeIf { it in 1..12 } ?: return null; twelve = true; if (hour == 12) hour = 0 }
            "K", "KK" -> { hour = r.digits(if (t.symbol == "K") 1 else 2, 2)?.takeIf { it in 0..11 } ?: return null; twelve = true }
            "H", "HH" -> hour = r.digits(if (t.symbol == "H") 1 else 2, 2)?.takeIf { it in 0..23 } ?: return null
            "k", "kk" -> hour = r.digits(if (t.symbol == "k") 1 else 2, 2)?.takeIf { it in 1..24 }?.let { it % 24 } ?: return null
            "M", "MM" -> minute = r.digits(if (t.symbol == "M") 1 else 2, 2)?.takeIf { it < 60 } ?: return null
            "S", "SS" -> second = r.digits(if (t.symbol == "S") 1 else 2, 2)?.takeIf { it < 60 } ?: return null
            "FFF" -> millis = r.digits(3, 3) ?: return null
            "A" -> pm = (r.name(l.meridiems) ?: return null) == 1
            else -> return null
        }
    }
    if (!r.done) return null
    var h = hour ?: return null
    if (twelve && pm == true) h += 12
    return timeText(((h * 60 + minute) * 60 + second) * 1000 + millis)
}

private val DIGIT_SYMBOLS = setOf("9", "z", "Z")
private val SIGN_SYMBOLS = setOf("s", "S", "(", ")", "CR", "cr", "DB", "db")

private fun formatNum(toks: List<Token>, value: BigDecimal, l: XfaLocale): String? {
    val radix = toks.indexOfFirst { it.symbol == "." || it.symbol == "V" || it.symbol == "v" }
    val intEnd = if (radix < 0) toks.size else radix
    val fracSymbols = if (radix < 0) 0 else toks.drop(radix + 1).count { it.symbol in DIGIT_SYMBOLS }
    val negative = value.signum() < 0
    if (negative && toks.none { it.symbol in SIGN_SYMBOLS }) return null
    val scaled = value.abs().setScale(fracSymbols, RoundingMode.HALF_UP)
    val intDigits = scaled.toBigInteger().toString().let { if (it == "0") "" else it }
    val fracDigits = if (fracSymbols == 0) "" else scaled.toPlainString().substringAfter('.')
    val intSlots = (0 until intEnd).filter { toks[it].symbol in DIGIT_SYMBOLS }
    if (intDigits.length > intSlots.size) return null
    // Right to left: each digit symbol of the integer part takes the next digit, or shows 0, a space or nothing.
    val shown = HashMap<Int, String>()
    var k = intDigits.length - 1
    for (i in intSlots.reversed()) {
        shown[i] = if (k >= 0) intDigits[k--].toString() else when (toks[i].symbol) { "9" -> "0"; "Z" -> " "; else -> "" }
    }
    val fracSlots = if (radix < 0) emptyList() else (radix + 1 until toks.size).filter { toks[it].symbol in DIGIT_SYMBOLS }
    var keep = fracDigits.length
    // z drops trailing zeros of the fraction, Z shows them as spaces.
    while (keep > 0 && fracDigits[keep - 1] == '0' && toks[fracSlots[keep - 1]].symbol != "9") keep--
    for ((n, i) in fracSlots.withIndex()) shown[i] = if (n < keep) fracDigits[n].toString() else if (toks[i].symbol == "Z") " " else ""
    val sb = StringBuilder()
    for ((i, t) in toks.withIndex()) sb.append(when (t.symbol) {
        null -> t.literal
        "9", "z", "Z" -> shown.getValue(i)
        // A grouping separator shows when a digit (or a 9's zero) comes before it.
        "," -> if ((0 until i).any { toks[it].symbol in DIGIT_SYMBOLS && shown.getValue(it).isNotBlank() }) l.grouping else ""
        ".", "V" -> if (keep == 0 && fracSlots.none { toks[it].symbol == "Z" }) "" else l.decimal
        "v" -> ""
        "$" -> l.currency
        "%" -> l.percent
        "s" -> if (negative) l.minus else ""
        "S" -> if (negative) l.minus else " "
        "(" -> if (negative) "(" else " "
        ")" -> if (negative) ")" else " "
        "CR", "cr", "DB", "db" -> if (negative) t.symbol else "  "
        else -> return null
    })
    return sb.toString()
}

private fun parseNum(toks: List<Token>, text: String, l: XfaLocale): String? {
    val radix = toks.indexOfFirst { it.symbol == "." || it.symbol == "V" || it.symbol == "v" }
    val r = Reader(text)
    var negative = false
    val intDigits = StringBuilder()
    val fracDigits = StringBuilder()
    var i = 0
    while (i < toks.size) {
        val t = toks[i]
        when (t.symbol) {
            null -> if (!r.literal(t.literal)) return null
            "9", "z", "Z", "," -> {
                // The digit symbols of one part (with their separators) read a run of digits as a whole.
                var j = i
                while (j < toks.size && (toks[j].symbol in DIGIT_SYMBOLS || toks[j].symbol == ",")) j++
                val group = toks.subList(i, j)
                val max = group.count { it.symbol in DIGIT_SYMBOLS }
                val min = group.count { it.symbol == "9" }
                val fraction = radix in 0 until i
                val sb = StringBuilder()
                while (!r.done) {
                    val c = r.text[r.at]
                    if (c.isDigit() && sb.length < max) { sb.append(c); r.at++ }
                    else if (!fraction && group.any { it.symbol == "," } && r.text.startsWith(l.grouping, r.at) && sb.isNotEmpty()) r.at += l.grouping.length
                    else if (c == ' ' && group.any { it.symbol == "Z" }) r.at++
                    else break
                }
                if (sb.length < min) return null
                (if (fraction) fracDigits else intDigits).append(sb)
                i = j
                continue
            }
            ".", "V" -> if (!r.literal(l.decimal)) {
                if (toks.drop(i + 1).any { it.symbol == "9" }) return null
            }
            "v" -> {}
            "$" -> if (!r.literal(l.currency)) return null
            "%" -> if (!r.literal(l.percent)) return null
            "s", "S" -> if (r.literal(l.minus)) negative = true else if (t.symbol == "S") r.literal(" ")
            "(" -> if (r.literal("(")) negative = true else r.literal(" ")
            ")" -> if (!r.literal(")")) r.literal(" ")
            "CR", "cr", "DB", "db" -> if (r.literal(t.symbol)) negative = true else r.literal("  ")
            else -> return null
        }
        i++
    }
    if (!r.done || intDigits.isEmpty() && fracDigits.isEmpty()) return null
    val v = BigDecimal((if (negative) "-" else "") + intDigits.ifEmpty { "0" } + if (fracDigits.isNotEmpty()) ".$fracDigits" else "")
    return numText(v)
}

/** A number as canonical text: no exponent and no trailing zeros. */
fun numText(v: BigDecimal): String = if (v.signum() == 0) "0" else v.stripTrailingZeros().toPlainString()

private fun textMatches(symbol: String, c: Char) = when (symbol) {
    "A" -> c.isLetter()
    "9" -> c.isDigit()
    "O", "0" -> c.isLetterOrDigit()
    else -> true
}

private fun formatText(toks: List<Token>, value: String): String? {
    val sb = StringBuilder()
    var k = 0
    for (t in toks) {
        if (t.symbol == null) { sb.append(t.literal); continue }
        if (k >= value.length || !textMatches(t.symbol, value[k])) return null
        sb.append(value[k++])
    }
    return if (k == value.length) sb.toString() else null
}

private fun parseText(toks: List<Token>, text: String): String? {
    val r = Reader(text)
    val sb = StringBuilder()
    for (t in toks) {
        if (t.symbol == null) {
            if (!text.startsWith(t.literal, r.at)) return null
            r.at += t.literal.length
            continue
        }
        if (r.done || !textMatches(t.symbol, text[r.at])) return null
        sb.append(text[r.at++])
    }
    return if (r.done) sb.toString() else null
}

/** The kind of value a field holds for a picture without a category: a number, a date, or text. */
fun xfaValueKind(field: XfaNode): XfaValueKind = when (uiKind(field)) {
    "numericEdit" -> XfaValueKind.NUM
    "dateTimeEdit" -> XfaValueKind.DATE
    else -> XfaValueKind.TEXT
}

/** The locale a form node is in: its own locale attribute or its nearest container's. */
fun xfaLocaleOf(n: XfaNode): String? {
    var p: XfaNode? = n
    while (p != null) { p.attr("locale")?.trim()?.takeUnless { it.isEmpty() }?.let { return it }; p = p.parent }
    return null
}

private fun pictureText(n: XfaNode?): String? = n?.child("picture")?.text()?.trim()?.takeUnless { it.isEmpty() }

/** The pictures of a field: display (format), edit (ui), data (bind) and validate. */
class XfaPictures(val display: String?, val edit: String?, val data: String?, val validate: String?) {
    val any get() = display != null || edit != null || data != null || validate != null
}

fun xfaPictures(field: XfaNode): XfaPictures = XfaPictures(
    pictureText(field.child("format")), pictureText(field.child("ui")), pictureText(field.child("bind")),
    field.child("validate")?.takeIf { it.attr("formatTest")?.trim() != "disabled" }?.let { pictureText(it) },
)

/** The field's canonical value as the page shows it: through its display picture when the value fits it. */
fun xfaDisplayText(field: XfaNode, value: String, locales: XfaLocales): String =
    xfaPictures(field).display?.let { formatPicture(it, value, locales, xfaLocaleOf(field), xfaValueKind(field)) } ?: value

/** The field's canonical value as the user edits it: through its edit picture when the value fits it. */
fun xfaEditText(field: XfaNode, value: String, locales: XfaLocales): String =
    xfaPictures(field).edit?.let { formatPicture(it, value, locales, xfaLocaleOf(field), xfaValueKind(field)) } ?: value

/** What the user typed as a canonical value: read with the edit picture, else the display picture, else as typed. */
fun xfaInputValue(field: XfaNode, typed: String, locales: XfaLocales): String {
    val p = xfaPictures(field)
    val kind = xfaValueKind(field)
    val locale = xfaLocaleOf(field)
    return listOfNotNull(p.edit, p.display).firstNotNullOfOrNull { parsePicture(it, typed, locales, locale, kind) } ?: typed
}

/** The canonical value of a field's data text: read with its data picture, else as written. */
fun xfaFromData(field: XfaNode, data: String, locales: XfaLocales): String =
    xfaPictures(field).data?.let { parsePicture(it, data, locales, xfaLocaleOf(field), xfaValueKind(field)) } ?: data

/** A canonical value as the field's data holds it: written with its data picture when the value fits it. */
fun xfaToData(field: XfaNode, value: String, locales: XfaLocales): String =
    xfaPictures(field).data?.let { formatPicture(it, value, locales, xfaLocaleOf(field), xfaValueKind(field)) } ?: value

/** Whether a field's value passes its validate picture (true without one, or without a value). */
fun xfaPassesPicture(field: XfaNode, value: String, locales: XfaLocales): Boolean {
    val p = xfaPictures(field).validate ?: return true
    return value.isEmpty() || formatPicture(p, value, locales, xfaLocaleOf(field), xfaValueKind(field)) != null
}
