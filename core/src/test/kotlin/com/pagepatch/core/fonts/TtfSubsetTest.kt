package com.pagepatch.core.fonts

import com.pagepatch.core.Goldens
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TtfSubsetTest {
    /** fontkit's subsetter wrote odd-length glyphs into a short loca, so the glyph after one started a byte low. */
    @Test
    fun aGlyphAfterAnOddLengthOneIsWhereLocaSaysItIs() {
        val font = SfntFont(File(Goldens.root, "fonts/arimo/Arimo_400Regular.ttf").readBytes())
        val simple = (1 until font.numGlyphs).filter { font.components(it).isEmpty() && font.glyfBytes(it).isNotEmpty() }
        val odd = simple.filter { font.glyfBytes(it).size % 2 != 0 }.take(5)
        assertTrue("Arimo has odd-length glyphs", odd.isNotEmpty())
        val picked = odd.flatMap { listOf(it, simple[(simple.indexOf(it) + 1) % simple.size]) }.distinct()
        val subset = TtfSubset(font)
        val ids = picked.map { subset.includeGlyph(it) }
        val out = SfntFont(subset.encode())
        assertTrue(out.locaVersion == 0)
        for ((gid, id) in picked.zip(ids)) {
            val want = font.glyfBytes(gid)
            assertArrayEquals("glyph $gid", want, out.glyfBytes(id).copyOf(want.size))
        }
    }
}
