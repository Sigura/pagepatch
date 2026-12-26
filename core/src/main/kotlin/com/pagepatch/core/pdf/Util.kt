package com.pagepatch.core.pdf

/** Port of pdf/util.ts. */
fun resolve(ctx: PdfContext, o: PdfObject?): PdfObject? {
    var cur = o
    var i = 0
    while (cur is PdfRef && i < 32) { cur = ctx.lookup(cur); i++ }
    return cur
}

fun getNum(dict: PdfDict?, key: String, dflt: Double): Double = (dict?.lookup(key) as? PdfNumber)?.value ?: dflt

fun getName(dict: PdfDict?, key: String): String? = (dict?.lookup(key) as? PdfName)?.decodeText()

fun getDict(dict: PdfDict?, key: String): PdfDict? = when (val v = dict?.lookup(key)) {
    is PdfDict -> v
    is PdfStream -> v.dict
    else -> null
}

fun getArray(dict: PdfDict?, key: String): PdfArray? = dict?.lookup(key) as? PdfArray

fun getStream(dict: PdfDict?, key: String): PdfStream? = dict?.lookup(key) as? PdfStream

fun numbers(arr: PdfArray?): DoubleArray {
    if (arr == null) return DoubleArray(0)
    return DoubleArray(arr.size()) { (arr.lookup(it) as? PdfNumber)?.value ?: 0.0 }
}

fun textOf(o: PdfObject?): String? = when (o) {
    is PdfString -> o.decodeText()
    is PdfHexString -> o.decodeText()
    is PdfName -> o.decodeText()
    else -> null
}

/** Decoded (filter-free) bytes of any stream object. */
fun streamBytes(s: PdfStream): ByteArray = when (s) {
    is PdfRawStream -> Filters.decode(s)
    else -> throw IllegalArgumentException("unknown stream type ${s::class.simpleName}")
}
