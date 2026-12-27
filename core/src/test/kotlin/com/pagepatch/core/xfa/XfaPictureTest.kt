package com.pagepatch.core.xfa

import com.pagepatch.core.Goldens
import com.pagepatch.core.TestFonts
import com.pagepatch.core.edit.EditOp
import com.pagepatch.core.edit.applyEdits
import com.pagepatch.core.forms.readFields
import com.pagepatch.core.forms.text
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.streamBytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M16: picture clauses. pdf.js ignores them and no other reference runs here, so the expected values are worked out
 * from the XFA spec's symbol tables and Adobe's FormCalc reference, and written into the tests.
 */
class XfaPictureTest {
    private val original = Goldens.fixture("xfa-picture").readBytes()
    private val locales = loadXfaForm(loadPdf(original).doc)!!.locales
    private val en = XfaLocales(emptyMap())

    private fun fmt(picture: String, value: String, locale: String? = null, kind: XfaValueKind? = null) = formatPicture(picture, value, locales, locale, kind)
    private fun parse(picture: String, text: String, locale: String? = null, kind: XfaValueKind? = null) = parsePicture(picture, text, locales, locale, kind)

    @Test fun dateSymbols() {
        val d = "2026-03-05"
        assertEquals("5 05 64 064", fmt("date{D DD J JJJ}", d))
        assertEquals("3 03 Mar March", fmt("date{M MM MMM MMMM}", d))
        assertEquals("5 Thu Thursday", fmt("date{E EEE EEEE}", d))
        assertEquals("26 2026 AD 10", fmt("date{YY YYYY G WW}", d))
        assertEquals("Thursday, March 5, 2026", fmt("date{EEEE, MMMM D, YYYY}", "20260305"))
        assertEquals("on the 5th", fmt("date{'on the 'D'th'}", d))
        assertEquals("it's 2026", fmt("date{'it''s' YYYY}", d))
        assertEquals("2026-03-05", parse("date{MMMM D, YYYY}", "March 5, 2026"))
        assertEquals("2026-03-05", parse("date{MMM D, YYYY}", "mar 5, 2026"))
        assertEquals("2026-03-05", parse("date{EEE, D MMM YYYY}", "Thu, 5 Mar 2026"))
        assertEquals("2026-03-05", parse("date{YYYY JJJ}", "2026 064"))
        assertEquals("2024-02-29", parse("date{DD.MM.YYYY}", "29.02.2024"))
        assertNull(parse("date{DD.MM.YYYY}", "31.02.2026"))
        assertNull(parse("date{DD.MM.YYYY}", "1.02.2026"))
        assertNull(parse("date{DD.MM.YYYY}", "01.02.2026 "))
        // The century split: 00 to 29 are this century, 30 to 99 the last.
        assertEquals("2029-01-01", parse("date{D/M/YY}", "1/1/29"))
        assertEquals("1930-01-01", parse("date{D/M/YY}", "1/1/30"))
        assertNull(fmt("date{DD.MM.YYYY}", "next week"))
    }

    @Test fun timeSymbols() {
        assertEquals("2:30 PM 02:30", fmt("time{h:MM A hh:MM}", "14:30:00"))
        assertEquals("12:05 AM", fmt("time{h:MM A}", "00:05"))
        assertEquals("0:00 PM 00", fmt("time{K:MM A KK}", "12:00:00"))
        assertEquals("24:00 9:5:7", fmt("time{k:MM H:M:S}", "00:00:00")!!.substringBefore(' ') + " " + fmt("time{H:M:S}", "09:05:07"))
        assertEquals("08:00:00.250", fmt("time{HH:MM:SS.FFF}", "08:00:00.250"))
        assertEquals("00:30:00", parse("time{h:MM A}", "12:30 AM"))
        assertEquals("12:30:00", parse("time{h:MM A}", "12:30 PM"))
        assertEquals("21:15:00", parse("time{h:MM A}", "9:15 pm"))
        assertEquals("09:05:00", parse("time{HH:MM}", "09:05"))
        assertNull(parse("time{HH:MM}", "25:00"))
    }

    @Test fun numberSymbols() {
        assertEquals("$1,234.50", fmt("num{\$z,zz9.99}", "1234.5"))
        assertEquals("$5.00", fmt("num{\$z,zz9.99}", "5"))
        assertEquals("0.50", fmt("num{z,zz9.99}", "0.5"))
        assertEquals("   1.50", fmt("num{ZZZ9.99}", "1.5"))
        assertEquals("00042", fmt("num{99999}", "42"))
        assertEquals("1.5", fmt("num{zzz9.zz}", "1.50"))
        assertEquals("2500", fmt("num{zzz9.zz}", "2500"))
        assertEquals("1.01", fmt("num{9.99}", "1.005"))
        assertEquals("-1.50 1.50", fmt("num{s9.99}", "-1.5") + " " + fmt("num{s9.99}", "1.5"))
        assertEquals("1.50CR 1.50  ", fmt("num{9.99CR}", "-1.5") + " " + fmt("num{9.99CR}", "1.5"))
        assertEquals("(12.50)", fmt("num{(zz9.99)}", "-12.5"))
        assertEquals("45%", fmt("num{zz9%}", "45"))
        // A negative number needs a sign symbol, and a number with more digits than the picture doesn't fit.
        assertNull(fmt("num{zzz9}", "-5"))
        assertNull(fmt("num{z9}", "123"))
        assertEquals("1234.5", parse("num{\$z,zz9.99}", "$1,234.50"))
        assertEquals("1234.5", parse("num{\$z,zz9.99}", "$1234.50"))
        assertEquals("2500", parse("num{zzzz9.zz}", "2500"))
        assertEquals("-12.5", parse("num{(zz9.99)}", "(12.50)"))
        assertEquals("-1.5", parse("num{s9.99}", "-1.50"))
        assertNull(parse("num{zzzz9.99}", "2500"))
        assertNull(parse("num{zzzz9.zz}", "2,500"))
    }

    @Test fun textSymbols() {
        assertEquals("(555) 123-4567", fmt("text{(999) 999-9999}", "5551234567"))
        assertEquals("K1A 0B1", fmt("text{A9A 9A9}", "K1A0B1"))
        assertEquals("ab-12", fmt("text{XX-OO}", "ab12"))
        assertNull(fmt("text{9999}", "12a"))
        assertNull(fmt("text{9999}", "123"))
        assertEquals("5559876543", parse("text{(999) 999-9999}", "(555) 987-6543"))
        assertNull(parse("text{(999) 999-9999}", "555 987 6543"))
    }

    @Test fun alternativesNullZeroAndCategoriesFromTheField() {
        assertEquals("04/07/2026", fmt("date{DD/MM/YYYY}|date{YYYY-MM-DD}", "2026-07-04"))
        assertEquals("2026-07-04", parse("date{DD/MM/YYYY}|date{YYYY-MM-DD}", "2026-07-04"))
        assertEquals("2026-07-04", parse("date{DD/MM/YYYY}|date{YYYY-MM-DD}", "04/07/2026"))
        assertEquals("free", fmt("num{\$z,zz9.99}|zero{'free'}", "0"))
        assertEquals("none", fmt("num{zz9}|null{'none'}", ""))
        assertEquals("0", parse("num{\$z,zz9.99}|zero{'free'}", "free"))
        assertEquals("", parse("num{zz9}|null{'none'}", "none"))
        assertEquals("5 Mar 2026 2:30 PM", fmt("date{D MMM YYYY} time{h:MM A}", "2026-03-05T14:30:00"))
        assertEquals("2026-03-05T14:30:00", parse("date{D MMM YYYY} time{h:MM A}", "5 Mar 2026 2:30 PM"))
        // A bare pattern takes the field's kind of value.
        assertEquals("Mar 5, 2026", fmt("MMM D, YYYY", "2026-03-05", kind = XfaValueKind.DATE))
        assertEquals("1,234", fmt("z,zz9", "1234", kind = XfaValueKind.NUM))
    }

    @Test fun localesComeFromTheFormsLocaleSet() {
        assertEquals("zondag 27 december 2026", fmt("date{EEEE D MMMM YYYY}", "2026-12-27", "nl_NL"))
        assertEquals("27 dec", fmt("date(nl_NL){D MMM}", "2026-12-27", "en_US"))
        assertEquals("1.234.567,89", fmt("num{z,zzz,zz9.99}", "1234567.891", "nl_NL"))
        assertEquals("1234.5", parse("num{z,zzz,zz9.99}", "1.234,50", "nl_NL"))
        assertEquals("2026-12-27", parse("date{EEEE D MMMM YYYY}", "zondag 27 december 2026", "nl_NL"))
        // The locale's own patterns.
        assertEquals("January 1, 2026", fmt("date.long{}", "2026-01-01"))
        assertEquals("1/1/26", fmt("date.short{}", "2026-01-01"))
        assertEquals("Jan 1, 2026", fmt("date{}", "2026-01-01"))
        assertEquals("27-12-26", fmt("date.short{}", "2026-12-27", "nl_NL"))
        assertEquals("14:30", fmt("time.short{}", "14:30:00", "nl_NL"))
        assertEquals("($5.00) $5.00", fmt("num.currency{}", "-5") + " " + fmt("num.currency{}", "5"))
        assertEquals("1,234,567.891", fmt("num{}", "1234567.891"))
        // A locale the form has no table for is en_US, and is listed.
        val l = XfaLocales(emptyMap())
        assertEquals("27 Dec", formatPicture("date{D MMM}", "2026-12-27", l, "de_DE", null))
        assertEquals(setOf("de_DE"), l.missing)
        assertEquals("27 Dec", formatPicture("date{D MMM}", "2026-12-27", en, null, null))
    }

    // The appearance text of a field of the in-memory form: its glyph codes are WinAnsi.
    private fun shown(f: com.pagepatch.core.forms.FormField): String {
        val ap = (f.widgets.single().dict.lookup("AP") as PdfDict).lookup("N") as PdfStream
        return Regex("<([0-9A-F]{2})> Tj").findAll(String(streamBytes(ap), Charsets.ISO_8859_1)).joinToString("") { it.groupValues[1].toInt(16).toChar().toString() }
    }

    private fun view(bytes: ByteArray, initialize: Boolean = true) = xfaFormView(bytes, initialize = initialize)!!

    private fun fields(v: XfaView) = readFields(loadPdf(v.bytes).doc).fields.associateBy { it.name.removePrefix("pictures[0].page1[0].").removeSuffix("[0]") }

    @Test fun theFormShowsValuesThroughTheirDisplayPicturesAndEditsThemThroughTheirEditPictures() {
        val v = view(original)
        assertEquals(emptyList<String>(), v.warnings)
        assertEquals(emptyList<String>(), v.invalid.map { it.name })
        val expected = listOf(
            // field to shown on the page, and the text the user edits
            "start" to ("March 5, 2026" to "03/05/2026"),
            "due" to ("Wed, 15 Apr 2026" to "2026-04-15"),
            "days" to ("41" to "41"),
            "weekLater" to ("12 March 2026" to "12 March 2026"),
            "meeting" to ("2:30 PM" to "14:30"),
            "amount" to ("$1,234.50" to "1234.5"),
            "fee" to ("free" to "0"),
            "phone" to ("(555) 123-4567" to "5551234567"),
            "postcode" to ("1011" to "1011"),
            "either" to ("04/07/2026" to "04/07/2026"),
            "nlDate" to ("zondag 27 december 2026" to "2026-12-27"),
            "nlAmount" to ("1.234.567,89" to "1234567.891"),
            "firstDay" to ("January 1, 2026" to "2026-01-01"),
        )
        val fs = fields(v)
        assertEquals(expected.map { it.first }.sorted(), fs.keys.sorted())
        for ((name, pair) in expected) {
            assertEquals("$name shown", pair.first, shown(fs.getValue(name)))
            assertEquals("$name edited", pair.second, fs.getValue(name).value)
        }
    }

    private fun op(name: String, value: String) = EditOp.parse(Json.obj("type" to Json.Str("fillField"), "name" to Json.Str("pictures[0].page1[0].$name[0]"), "value" to Json.Str(value)))

    private fun datasets(bytes: ByteArray): String {
        val doc = loadPdf(bytes).doc
        val xfa = (doc.catalog.lookup("AcroForm") as PdfDict).lookup("XFA") as PdfArray
        val i = (0 until xfa.size() step 2).first { text(xfa.lookup(it)) == "datasets" }
        return String(streamBytes(xfa.lookup(i + 1) as PdfStream), Charsets.UTF_8)
    }

    @Test fun typedValuesAreReadWithTheEditPictureAndSavedWithTheDataPicture() {
        val ops = listOf(
            op("start", "12/31/2026"), op("due", "2027-01-15"), op("meeting", "09:05"), op("amount", "2500"),
            // No edit picture: the display picture reads these.
            op("phone", "(555) 987-6543"), op("nlAmount", "1.234,50"),
            op("either", "25/12/2026"),
        )
        val r = applyEdits(original, ops, TestFonts)
        assertEquals(emptyList<String>(), r.warnings)
        assertArrayEquals("an incremental update", original, r.bytes.copyOf(original.size))
        // days and weekLater are the calculates' values for the new dates; due goes back to the data as DD.MM.YYYY.
        assertEquals(
            "<xfa:datasets xmlns:xfa=\"http://www.xfa.org/schema/xfa-data/1.0/\"><xfa:data><pictures><page1>" +
                "<start>2026-12-31</start><due>15.01.2027</due><days>15</days><weekLater>7 January 2027</weekLater>" +
                "<meeting>09:05:00</meeting><amount>2500</amount><fee>0</fee><phone>5559876543</phone><postcode>1011</postcode>" +
                "<either>2026-12-25</either><nlDate>2026-12-27</nlDate><nlAmount>1234.5</nlAmount>" +
                "</page1></pictures></xfa:data></xfa:datasets>",
            datasets(r.bytes),
        )
        val fs = fields(view(r.bytes, initialize = false))
        assertEquals("December 31, 2026", shown(fs.getValue("start")))
        assertEquals("Fri, 15 Jan 2027", shown(fs.getValue("due")))
        assertEquals("15", shown(fs.getValue("days")))
    }

    @Test fun aValueTheEditPictureCantReadIsSavedAsTyped() {
        val r = applyEdits(original, listOf(op("start", "next week")), TestFonts)
        assertTrue(datasets(r.bytes), datasets(r.bytes).contains("<start>next week</start>"))
        assertEquals("next week", shown(fields(view(r.bytes, initialize = false)).getValue("start")))
    }

    @Test fun aValueThatFailsTheValidatePictureMarksTheField() {
        val r = applyEdits(original, listOf(op("postcode", "12a")), TestFonts)
        val invalid = view(r.bytes, initialize = false).invalid.single()
        assertEquals("pictures[0].page1[0].postcode[0]", invalid.name)
        assertEquals("Enter four digits.", invalid.message)
        assertEquals("Postcode", invalid.caption)
    }

    @Test fun formCalcDateFunctionsGiveTheReferenceExamples() {
        fun run(src: String) = fcText(FormCalc({ emptyList() }).run(src))
        val cases = listOf(
            "Date2Num(\"Mar 15, 1996\")" to "35138",
            "Date2Num(\"1/1/1900\", \"D/M/YYYY\")" to "1",
            "Date2Num(\"03/15/96\", \"MM/DD/YY\")" to "35138",
            "Date2Num(\"Aug 1,1996\", \"MMM D,YYYY\")" to "35277",
            "Date2Num(\"96-08-20\", \"YY-MM-DD\", \"fr_FR\")" to "35296",
            "Date2Num(\"1/3/00\", \"D/M/YY\") - Date2Num(\"1/2/00\", \"D/M/YY\")" to "29",
            "Date2Num(\"not a date\")" to "0",
            "DateFmt()" to "MMM D, YYYY",
            "DateFmt(1)" to "M/D/YY",
            "DateFmt(4)" to "EEEE, MMMM D, YYYY",
            "TimeFmt(1)" to "h:MM A",
            "IsoDate2Num(\"1900\")" to "1",
            "IsoDate2Num(\"1900-01\")" to "1",
            "IsoDate2Num(\"1900-01-01\")" to "1",
            "IsoDate2Num(\"19960315T20:20:20\")" to "35138",
            "IsoDate2Num(\"2000-03-01\") - IsoDate2Num(\"20000201\")" to "29",
            "Num2Date(1, \"DD/MM/YYYY\")" to "01/01/1900",
            "Num2Date(35139, \"DD-MMM-YYYY\")" to "16-Mar-1996",
            "Num2Date(Date2Num(\"Mar 15, 2000\") - Date2Num(\"98-03-15\", \"YY-MM-DD\", \"fr_CA\"))" to "Jan 1, 1902",
            "Num2Date(0)" to "",
            "Num2Time(1, \"HH:MM:SS\")" to "00:00:00",
            "Num2GMTime(1, \"HH:MM:SS\")" to "00:00:00",
            "Time2Num(\"1:13:00 PM\")" to "47580001",
            "IsoTime2Num(\"13:13:13\")" to "47593001",
            "Format(\"MMM D, YYYY\", \"20020901\")" to "Sep 1, 2002",
            "Format(\"\$9,999,999.99\", 1234567.89)" to "$1,234,567.89",
            "Parse(\"MMM D, YYYY\", \"Sep 1, 2002\")" to "2002-09-01",
            "Parse(\"\$9,999,999.99\", \"$1,234,567.89\")" to "1234567.89",
        )
        for ((src, expected) in cases) assertEquals(src, expected, run(src))
        assertEquals("Date() is today", fcText(FormCalc({ emptyList() }).run("Date2Num(\"${java.time.LocalDate.now()}\", \"YYYY-MM-DD\")")), run("Date()"))
    }
}
