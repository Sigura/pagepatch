package com.pagepatch.core

import com.pagepatch.core.json.Json
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.core.model.pageContentBytes
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfSerializer
import com.pagepatch.core.pdf.PdfString
import com.pagepatch.core.pdf.saveClassic
import com.pagepatch.core.pdf.saveWithObjectStreams
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** Port of pdf-core/test/merge.test.ts, plus the merge case of golden/merges. */
class MergeTest {
    private fun load(bytes: ByteArray) = loadPdf(bytes).doc
    private fun file(doc: PdfDocument, pages: String? = null, name: String? = null, rotate: Int = 0, password: String? = null) =
        MergeItem.File(doc.saveWithObjectStreams(), pages, password, name, rotate)
    private fun ser(o: PdfObject?) = ByteArrayOutputStream().also { if (o != null) PdfSerializer.write(o, it) }.toString(Charsets.ISO_8859_1)
    private fun text(o: PdfObject?) = when (o) { is PdfHexString -> o.decodeText(); is PdfString -> o.decodeText(); else -> null }
    private fun size(doc: PdfDocument, k: Int) = listOf(doc.page(k).width(), doc.page(k).height())

    /** /PageLabels as [start, style, prefix, first number] per range. */
    private fun labelRanges(doc: PdfDocument): List<List<Any?>> {
        val nums = (doc.catalog.lookup("PageLabels") as PdfDict).lookup("Nums") as PdfArray
        return (0 until nums.size() step 2).map { i ->
            val d = nums.lookup(i + 1) as PdfDict
            listOf((nums.lookup(i) as PdfNumber).value.toInt(), (d.lookup("S") as? PdfName)?.decodeText(), text(d.lookup("P")), (d.lookup("St") as? PdfNumber)?.value?.toInt() ?: 1)
        }
    }

    private fun rejects(code: PdfError.Code, message: String? = null, block: () -> Unit) {
        try {
            block()
            fail("expected $code")
        } catch (e: PdfError) {
            assertEquals(code, e.code)
            if (message != null) assertTrue(e.message, Regex(message).containsMatchIn(e.message.orEmpty()))
        }
    }

    @Test fun mergeThreeMatchesTheGoldenMerge() {
        val golden = Json.parse(File(Goldens.root, "golden/merges/merge-three.json").readText())
        val inputs = golden.obj.getValue("inputs").arr.map { i ->
            MergeItem.File(Goldens.fixture(i.obj.getValue("file").str.removeSuffix(".pdf")).readBytes(), (i.obj["pages"] as? Json.Str)?.value)
        }
        val bytes = mergePdfs(inputs)
        val pages = analyzeDocument(load(bytes)).map { it.model.toJson() }
        assertEquals(golden.obj.getValue("pageCount").num.toInt(), pages.size)
        assertNull(Goldens.firstDiff("merge-three", Json.parse(Json.Arr(pages).stringify()), golden.obj.getValue("pages")))
        assertArrayEquals("merge-three.pdf", File(Goldens.root, "golden/merges/merge-three.pdf").readBytes(), bytes)
    }

    @Test fun carriesPageLabelsOverAndNumbersOtherPagesByPosition() {
        val a = makePdf(3, "A")
        a.catalog.set("PageLabels", a.context.dict("Nums" to a.context.array(PdfNumber(0.0), a.context.dict("S" to PdfName.of("r")))))
        val b = makePdf(2, "B")
        val out = load(mergePdfs(listOf(file(a, "2-3"), MergeItem.Blank, file(b))))
        assertEquals(listOf(listOf(0, "r", null, 2), listOf(2, "D", null, 3)), labelRanges(out))
        val plain = load(mergePdfs(listOf(file(b))))
        assertFalse(plain.catalog.has(PdfName.of("PageLabels")))
    }

    @Test fun concatenatesRangesKeepingSizeRotationAndFileBookmarks() {
        val a = makePdf(3, "A", 300.0, 400.0)
        val b = makePdf(5, "B", 500.0, 200.0, rotate = 90)
        val out = load(mergePdfs(listOf(file(a, name = "Alpha"), file(b, "2-3,5"))))
        assertEquals(6, out.pageCount())
        assertEquals(listOf(300.0, 400.0), size(out, 0))
        assertEquals(listOf(500.0, 200.0), size(out, 3))
        assertEquals(90.0, out.page(3).rotation(), 0.0)
        val first = (out.catalog.lookup("Outlines") as PdfDict).lookup("First") as PdfDict
        assertEquals("Alpha", text(first.lookup("Title")))
        assertSame(out.page(0).ref, (first.lookup("Dest") as PdfArray).get(0))
    }

    @Test fun addsRotationPerInputAndBlankPagesSizedLikeThePageShownBefore() {
        val b = makePdf(2, "B", 500.0, 200.0, rotate = 90).saveWithObjectStreams()
        val out = load(mergePdfs(listOf(MergeItem.Blank, MergeItem.File(b, "1", rotate = 270), MergeItem.File(b, "2"), MergeItem.Blank)))
        assertEquals(4, out.pageCount())
        assertEquals(0.0, out.page(1).rotation(), 0.0)
        assertEquals(90.0, out.page(2).rotation(), 0.0)
        // Page 2 is shown 200 × 500 (rotated 90°); the blank after it is that size, unrotated.
        assertEquals(listOf(200.0, 500.0), size(out, 3))
        assertEquals(0.0, out.page(3).rotation(), 0.0)
        assertEquals(listOf(500.0, 200.0), size(out, 0))
        assertNull(out.page(0).node.contents())
    }

    @Test fun copiesOutputPagesSharingContentAndResourcesWithTheirOwnLinks() {
        val a = makePdf(2, "A", 300.0, 400.0, rotate = 90)
        addInternalLink(a, a.page(1), a.page(0))
        val bytes = mergePdfs(listOf(MergeItem.Blank, MergeItem.Copy(0), file(a), MergeItem.Copy(3), MergeItem.Copy(-1), MergeItem.Copy(1)))
        val out = load(bytes)
        assertEquals(7, out.pageCount())
        val src = out.page(3)
        for (c in listOf(out.page(4), out.page(5))) {
            // Same object numbers = shared objects.
            assertEquals(ser(src.node.get("Contents")), ser(c.node.get("Contents")))
            assertEquals(ser(src.node.resources()!!.get("Font")), ser(c.node.resources()!!.get("Font")))
            assertEquals(90.0, c.rotation(), 0.0)
            val link = (c.node.lookup("Annots") as PdfArray).lookup(0) as PdfDict
            assertNotSame((src.node.lookup("Annots") as PdfArray).lookup(0), link)
            assertSame(c.ref, link.get("P"))
            assertSame(out.page(2).ref, (link.lookup("Dest") as PdfArray).get(0))
        }
        // Copies of the leading blank: sized like the first real page as shown, before and after it.
        for (k in listOf(0, 1, 6)) assertEquals(listOf(400.0, 300.0), size(out, k))
        rejects(PdfError.Code.INVALID_RANGE, "0 pages come before it") { mergePdfs(listOf(MergeItem.Copy(0))) }
    }

    @Test fun remapsInternalLinksAndDropsLinksToExcludedPagesWithoutOrphanPageCopies() {
        val a = makePdf(3, "A")
        addInternalLink(a, a.page(0), a.page(2))
        addInternalLink(a, a.page(1), a.page(0))
        val out = load(mergePdfs(listOf(file(a, "1,3"))))
        val dest = ((out.page(0).node.lookup("Annots") as PdfArray).lookup(0) as PdfDict).lookup("Dest") as PdfArray
        assertSame(out.page(1).ref, dest.get(0))
        val pageObjs = out.context.enumerateIndirectObjects().filter { (_, o) -> o is PdfDict && (o.lookup("Type") as? PdfName)?.decodeText() == "Page" }
        assertEquals(2, pageObjs.size)
    }

    @Test fun renamesCollidingAcroFormFields() {
        // pdf-lib's createTextField('name').addToPage(): a field with its widget as a kid.
        fun make(): MergeItem.File {
            val d = makePdf(1, "F")
            val ctx = d.context
            val fieldRef = ctx.nextRef()
            val widget = ctx.register(
                ctx.dict(
                    "Type" to PdfName.of("Annot"), "Subtype" to PdfName.of("Widget"), "Parent" to fieldRef, "P" to d.page(0).ref,
                    "Rect" to ctx.array(PdfNumber(20.0), PdfNumber(20.0), PdfNumber(220.0), PdfNumber(70.0)),
                ),
            )
            ctx.assign(fieldRef, ctx.dict("FT" to PdfName.of("Tx"), "T" to PdfString("name"), "Kids" to ctx.array(widget)))
            addAnnot(d.page(0), widget)
            d.catalog.set("AcroForm", ctx.register(ctx.dict("Fields" to ctx.array(fieldRef))))
            return file(d)
        }
        val out = load(mergePdfs(listOf(make(), make())))
        val fields = ((out.catalog.lookup("AcroForm") as PdfDict).lookup("Fields") as PdfArray).items.map { out.context.lookup(it) as PdfDict }
        assertEquals(listOf("name", "name_2"), fields.map { text(it.lookup("T")) }.sortedBy { it })
        assertTrue(fields.all { (it.lookup("FT") as PdfName).decodeText() == "Tx" })
    }

    @Test fun reportsEncryptedFilesClearlyAndOpensThemWithThePassword() {
        val enc = encryptRc4(makePdf(2, "S").saveClassic(), "user-pw", "owner-pw")
        rejects(PdfError.Code.ENCRYPTED) { mergePdfs(listOf(MergeItem.File(enc))) }
        rejects(PdfError.Code.BAD_PASSWORD) { mergePdfs(listOf(MergeItem.File(enc, password = "nope"))) }
        for (password in listOf("user-pw", "owner-pw")) {
            val out = load(mergePdfs(listOf(MergeItem.File(enc, password = password))))
            assertEquals(2, out.pageCount())
            assertTrue(Regex("BT[\\s\\S]*Tj[\\s\\S]*ET").containsMatchIn(String(pageContentBytes(out.page(0)), Charsets.ISO_8859_1)))
        }
    }

    @Test fun arrangeKeepsEachPageItsLabelWhenPagesMoveOrGo() {
        val doc = makePdf(4, "A")
        val ctx = doc.context
        doc.catalog.set(
            "PageLabels",
            ctx.dict("Nums" to ctx.array(PdfNumber(0.0), ctx.dict("S" to PdfName.of("r")), PdfNumber(2.0), ctx.dict("S" to PdfName.of("D"), "P" to PdfHexString.fromText("A-")))),
        )
        val out = load(arrangePdf(doc.saveClassic(), listOf(2 to null, 0 to null, 1 to null, 3 to null)))
        assertEquals(listOf(listOf(0, "D", "A-", 1), listOf(1, "r", null, 1), listOf(3, "D", "A-", 2)), labelRanges(out))
    }

    @Test fun arrangeRemovesLinksToRemovedPagesFromThePagesItKeeps() {
        val doc = makePdf(3, "A")
        val (p0, p1, p2) = doc.pages()
        addInternalLink(doc, p0, p1)
        addInternalLink(doc, p0, p2)
        val ctx = doc.context
        val rect = ctx.array(PdfNumber(0.0), PdfNumber(0.0), PdfNumber(9.0), PdfNumber(9.0))
        addAnnot(p2, ctx.register(ctx.dict("Type" to PdfName.of("Annot"), "Subtype" to PdfName.of("Link"), "Rect" to rect, "A" to ctx.dict("S" to PdfName.of("GoTo"), "D" to PdfHexString.fromText("mid")))))
        addAnnot(p2, ctx.register(ctx.dict("Type" to PdfName.of("Annot"), "Subtype" to PdfName.of("Link"), "Rect" to rect, "A" to ctx.dict("S" to PdfName.of("URI"), "URI" to PdfHexString.fromText("https://example.com")))))
        doc.catalog.set("Names", ctx.dict("Dests" to ctx.dict("Names" to ctx.array(PdfHexString.fromText("mid"), ctx.array(p1.ref, PdfName.of("Fit"))))))

        val out = load(arrangePdf(doc.saveClassic(), listOf(2 to null, 0 to null)))
        fun targets(k: Int) = (out.page(k).node.lookup("Annots") as PdfArray).items.map { r ->
            val annot = out.context.lookup(r) as PdfDict
            val dest = annot.lookup("Dest") as? PdfArray
            if (dest != null) out.pages().indexOfFirst { it.ref == dest.get(0) } else ((annot.lookup("A") as PdfDict).lookup("S") as PdfName).toString()
        }
        assertEquals(listOf(0), targets(1))
        assertEquals(listOf("/URI"), targets(0))
    }

    @Test fun arrangeUnlinksOutlineItemsThatPointToRemovedPages() {
        val doc = makePdf(4, "A")
        val ctx = doc.context
        val (p0, p1, p2) = doc.pages().map { it.ref }
        val root = ctx.nextRef()
        val part = ctx.nextRef()
        val kid0 = ctx.nextRef()
        val kid1 = ctx.nextRef()
        val gone = ctx.nextRef()
        val named = ctx.nextRef()
        fun item(title: String, vararg extra: Pair<String, PdfObject>) = ctx.dict("Title" to PdfHexString.fromText(title), *extra)
        fun fit(p: com.pagepatch.core.pdf.PdfRef) = ctx.array(p, PdfName.of("Fit"))
        ctx.assign(root, ctx.dict("Type" to PdfName.of("Outlines"), "First" to part, "Last" to named, "Count" to PdfNumber(5.0)))
        ctx.assign(part, item("Part", "Parent" to root, "Next" to gone, "First" to kid0, "Last" to kid1, "Count" to PdfNumber(2.0), "Dest" to fit(p1)))
        ctx.assign(kid0, item("Kid 0", "Parent" to part, "Next" to kid1, "Dest" to fit(p0)))
        val xyz = ctx.array(p1, PdfName.of("XYZ"), PdfNumber(0.0), PdfNumber(700.0), PdfNumber(0.0))
        ctx.assign(kid1, item("Kid 1", "Parent" to part, "Prev" to kid0, "A" to ctx.dict("S" to PdfName.of("GoTo"), "D" to xyz)))
        ctx.assign(gone, item("Page 3", "Parent" to root, "Prev" to part, "Next" to named, "Dest" to fit(p2)))
        ctx.assign(named, item("Named", "Parent" to root, "Prev" to gone, "Dest" to PdfName.of("there")))
        doc.catalog.set("Dests", ctx.dict("there" to fit(p1)))
        doc.catalog.set("Outlines", root)

        val out = load(arrangePdf(doc.saveClassic(), listOf(2 to null, 0 to null, 3 to null)))
        val outlines = out.catalog.lookup("Outlines") as PdfDict
        fun titles(first: PdfObject?): List<Any> {
            val res = ArrayList<Any>()
            var cur = out.context.lookup(first)
            while (cur is PdfDict) {
                val kids = titles(cur.get("First"))
                val title = text(cur.lookup("Title"))!!
                res.add(if (kids.isNotEmpty()) mapOf(title to kids, "count" to (cur.lookup("Count") as PdfNumber).value.toInt()) else title)
                cur = out.context.lookup(cur.get("Next"))
            }
            return res
        }
        assertEquals(listOf(mapOf("Part" to listOf("Kid 0"), "count" to 1), "Page 3"), titles(outlines.get("First")))
        assertEquals(3.0, (outlines.lookup("Count") as PdfNumber).value, 0.0)
        val partOut = outlines.lookup("First") as PdfDict
        assertFalse(partOut.has(PdfName.of("Dest")))
        assertSame(out.context.lookup(partOut.get("Next")), out.context.lookup(outlines.get("Last")))
        val pageOut = out.context.lookup(outlines.get("Last")) as PdfDict
        assertFalse(pageOut.has(PdfName.of("Next")))
        assertSame(out.page(0).ref, (pageOut.lookup("Dest") as PdfArray).get(0))
    }
}
