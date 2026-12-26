package com.pagepatch.core.xfa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** M14: the FormCalc language and built-ins. Expected values are the examples of Adobe's FormCalc reference. */
class FormCalcTest {
    private fun run(src: String): String = fcText(FormCalc({ emptyList() }).run(src))

    private fun check(vararg cases: Pair<String, String>) {
        for ((src, expected) in cases) assertEquals(src, expected, run(src))
    }

    @Test
    fun arithmeticFunctions() = check(
        "Abs(-1.03)" to "1.03", "Abs(0)" to "0",
        "Avg(0, 32, 16)" to "16", "Avg(2.5, 17, null)" to "9.75",
        "Ceil(2.5875)" to "3", "Ceil(-5.9)" to "-5", "Ceil(\"abc\")" to "0",
        "Count(\"Tony\", \"Blue\", 41)" to "3",
        "Floor(21.3409873)" to "21", "Floor(5.999965342)" to "5", "Floor(3.2 * 15)" to "48",
        "Max(234, 15, 107)" to "234", "Max(\"abc\", 15, \"Tony Blue\")" to "15",
        "Min(234, 15, 107)" to "15", "Min(\"abc\", 15, \"Tony Blue\")" to "0",
        "Mod(64, -3)" to "1", "Mod(-13, 3)" to "-1", "Mod(\"27\", \"5\")" to "2",
        "Round(12.389764537, 4)" to "12.3898", "Round(20/3, 2)" to "6.67", "Round(8.9897, \"abc\")" to "9",
        "Sum(2, 4, 6, 8)" to "20", "Sum(-2, 4, -6, 8)" to "4",
    )

    @Test
    fun stringFunctions() = check(
        "At(\"ABCDEFGH\", \"AB\")" to "1", "At(\"ABCDEFGH\", \"F\")" to "6", "At(23412931298471, 29)" to "5",
        "Concat(\"ABC\", \"DEF\")" to "ABCDEF",
        "Left(\"ABCDEFGH\", 3)" to "ABC", "Right(\"ABCDEFGH\", 3)" to "FGH",
        "Len(\"ABDCEFGH\")" to "8", "Len(4)" to "1", "Len(Str(4.532, 6, 4))" to "6",
        "Lower(\"ABC\")" to "abc", "Lower(\"21 Main St.\")" to "21 main st.", "Upper(\"abc\")" to "ABC",
        "Ltrim(\"   ABCD\")" to "ABCD", "Rtrim(\"ABCD   \")" to "ABCD",
        "Substr(\"ABCDEFG\", 3, 4)" to "CDEF", "Substr(3214, 2, 1)" to "2",
        "Replace(\"Tony Blue\", \"Tony\", \"Chris\")" to "Chris Blue", "Replace(\"ABCDEFGH\", \"D\")" to "ABCEFGH",
        "Str(2.456)" to "         2", "Str(4.532, 6, 4)" to "4.5320", "Str(234.458, 4)" to " 234", "Str(31.2345, 4, 2)" to "****",
    )

    @Test
    fun logicalFunctions() = check(
        "HasValue(\"  \")" to "0", "HasValue(2)" to "1",
        "Oneof(3, 1, 25)" to "0", "Oneof(\"John\", \"Bill\", \"Gary\", \"Joan\", \"John\", \"Lisa\")" to "1",
        "Within(\"C\", \"A\", \"D\")" to "1", "Within(1.5, 0, 2)" to "1", "Within(-1, 0, 2)" to "0",
    )

    @Test
    fun operators() = check(
        "1 + 2 * 3" to "7", "(1 + 2) * 3" to "9", "-2 * -3" to "6", "7 / 2" to "3.5", "0.1 + 0.2" to "0.3",
        "\"5\" + 3" to "8", "null + 3" to "3", "null + null" to "",
        "1 == 1" to "1", "1 eq 2" to "0", "\"a\" <> \"b\"" to "1", "null == null" to "1", "null == 0" to "0",
        "2 < 3" to "1", "3 le 2" to "0", "\"abc\" < \"abd\"" to "1", "null < 1" to "1",
        "1 & 0" to "0", "1 and 2" to "1", "0 | 0" to "0", "0 or 3" to "1", "not 0" to "1", "not 5" to "0",
    )

    @Test
    fun statements() = check(
        "var x = 5\nx = x * 2\nx" to "10",
        "if (1 > 2) then \"a\" elseif (2 > 1) then \"b\" else \"c\" endif" to "b",
        "if (0) then 1 endif" to "",
        "var s = 0\nfor i = 1 upto 10 do s = s + i endfor\ns" to "55",
        "var s = 0\nfor var i = 10 downto 1 step 3 do s = s + i endfor\ns" to "22",
        "var n = 0\nwhile (n < 100) do n = n + 7 if (n > 20) then break endif endwhile\nn" to "21",
        "var s = 0\nforeach v in (1, 2, 3, 4) do if (v == 2) then continue endif s = s + v endfor\ns" to "8",
        "func twice(a) do a * 2 endfunc\ntwice(4) + TWICE(1)" to "10",
        "do var y = 3 y * y end" to "9",
        "; a comment\n// another\nConcat(\"a\", \"\"\"b\"\"\", \"\\u0063\")" to "a\"b\"c",
        "IF (1) THEN \"case\" ENDIF" to "case",
    )

    @Test
    fun anEndlessLoopStopsAtTheStepLimit() {
        val e = assertThrows(FormCalcError::class.java) { FormCalc({ emptyList() }, stepLimit = 1000).run("while (1) do 1 endwhile") }
        assertTrue(e.message, e.message!!.contains("1000 steps"))
    }

    @Test
    fun aFunctionThatCallsItselfStopsWithAnError() {
        val e = assertThrows(FormCalcError::class.java) { run("func f(n) do f(n + 1) endfunc f(1)") }
        assertTrue(e.message, e.message!!.contains("calls"))
    }

    @Test
    fun noIoFunctionsAndClearErrors() {
        for (src in listOf("Get(\"http://example.com\")", "Post(\"a\", \"b\")", "Put(\"a\", \"b\")")) {
            val e = assertThrows(FormCalcError::class.java) { run(src) }
            assertTrue(e.message, e.message!!.endsWith("isn't supported"))
        }
        assertThrows(FormCalcError::class.java) { run("1 / 0") }
        assertThrows(FormCalcError::class.java) { run("Round(1e308 * 10, 2)") }
        assertThrows(FormCalcError::class.java) { run("Str(1e999)") }
        assertThrows(FormCalcError::class.java) { run("if (1) then 2") }
        assertThrows(FormCalcError::class.java) { run("xfa.host.messageBox(\"hi\")") }
    }
}
