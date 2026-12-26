package com.pagepatch.core.content

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Port of packages/pdf-core/test/parser.test.ts. */
class ContentParserTest {
    private fun enc(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    @Test
    fun tokenizesOperandsStringsAndKeepsExactByteRanges() {
        val src = "BT /F1 12 Tf 1 0 0 1 72.5 -.5 Tm (a\\(b\\)\\101\\n) Tj [<0041> -250 (x)] TJ ET % comment\nq 1 0 0 rg Q"
        val ops = parseContent(enc(src)).ops
        assertEquals(listOf("BT", "Tf", "Tm", "Tj", "TJ", "ET", "q", "rg", "Q"), ops.map { it.op })
        val tj = ops[3].operands[0]
        assertTrue(tj is Operand.Str)
        assertEquals("a(b)A\n", latin1((tj as Operand.Str).v))
        assertEquals(listOf(1.0, 0.0, 0.0, 1.0, 72.5, -0.5), ops[2].operands.map { (it as Operand.Num).v })
        for (op in ops) assertTrue(src.substring(op.start, op.end).endsWith(op.op))
        val arr = ops[4].operands[0] as Operand.Arr
        assertEquals(listOf("str", "num", "str"), arr.v.map { if (it is Operand.Str) "str" else if (it is Operand.Num) "num" else "?" })
    }

    @Test
    fun skipsInlineImageDataContainingOperatorLikeBytes() {
        val src = "q BI /W 2 /H 1 /CS /G /BPC 8 ID \u0000EI\u0001 EI Q"
        val ops = parseContent(enc(src)).ops
        assertEquals(listOf("q", "BI", "Q"), ops.map { it.op })
        assertArrayEquals(byteArrayOf(0, 0x45, 0x49, 1), ops[1].inlineData)
    }

    @Test
    fun patchesOnlyTouchedOperatorsAndPreservesAllOtherBytes() {
        val src = "BT  /F1 12 Tf\r\n(Hello) Tj   (World) Tj ET"
        val parsed = parseContent(enc(src))
        val patch = StreamPatch()
        patch.replace[2] = "[-2000] TJ"
        patch.insertAfter[4] = mutableListOf("q BT ET Q")
        assertEquals("BT  /F1 12 Tf\r\n[-2000] TJ   (World) Tj ET\nq BT ET Q", latin1(applyPatch(parsed, patch)))
        assertEquals(src, latin1(applyPatch(parsed, StreamPatch())))
    }
}
