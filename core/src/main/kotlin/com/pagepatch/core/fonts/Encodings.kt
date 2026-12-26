package com.pagepatch.core.fonts

import com.pagepatch.core.json.Json

/** Port of fonts/encodings.ts; the tables themselves come from the reference (ReferenceData). */
object Encodings {
    val NAME_TO_UNICODE: Map<String, String> by lazy { pairs("nameToUnicode") }
    val UNICODE_TO_NAME: Map<String, String> by lazy { pairs("unicodeToName") }

    private fun pairs(key: String): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        for (p in ReferenceData.encodings.obj[key]!!.arr) m[p.arr[0].str] = p.arr[1].str
        return m
    }

    private val base: Map<String, Array<String?>> by lazy {
        ReferenceData.encodings.obj["base"]!!.obj.mapValues { (_, t) -> Array(256) { i -> (t.arr.getOrNull(i) as? Json.Str)?.value } }
    }

    /** StandardEncoding, WinAnsiEncoding, MacRomanEncoding, MacExpertEncoding, SymbolEncoding, ZapfDingbatsEncoding. */
    fun baseEncoding(name: String): Array<String?>? = base[name]

    val standard: Array<String?> get() = base.getValue("StandardEncoding")

    private val UNI = Regex("^uni((?:[0-9A-F]{4})+)$")
    private val U = Regex("^u([0-9A-F]{4,6})$")

    /** Glyph name → Unicode, following the AGL specification rules for uniXXXX / uXXXX[XX] / suffixes. */
    fun glyphNameToUnicode(name: String): String? {
        NAME_TO_UNICODE[name]?.let { if (it.isNotEmpty()) return it }
        val base = name.split('.')[0]
        if (base != name) return glyphNameToUnicode(base)
        if (base.contains('_')) {
            val parts = base.split('_').map { glyphNameToUnicode(it) }
            return if (parts.all { it != null }) parts.joinToString("") else null
        }
        UNI.find(base)?.let { m ->
            val hex = m.groupValues[1]
            val sb = StringBuilder()
            for (i in hex.indices step 4) sb.append(hex.substring(i, i + 4).toInt(16).toChar())
            return sb.toString()
        }
        U.find(base)?.let { m ->
            val cp = m.groupValues[1].toInt(16)
            return if (cp <= 0x10ffff) String(Character.toChars(cp)) else null
        }
        return null
    }

    fun unicodeToGlyphName(ch: String): String {
        UNICODE_TO_NAME[ch]?.let { if (it.isNotEmpty()) return it }
        val cp = if (ch.isEmpty()) 0 else ch.codePointAt(0)
        return if (cp > 0xffff) "u" + Integer.toHexString(cp).uppercase() else "uni" + Integer.toHexString(cp).uppercase().padStart(4, '0')
    }
}
