package com.pagepatch.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Port of ranges.test.ts. */
class RangesTest {
    @Test
    fun parsesMixedRangesOpenEndsAndOrder() {
        assertEquals(listOf(0, 1, 2, 4, 7, 8, 9), parsePageRanges("1-3,5,8-", 10))
        assertEquals(listOf(0, 1), parsePageRanges("-2", 5))
        assertEquals(listOf(3, 2, 1), parsePageRanges("4-2", 5))
        assertEquals(listOf(0, 1, 2), parsePageRanges(null, 3))
        assertEquals(listOf(1, 1), parsePageRanges(" 2 , 2 ", 3))
    }

    @Test
    fun rejectsMalformedAndOutOfBoundsSpecs() {
        for (bad in listOf("0", "11", "1-11", "a", "1,,2", "-", "1-2-3")) {
            try {
                parsePageRanges(bad, 10)
                fail(bad)
            } catch (e: PdfError) {
                assertTrue(bad, Regex("range|bounds", RegexOption.IGNORE_CASE).containsMatchIn(e.message!!))
            }
        }
    }
}
