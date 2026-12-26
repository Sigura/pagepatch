package com.pagepatch.core.fonts

import com.pagepatch.core.json.Json

/** Tables exported from the reference engine's dependencies by scripts/goldens/engine-data.mts. */
internal object ReferenceData {
    private fun load(name: String): Json {
        val stream = ReferenceData::class.java.getResourceAsStream("/com/pagepatch/core/data/$name")
            ?: error("missing reference data $name (run scripts/export-goldens.sh)")
        return Json.parse(stream.use { it.readBytes().toString(Charsets.UTF_8) })
    }

    val encodings: Json by lazy { load("encodings.json") }
    val std14: Json by lazy { load("std14.json") }
    val cff: Json by lazy { load("cff.json") }
}

/** Standard-14 AFM metrics (@pdf-lib/standard-fonts). */
class StdFontMetrics private constructor(private val json: Json) {
    private fun num(key: String): Double? = (json.obj[key] as? Json.Num)?.value
    val ascender = num("Ascender")
    val descender = num("Descender")
    val capHeight = num("CapHeight")
    val xHeight = num("XHeight")
    val italicAngle = num("ItalicAngle")
    val stdVW = num("StdVW")
    private val widths: Map<String, Double> = json.obj["CharWidths"]!!.obj.mapValues { it.value.num }

    fun widthOfGlyph(name: String): Double? = widths[name]

    companion object {
        private val cache = HashMap<String, StdFontMetrics>()
        val NAMES: List<String> by lazy { ReferenceData.std14.obj.keys.toList() }

        fun load(name: String): StdFontMetrics = synchronized(cache) {
            cache.getOrPut(name) { StdFontMetrics(ReferenceData.std14.obj[name] ?: error("not a standard-14 font: $name")) }
        }
    }
}
