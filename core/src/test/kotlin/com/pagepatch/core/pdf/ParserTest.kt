package com.pagepatch.core.pdf

import com.pagepatch.core.Goldens
import org.junit.Assert.assertEquals
import org.junit.Test

class ParserTest {
    @Test
    fun everyFixtureParsesToItsPageCount() {
        for (f in Goldens.fixtures()) {
            val doc = PdfDocument.load(f.readBytes(), ignoreEncryption = true)
            val expected = Goldens.model(f.nameWithoutExtension).obj["pageCount"]!!.num.toInt()
            assertEquals(f.name, expected, doc.pages().size)
        }
    }

    @Test
    fun jsNumberStringsMatchJavaScript() {
        val cases = mapOf(
            0.1 to "0.1", 1.0 to "1", -2.5 to "-2.5", 1e21 to "1e+21", 1e-7 to "1e-7", 123456789.125 to "123456789.125",
            0.000001 to "0.000001", 1.0 / 3 to "0.3333333333333333", 5e-324 to "5e-324", 1.7976931348623157e308 to "1.7976931348623157e+308",
        )
        for ((v, s) in cases) assertEquals(s, JsNumber.toJsString(v))
        // String(x) printed by V8 for hard cases found by comparing 4M random doubles with Node: next to a power of
        // two, a subnormal, and 17 digits where a shorter rounding of Double.toString's digits misses.
        val v8 = mapOf(
            5.9604644775390625E-8 to "5.960464477539063e-8", -2.1763764530768E-310 to "-2.1763764530768e-310",
            -4.8068408460188785E18 to "-4806840846018878000", 2.5628446669552383E25 to "2.5628446669552384e+25",
        )
        for ((v, s) in v8) assertEquals(s, JsNumber.toJsString(v))
        // Expected strings printed by pdf-lib 1.17.1's numberToString under Node.
        val pdfLib = mapOf(
            1e-7 to "0.00000009999999999999999", 1e21 to "1000000000000000000000", -3.5e-8 to "-0.000000035000000000000003",
            1.5e22 to "15000000000000000000000", 0.1 to "0.1", 123456789.125 to "123456789.125",
        )
        for ((v, s) in pdfLib) assertEquals(s, JsNumber.pdfString(v))
    }
}
