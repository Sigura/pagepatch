package com.pagepatch.core

import com.pagepatch.core.edit.copyPage
import com.pagepatch.core.pdf.ObjectCopier
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfBool
import com.pagepatch.core.pdf.PdfContext
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfPage
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfString
import com.pagepatch.core.pdf.saveClassic
import com.pagepatch.core.pdf.saveWithObjectStreams
import com.pagepatch.core.save.snapshotObjects
import com.pagepatch.core.save.writeIncremental

/** Port of merge.ts: merging files and arranging the pages of one. */

sealed class MergeItem {
    /**
     * A file. `pages`: 1-based page ranges ("1-3,5,8-"), all pages when null. `name`: title of the file's top-level
     * bookmark. `rotate`: degrees (a multiple of 90) added to each copied page's rotation.
     */
    class File(val file: ByteArray, val pages: String? = null, val password: String? = null, val name: String? = null, val rotate: Int = 0) : MergeItem()
    /** An empty page the size of the page before it as shown (the page after it when it comes first; A4 if there is none). */
    object Blank : MergeItem()
    /** A copy of output page `copy` (0-based, an earlier page; negative counts back, -1 = the page before). */
    class Copy(val copy: Int) : MergeItem()
}

private val A4 = doubleArrayOf(595.28, 841.89)
private const val PLACEHOLDER = "PdfToolkitSrcPage"

private class OutlineNode(val title: PdfObject, val dest: PdfArray?, val color: PdfObject? = null, val flags: PdfObject? = null, val children: List<OutlineNode>)

private fun isText(o: PdfObject?) = o is PdfString || o is PdfHexString
private fun textOf(o: PdfObject?): String? = when (o) { is PdfString -> o.decodeText(); is PdfHexString -> o.decodeText(); else -> null }
private fun name(o: PdfObject?) = (o as? PdfName)?.decodeText()
private fun rotated(angle: Double, by: Int) = (((angle + by) % 360) + 360) % 360

/**
 * Reorders, removes and rotates the pages of a file in place (`page`: 0-based index; `rotate` is added to
 * the page's rotation). The catalog, /Info, XMP and outlines stay (outline items and links to removed pages
 * are unlinked); an unencrypted file gets an incremental update. Pages left out stay in the file but not in
 * the page tree.
 */
fun arrangePdf(bytes: ByteArray, order: List<Pair<Int, Int?>>): ByteArray {
    val loaded = loadPdf(bytes)
    val doc = loaded.doc
    val snapshot = if (loaded.decrypted) null else snapshotObjects(doc.context)
    val pages = doc.pages()
    val treeRef = doc.catalog.get("Pages") as? PdfRef ?: throw PdfError(PdfError.Code.INVALID_PDF, "The page tree is not an indirect object")
    val refs = order.map { (k, rotate) ->
        val page = pages.getOrNull(k) ?: throw PdfError(PdfError.Code.INVALID_EDIT, "Page ${k + 1} does not exist (${pages.size} pages)")
        // Inherited attributes move to the page, as it may leave the node it inherited them from.
        for (key in listOf("Resources", "MediaBox", "CropBox", "Rotate")) {
            val v = page.node.inheritable(key)
            if (v != null && page.node.get(key) == null) page.node.set(key, v)
        }
        if (rotate != null && rotate != 0) page.setRotation(rotated(page.rotation(), rotate))
        page.node.set("Parent", treeRef)
        page.ref
    }
    val tree = doc.catalog.pages()
    tree.set("Kids", doc.context.array(*refs.toTypedArray()))
    tree.set("Count", PdfNumber(refs.size.toDouble()))
    doc.invalidatePages()
    val kept = refs.toSet()
    val removed = pages.map { it.ref }.filter { it !in kept }.toSet()
    pruneOutline(doc, removed)
    pruneLinks(doc, refs, removed)
    val label = readPageLabels(doc)
    if (label != null) writePageLabels(doc, order.map { (page, _) -> label(page) })
    return if (snapshot != null) writeIncremental(bytes, doc.context, snapshot) else doc.saveClassic()
}

/** pdf-lib's `PDFDocument.create()`: a page tree and a catalog, nothing else. */
fun createPdfDocument(): PdfDocument {
    val ctx = PdfContext()
    val tree = com.pagepatch.core.pdf.PdfPageTree(ctx, LinkedHashMap())
    tree.set("Type", PdfName.of("Pages"))
    tree.set("Kids", ctx.array())
    tree.set("Count", PdfNumber(0.0))
    val treeRef = ctx.register(tree)
    val catalog = com.pagepatch.core.pdf.PdfCatalog(ctx, LinkedHashMap())
    catalog.set("Type", PdfName.of("Catalog"))
    catalog.set("Pages", treeRef)
    ctx.trailerInfo.root = ctx.register(catalog)
    return PdfDocument(ctx)
}

/** pdf-lib's getInfoDict: the document's /Info, created when it has none. */
fun infoDict(doc: PdfDocument): PdfDict {
    (doc.context.lookup(doc.context.trailerInfo.info) as? PdfDict)?.let { return it }
    val info = PdfDict(doc.context)
    doc.context.trailerInfo.info = doc.context.register(info)
    return info
}

fun mergePdfs(inputs: List<MergeItem>, checkCancel: () -> Unit = {}): ByteArray {
    if (inputs.isEmpty()) throw PdfError(PdfError.Code.INVALID_RANGE, "No input files")
    val out = createPdfDocument()
    infoDict(out).set("Producer", PdfHexString.fromText("pdf-toolkit"))
    val fileOutlines = ArrayList<OutlineNode>()
    val usedFieldNames = HashSet<String>()
    val fieldRoots = ArrayList<PdfRef>()
    var acroDr: PdfDict? = null
    var acroDa: PdfObject? = null
    var needAppearances = false

    fun shownSize(page: PdfPage): DoubleArray =
        if (page.rotation() % 180 != 0.0) doubleArrayOf(page.height(), page.width()) else doubleArrayOf(page.width(), page.height())
    var leadingBlanks = 0
    // Page label of each output page from its file (null: a blank, a copy or a file without labels).
    val labels = ArrayList<PageLabel?>()
    for ((fileIndex, input) in inputs.withIndex()) {
        checkCancel()
        when (input) {
            is MergeItem.Blank -> {
                if (out.pageCount() > 0) {
                    val s = shownSize(out.page(out.pageCount() - 1))
                    out.addPage(s[0], s[1])
                    labels.add(null)
                } else leadingBlanks++
                continue
            }
            is MergeItem.Copy -> {
                val count = leadingBlanks + out.pageCount()
                val target = if (input.copy < 0) count + input.copy else input.copy
                if (target < 0 || target >= count) {
                    val what = if (input.copy < 0) "the page ${-input.copy} back" else "page ${input.copy + 1}"
                    throw PdfError(PdfError.Code.INVALID_RANGE, "Copy of $what: $count page${if (count == 1) " comes" else "s come"} before it")
                }
                val k = target - leadingBlanks
                // A leading blank only gets its size once the first real page exists.
                if (k >= 0) copyPage(out, k)
                else if (out.pageCount() > 0) shownSize(out.page(0)).let { out.addPage(it[0], it[1]) }
                else {
                    leadingBlanks++
                    continue
                }
                labels.add(null)
                continue
            }
            is MergeItem.File -> {}
        }
        val src = try {
            loadPdf(input.file, input.password).doc
        } catch (e: PdfError) {
            throw PdfError(e.code, "File ${fileIndex + 1}: ${e.message}", mapOf("fileIndex" to fileIndex))
        }
        val indices = parsePageRanges(input.pages, src.pageCount())
        val srcPages = src.pages()
        val srcRefIndex = HashMap<PdfRef, Int>()
        srcPages.forEachIndexed { i, p -> if (p.ref !in srcRefIndex) srcRefIndex[p.ref] = i }
        val resolveDest = makeDestResolver(src)

        for (idx in LinkedHashSet(indices)) {
            val annots = srcPages[idx].node.lookup("Annots") as? PdfArray ?: continue
            for (a in 0 until annots.size()) {
                val annot = annots.lookup(a) as? PdfDict ?: continue
                annot.delete(PdfName.of("P"))
                rewriteAnnotDest(annot, resolveDest, srcRefIndex)
            }
        }

        val srcLabel = readPageLabels(src)
        labels.addAll(indices.map { k -> srcLabel?.invoke(k) })
        val copier = ObjectCopier(src.context, out.context)
        val copied = indices.map { i ->
            val node = copier.copy(srcPages[i].node) as com.pagepatch.core.pdf.PdfPageLeaf
            PdfPage(node, out.context.register(node))
        }
        val firstOutputRef = HashMap<Int, PdfRef>()
        copied.forEachIndexed { k, page ->
            if (input.rotate != 0) page.setRotation(rotated(page.rotation(), input.rotate))
            out.addPage(page)
            firstOutputRef.putIfAbsent(indices[k], page.ref)
        }

        for (page in copied) {
            val annots = page.node.lookup("Annots") as? PdfArray ?: continue
            for (a in annots.size() - 1 downTo 0) {
                val annot = annots.lookup(a) as? PdfDict ?: continue
                if (!finalizeAnnotDest(annot, firstOutputRef)) {
                    annots.remove(a)
                    continue
                }
                if (name(annot.lookup("Subtype")) == "Widget") {
                    annot.set("P", page.ref)
                    val root = fieldRoot(out, annots.get(a))
                    if (root != null && root !in fieldRoots) {
                        renameField(out, root, usedFieldNames)
                        fieldRoots.add(root)
                    }
                }
            }
        }

        val srcAcro = src.catalog.lookup("AcroForm") as? PdfDict
        if (srcAcro != null) {
            val acroCopier = ObjectCopier(src.context, out.context)
            val dr = srcAcro.lookup("DR") as? PdfDict
            if (dr != null) acroDr = mergeResourceDicts(out, acroDr, acroCopier.copy(dr))
            if (acroDa == null) acroDa = srcAcro.lookup("DA")
            val na = srcAcro.lookup("NeedAppearances")
            if (na is PdfBool && na.value) needAppearances = true
        }

        val children = readOutline(src, resolveDest, srcRefIndex, firstOutputRef)
        val firstPage = copied.firstOrNull()?.ref
        val title = input.name ?: textOf(infoDict(src).lookup("Title")) ?: "Document ${fileIndex + 1}"
        fileOutlines.add(OutlineNode(PdfHexString.fromText(title), firstPage?.let { out.context.array(it, PdfName.of("Fit")) }, children = children))
    }

    val size = if (out.pageCount() > 0) shownSize(out.page(0)) else A4
    repeat(leadingBlanks) { out.insertPage(0, out.createPage(size[0], size[1])) }
    repeat(leadingBlanks) { labels.add(0, null) }
    if (labels.any { it != null }) writePageLabels(out, labels)

    if (fieldRoots.isNotEmpty()) {
        val acro = out.context.dict("Fields" to out.context.array(*fieldRoots.toTypedArray()))
        acroDr?.let { acro.set("DR", it) }
        acroDa?.let { acro.set("DA", it) }
        if (needAppearances) acro.set("NeedAppearances", PdfBool.TRUE)
        out.catalog.set("AcroForm", out.context.register(acro))
    }
    writeOutline(out, fileOutlines)
    return out.saveWithObjectStreams()
}

/** A page's label as a /PageLabels range gives it: style, prefix and its own number. */
class PageLabel(val style: String?, val prefix: String?, val n: Double)

/** The label of each page index from the catalog's /PageLabels number tree, or null when there is none. */
private fun readPageLabels(doc: PdfDocument): ((Int) -> PageLabel)? {
    val root = doc.catalog.lookup("PageLabels") as? PdfDict ?: return null
    class Range(val start: Double, val style: String?, val prefix: String?, val first: Double)
    val ranges = ArrayList<Range>()
    fun walk(node: PdfDict, depth: Int) {
        if (depth > 32) return
        val nums = node.lookup("Nums") as? PdfArray
        var i = 0
        while (nums != null && i + 1 < nums.size()) {
            val key = nums.lookup(i)
            val dict = nums.lookup(i + 1)
            if (key is PdfNumber && dict is PdfDict) {
                val st = dict.lookup("St")
                ranges.add(Range(key.value, name(dict.lookup("S")), textOf(dict.lookup("P")), if (st is PdfNumber) st.value else 1.0))
            }
            i += 2
        }
        val kids = node.lookup("Kids") as? PdfArray
        for (k in 0 until (kids?.size() ?: 0)) (kids!!.lookup(k) as? PdfDict)?.let { walk(it, depth + 1) }
    }
    walk(root, 0)
    if (ranges.isEmpty()) return null
    val sorted = ranges.sortedBy { it.start }
    return { page ->
        val r = sorted.lastOrNull { it.start <= page }
        // Pages before the first range have no label; they show as their position.
        if (r == null) PageLabel("D", null, page + 1.0) else PageLabel(r.style, r.prefix, r.first + page - r.start)
    }
}

/** Writes /PageLabels with a new range wherever a page doesn't continue the previous one; null: decimal page position. */
private fun writePageLabels(doc: PdfDocument, labels: List<PageLabel?>) {
    val ctx = doc.context
    val nums = ArrayList<PdfObject>()
    var prev: PageLabel? = null
    labels.forEachIndexed { i, l ->
        val cur = l ?: PageLabel("D", null, i + 1.0)
        val p = prev
        if (p == null || p.style != cur.style || p.prefix != cur.prefix || cur.n != p.n + 1) {
            val dict = PdfDict(ctx)
            cur.style?.let { dict.set("S", PdfName.of(it)) }
            cur.prefix?.let { dict.set("P", PdfHexString.fromText(it)) }
            if (cur.n != 1.0) dict.set("St", PdfNumber(cur.n))
            nums.add(PdfNumber(i.toDouble()))
            nums.add(dict)
        }
        prev = cur
    }
    doc.catalog.set("PageLabels", ctx.dict("Nums" to PdfArray(ctx, nums)))
}

private typealias DestResolver = (PdfObject?) -> PdfArray?

private fun makeDestResolver(doc: PdfDocument): DestResolver {
    val catalog = doc.catalog
    val oldDests = catalog.lookup("Dests") as? PdfDict
    val names = catalog.lookup("Names") as? PdfDict
    val destTree = names?.lookup("Dests") as? PdfDict
    fun fromValue(v: PdfObject?): PdfArray? = when (val r = doc.context.lookup(v)) {
        is PdfArray -> r
        is PdfDict -> r.lookup("D") as? PdfArray
        else -> null
    }
    return { d ->
        when (val v = doc.context.lookup(d)) {
            is PdfArray -> v
            is PdfName -> fromValue(oldDests?.get(v))
            is PdfString, is PdfHexString -> if (destTree != null) fromValue(lookupNameTree(doc, destTree, textOf(v)!!, 0)) else null
            else -> null
        }
    }
}

private fun lookupNameTree(doc: PdfDocument, node: PdfDict, key: String, depth: Int): PdfObject? {
    if (depth > 32) return null
    val names = node.lookup("Names") as? PdfArray
    if (names != null) {
        var i = 0
        while (i + 1 < names.size()) {
            val k = names.lookup(i)
            if (isText(k) && textOf(k) == key) return names.get(i + 1)
            i += 2
        }
    }
    val kids = node.lookup("Kids") as? PdfArray ?: return null
    for (i in 0 until kids.size()) {
        val kid = kids.lookup(i) as? PdfDict ?: continue
        val limits = kid.lookup("Limits") as? PdfArray
        if (limits != null) {
            val lo = textOf(limits.lookup(0)) ?: ""
            val hi = textOf(limits.lookup(1)) ?: "\uFFFF"
            if (key < lo || key > hi) continue
        }
        lookupNameTree(doc, kid, key, depth + 1)?.let { return it }
    }
    return null
}

/** Replaces the page reference of an internal destination with a placeholder name so the copier
 * doesn't drag the target page (and its whole page tree) along as an orphan object. */
private fun placeholderDest(dest: PdfArray, srcRefIndex: Map<PdfRef, Int>, ctx: PdfContext): PdfArray? {
    val target = dest.get(0) as? PdfRef ?: return null
    val idx = srcRefIndex[target] ?: return null
    val items = arrayListOf<PdfObject>(PdfName.of("$PLACEHOLDER$idx"))
    for (i in 1 until dest.size()) {
        val v = dest.lookup(i)
        items.add(if (v is PdfNumber || v is PdfName) v else PdfNumber(0.0))
    }
    return PdfArray(ctx, items)
}

private fun rewriteAnnotDest(annot: PdfDict, resolve: DestResolver, srcRefIndex: Map<PdfRef, Int>) {
    val ctx = annot.context
    val dest = annot.get("Dest")
    if (dest != null) {
        val ph = resolve(dest)?.let { placeholderDest(it, srcRefIndex, ctx) }
        if (ph != null) annot.set("Dest", ph) else annot.delete(PdfName.of("Dest"))
    }
    val action = annot.lookup("A")
    if (action is PdfDict && name(action.lookup("S")) == "GoTo") {
        val ph = resolve(action.get("D"))?.let { placeholderDest(it, srcRefIndex, ctx) }
        val copy = action.clone()
        if (ph != null) copy.set("D", ph) else copy.delete(PdfName.of("D"))
        annot.set("A", copy)
    }
}

/** Resolves placeholders to output pages. Returns false for a link whose target page was dropped. */
private fun finalizeAnnotDest(annot: PdfDict, firstOutputRef: Map<Int, PdfRef>): Boolean {
    fun fix(arr: PdfObject?): Boolean? {
        if (arr !is PdfArray) return null
        val head = name(arr.get(0)) ?: return null
        if (!head.startsWith(PLACEHOLDER)) return null
        val ref = head.substring(PLACEHOLDER.length).toIntOrNull()?.let { firstOutputRef[it] } ?: return false
        arr.set(0, ref)
        return true
    }
    val isLink = name(annot.lookup("Subtype")) == "Link"
    val destOk = fix(annot.lookup("Dest"))
    val action = annot.lookup("A")
    val actOk = if (action is PdfDict) fix(action.lookup("D")) else null
    if (destOk == false) annot.delete(PdfName.of("Dest"))
    if (actOk == false) annot.delete(PdfName.of("A"))
    return !(isLink && (destOk == false || actOk == false))
}

private fun fieldRoot(doc: PdfDocument, widgetRef: PdfObject): PdfRef? {
    var ref = widgetRef as? PdfRef
    var depth = 0
    while (ref != null && depth < 64) {
        val dict = doc.context.lookup(ref) as? PdfDict ?: return null
        val parent = dict.get("Parent") as? PdfRef ?: return if (dict.has(PdfName.of("T")) || dict.has(PdfName.of("FT"))) ref else null
        ref = parent
        depth++
    }
    return null
}

private fun renameField(doc: PdfDocument, root: PdfRef, used: MutableSet<String>) {
    val dict = doc.context.lookup(root) as? PdfDict ?: return
    val t = dict.lookup("T")
    val base = textOf(t) ?: "field"
    var name = base
    var n = 2
    while (name in used) name = "${base}_${n++}"
    used.add(name)
    if (name != base || t == null) dict.set("T", PdfHexString.fromText(name))
}

private fun mergeResourceDicts(doc: PdfDocument, into: PdfDict?, add: PdfObject): PdfDict? {
    val addDict = doc.context.lookup(add) as? PdfDict ?: return into
    if (into == null) return addDict
    for ((cat, sub) in addDict.entries()) {
        val subDict = doc.context.lookup(sub)
        val existing = into.lookup(cat)
        if (subDict is PdfDict && existing is PdfDict) {
            for ((k, v) in subDict.entries()) if (!existing.has(k)) existing.set(k, v)
        } else if (existing == null) into.set(cat, sub)
    }
    return into
}

private fun readOutline(src: PdfDocument, resolve: DestResolver, srcRefIndex: Map<PdfRef, Int>, firstOutputRef: Map<Int, PdfRef>): List<OutlineNode> {
    val root = src.catalog.lookup("Outlines") as? PdfDict ?: return emptyList()
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<PdfDict, Boolean>())
    fun walk(first: PdfObject?, depth: Int): List<OutlineNode> {
        val nodes = ArrayList<OutlineNode>()
        var cur = src.context.lookup(first)
        while (cur is PdfDict && cur !in seen && depth < 32) {
            seen.add(cur)
            var destArr = resolve(cur.get("Dest"))
            val action = cur.lookup("A")
            if (destArr == null && action is PdfDict && name(action.lookup("S")) == "GoTo") destArr = resolve(action.get("D"))
            var dest: PdfArray? = null
            val target = destArr?.get(0)
            val outRef = (target as? PdfRef)?.let { srcRefIndex[it] }?.let { firstOutputRef[it] }
            if (destArr != null && outRef != null) {
                val items = arrayListOf<PdfObject>(outRef)
                for (i in 1 until destArr.size()) {
                    val v = destArr.lookup(i)
                    items.add(if (v is PdfNumber || v is PdfName) v else PdfNumber(0.0))
                }
                dest = PdfArray(src.context, items)
            }
            val children = walk(cur.get("First"), depth + 1)
            val title = cur.lookup("Title")
            if (dest != null || children.isNotEmpty()) {
                nodes.add(OutlineNode(if (isText(title)) title!! else PdfHexString.fromText(""), dest, cur.lookup("C"), cur.lookup("F"), children))
            }
            cur = src.context.lookup(cur.get("Next"))
        }
        return nodes
    }
    return walk(root.get("First"), 0)
}

/** Removes, in place, link annotations on the `kept` pages whose destination is one of `removed`, as mergePdfs does. */
private fun pruneLinks(doc: PdfDocument, kept: List<PdfRef>, removed: Set<PdfRef>) {
    if (removed.isEmpty()) return
    val resolve = makeDestResolver(doc)
    fun hitsRemoved(d: PdfObject?) = (resolve(d)?.get(0) as? PdfRef)?.let { it in removed } ?: false
    for (ref in kept) {
        val annots = (doc.context.lookup(ref) as? PdfDict)?.lookup("Annots") as? PdfArray ?: continue
        for (a in annots.size() - 1 downTo 0) {
            val annot = annots.lookup(a) as? PdfDict ?: continue
            if (name(annot.lookup("Subtype")) != "Link") continue
            val action = annot.lookup("A")
            val goTo = action is PdfDict && name(action.lookup("S")) == "GoTo"
            if (hitsRemoved(annot.get("Dest")) || (goTo && hitsRemoved((action as PdfDict).get("D")))) annots.remove(a)
        }
    }
}

/**
 * Unlinks, in place, outline items whose destination is one of `removed`. An item that still has children
 * keeps them and loses only its destination. Open/closed state is kept; the counts are recomputed.
 */
private fun pruneOutline(doc: PdfDocument, removed: Set<PdfRef>) {
    val root = doc.catalog.lookup("Outlines") as? PdfDict
    if (root == null || removed.isEmpty()) return
    val resolve = makeDestResolver(doc)
    val ctx = doc.context
    fun children(parent: PdfDict, seen: MutableSet<PdfDict>): List<Pair<PdfRef, PdfDict>> {
        val out = ArrayList<Pair<PdfRef, PdfDict>>()
        var ref = parent.get("First")
        while (ref is PdfRef && out.size < 100_000) {
            val item = ctx.lookup(ref) as? PdfDict ?: break
            if (item in seen) break
            seen.add(item)
            out.add(ref to item)
            ref = item.get("Next")
        }
        return out
    }
    fun goTo(item: PdfDict): Boolean {
        val a = item.lookup("A")
        return a is PdfDict && name(a.lookup("S")) == "GoTo"
    }
    fun dangles(item: PdfDict): Boolean {
        val action = item.lookup("A")
        val dest = resolve(item.get("Dest")) ?: if (goTo(item)) resolve((action as PdfDict).get("D")) else null
        return (dest?.get(0) as? PdfRef)?.let { it in removed } ?: false
    }
    fun identitySet() = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<PdfDict, Boolean>())
    fun anyDangles(parent: PdfDict, seen: MutableSet<PdfDict>): Boolean = children(parent, seen).any { (_, item) -> dangles(item) || anyDangles(item, seen) }
    if (!anyDangles(root, identitySet())) return
    val seen = identitySet()
    // Returns the number of items shown below `parent` when it is open.
    fun prune(parent: PdfDict): Int {
        val keep = ArrayList<Pair<PdfRef, PdfDict>>()
        var shown = 0
        for ((ref, item) in children(parent, seen)) {
            val below = prune(item)
            val hasKids = item.get("First") is PdfRef
            if (dangles(item)) {
                if (!hasKids) continue
                item.delete(PdfName.of("Dest"))
                if (goTo(item)) item.delete(PdfName.of("A"))
            }
            keep.add(ref to item)
            if (hasKids) {
                val open = ((item.lookup("Count") as? PdfNumber)?.value ?: 0.0) > 0
                item.set("Count", PdfNumber((if (open) below else -below).toDouble()))
                shown += if (open) below else 0
            }
            shown += 1
        }
        keep.forEachIndexed { i, (_, item) ->
            if (i > 0) item.set("Prev", keep[i - 1].first) else item.delete(PdfName.of("Prev"))
            if (i < keep.size - 1) item.set("Next", keep[i + 1].first) else item.delete(PdfName.of("Next"))
        }
        if (keep.isNotEmpty()) {
            parent.set("First", keep[0].first)
            parent.set("Last", keep[keep.size - 1].first)
        } else {
            parent.delete(PdfName.of("First"))
            parent.delete(PdfName.of("Last"))
            parent.delete(PdfName.of("Count"))
        }
        return shown
    }
    root.set("Count", PdfNumber(prune(root).toDouble()))
}

private fun writeOutline(doc: PdfDocument, top: List<OutlineNode>) {
    if (top.isEmpty()) return
    val ctx = doc.context
    val rootRef = ctx.nextRef()
    class Built(val first: PdfRef, val last: PdfRef, val count: Int)
    fun build(nodes: List<OutlineNode>, parent: PdfRef): Built {
        val refs = nodes.map { ctx.nextRef() }
        nodes.forEachIndexed { i, node ->
            val dict = PdfDict(ctx)
            dict.set("Title", node.title)
            dict.set("Parent", parent)
            if (i > 0) dict.set("Prev", refs[i - 1])
            if (i < nodes.size - 1) dict.set("Next", refs[i + 1])
            node.dest?.let { dict.set("Dest", it.clone(ctx)) }
            if (node.color is PdfArray) dict.set("C", node.color.clone(ctx))
            if (node.flags is PdfNumber) dict.set("F", node.flags)
            if (node.children.isNotEmpty()) {
                val sub = build(node.children, refs[i])
                dict.set("First", sub.first)
                dict.set("Last", sub.last)
                dict.set("Count", PdfNumber(-sub.count.toDouble()))
            }
            ctx.assign(refs[i], dict)
        }
        return Built(refs[0], refs[refs.size - 1], nodes.size)
    }
    val res = build(top, rootRef)
    ctx.assign(rootRef, ctx.dict("Type" to PdfName.of("Outlines"), "First" to res.first, "Last" to res.last, "Count" to PdfNumber(res.count.toDouble())))
    doc.catalog.set("Outlines", rootRef)
}

/**
 * A page of the Merge & Pages list: page `pageIndex` of input file `file`, or a blank page (`file` -1). `rotate`:
 * degrees added to the page's rotation. `copyOf`: the key of the page it duplicates, so the merge shares its content.
 */
data class PageItem(val key: String, val file: Int, val pageIndex: Int, val rotate: Int = 0, val copyOf: String? = null) {
    val blank: Boolean get() = file < 0
}

/**
 * Port of the web's `toSegments`: the page order as merge inputs, one per run of consecutive pages of a file ("1-3").
 * A duplicate whose source comes earlier with the same rotation becomes a copy of that output page. `file(k)` is
 * input file k without its page range.
 */
fun toMergeItems(pages: List<PageItem>, file: (Int) -> MergeItem.File): List<MergeItem> {
    val out = ArrayList<MergeItem>()
    var run: IntArray? = null // file, start, end, rotate
    fun flush() {
        val r = run ?: return
        val f = file(r[0])
        out.add(MergeItem.File(f.file, if (r[1] == r[2]) "${r[1] + 1}" else "${r[1] + 1}-${r[2] + 1}", f.password, f.name, r[3]))
        run = null
    }
    for ((i, p) in pages.withIndex()) {
        val src = p.copyOf?.let { k -> pages.indexOfFirst { it.key == k } } ?: -1
        if (src in 0 until i && pages[src].rotate == p.rotate) {
            flush()
            out.add(MergeItem.Copy(src))
            continue
        }
        if (p.blank) {
            flush()
            out.add(MergeItem.Blank)
            continue
        }
        val r = run
        if (r != null && r[0] == p.file && r[3] == p.rotate && p.pageIndex == r[2] + 1) {
            r[2] = p.pageIndex
            continue
        }
        flush()
        run = intArrayOf(p.file, p.pageIndex, p.pageIndex, p.rotate)
    }
    flush()
    return out
}

/** `name`, or `name (2).pdf` and so on when an earlier entry took it (case ignored, as zip tools compare). */
fun uniqueName(name: String, used: MutableSet<String>): String {
    var candidate = name
    var n = 2
    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
    while (candidate.lowercase() in used) candidate = "${name.substring(0, dot)} (${n++})${name.substring(dot)}"
    used.add(candidate.lowercase())
    return candidate
}

/** Every `n` pages as one part, numbered `<base>-part01.pdf` (as many digits as the last number has). */
fun splitEvery(pages: List<PageItem>, n: Int, base: String): List<Pair<String, List<PageItem>>> {
    require(n >= 1)
    val count = (pages.size + n - 1) / n
    val digits = count.toString().length
    return (0 until count).map { k -> "$base-part${(k + 1).toString().padStart(digits, '0')}.pdf" to pages.subList(k * n, minOf(pages.size, (k + 1) * n)) }
}

/** A zip of the named files, deflated, in order. */
fun writeZip(entries: List<Pair<String, ByteArray>>): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    java.util.zip.ZipOutputStream(out).use { zip ->
        for ((name, bytes) in entries) {
            zip.putNextEntry(java.util.zip.ZipEntry(name))
            zip.write(bytes)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}
