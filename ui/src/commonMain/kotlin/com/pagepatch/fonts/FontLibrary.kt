package com.pagepatch.fonts

import com.pagepatch.core.fonts.FontFace
import com.pagepatch.core.fonts.FontSource
import com.pagepatch.core.fonts.UnsupportedFontException
import com.pagepatch.core.fonts.describeFile
import com.pagepatch.core.fonts.describeUserFont
import com.pagepatch.core.json.Json
import java.io.File

/**
 * A font file the app ships: `name` is the path a [FontFace] keeps as its file, `family` the folder it comes in
 * (one per family, with its licence), `stamp` changes when the file does.
 */
class BundledFont(val name: String, val family: String, val stamp: String, val read: () -> ByteArray, val license: () -> String?)

/**
 * The fonts edits may embed, in ranking order: fonts the user added (copied to `userDir`), the bundled set, then
 * the system fonts. Each file is described once; the index is cached in `indexFile` and a file is described again
 * only when its stamp changes. Call `list` off the main thread: the first one reads every font.
 */
abstract class FontLibrary(
    private val userDir: File,
    private val indexFile: File,
    private val systemFonts: () -> List<File>,
) : FontSource {
    /** Font files that could not be read, with the reason, for the font picker to show. */
    val unreadable = ArrayList<Pair<String, String>>()

    @Volatile private var faces: List<FontFace>? = null

    /** The fonts the app ships, one entry per file. */
    abstract fun bundled(): List<BundledFont>

    /** A bundled font file's bytes, by the name [bundled] gave it. */
    protected abstract fun readBundled(name: String): ByteArray

    override fun list(): List<FontFace> = faces ?: synchronized(this) { faces ?: index().also { faces = it } }

    /**
     * Copies a font the user picked into the user folder, where it ranks first, and returns its faces. Throws
     * [UnsupportedFontException] for a file edits can't use; nothing is copied then.
     */
    fun add(displayName: String, bytes: ByteArray): List<FontFace> = synchronized(this) {
        val base = displayName.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "font.ttf" }
        val name = if (FONT_FILE.containsMatchIn(base)) base else "$base.ttf"
        var file = File(userDir, name)
        var n = 2
        while (file.exists()) file = File(userDir, name.substringBeforeLast('.') + " ($n)." + name.substringAfterLast('.')).also { n++ }
        val added = describeUserFont(bytes, file.path)
        userDir.mkdirs()
        file.writeBytes(bytes)
        unreadable.clear()
        faces = index()
        added
    }

    override fun bytes(face: FontFace): ByteArray = if (face.source == "bundled") readBundled(face.file) else File(face.file).readBytes()

    private class Entry(val name: String, val stamp: String, val source: String, val read: () -> ByteArray, val license: () -> String?)

    private fun entries(): List<Entry> {
        val out = ArrayList<Entry>()
        for (f in userDir.listFiles().orEmpty().filter { FONT_FILE.containsMatchIn(it.name) }.sortedBy { it.name }) {
            out.add(Entry(f.path, "${f.length()}:${f.lastModified()}", "local", f::readBytes) { null })
        }
        for (b in bundled()) out.add(Entry(b.name, b.stamp, "bundled", b.read) { b.license()?.take(4000) })
        for (f in systemFonts().distinct().sortedBy { it.path }) {
            out.add(Entry(f.path, "${f.length()}:${f.lastModified()}", "system", f::readBytes) { null })
        }
        return out
    }

    private fun index(): List<FontFace> {
        val cached = readIndex()
        val fresh = LinkedHashMap<String, Pair<String, List<FontFace>>>()
        for (e in entries()) {
            val hit = cached[e.name]?.takeIf { it.first == e.stamp }
            if (hit != null) {
                fresh[e.name] = hit
                continue
            }
            try {
                val faces = describeFile(e.read(), e.name, e.source, e.license())
                fresh[e.name] = e.stamp to faces
            } catch (ex: Exception) {
                // A broken or unsupported font file is left out of the index and listed for the font picker.
                unreadable.add(e.name to (ex.message ?: ex.toString()))
            }
        }
        writeIndex(fresh)
        return fresh.values.flatMap { it.second }
    }

    private fun readIndex(): Map<String, Pair<String, List<FontFace>>> {
        if (!indexFile.exists()) return emptyMap()
        val j = Json.parse(indexFile.readText())
        if (j.obj["version"]?.num != INDEX_VERSION) return emptyMap()
        return j.obj.getValue("files").obj.mapValues { (_, v) -> v.obj.getValue("stamp").str to v.obj.getValue("faces").arr.map { FontFace.fromJson(it) } }
    }

    private fun writeIndex(files: Map<String, Pair<String, List<FontFace>>>) {
        val j = Json.obj(
            "version" to Json.Num(INDEX_VERSION),
            "files" to Json.Obj(LinkedHashMap(files.mapValues { (_, v) -> Json.obj("stamp" to Json.Str(v.first), "faces" to Json.Arr(v.second.map { it.toJson() })) })),
        )
        indexFile.parentFile?.mkdirs()
        val tmp = File(indexFile.path + ".tmp")
        tmp.writeText(j.stringify())
        if (!tmp.renameTo(indexFile)) throw java.io.IOException("Could not write the font index to $indexFile")
    }

    companion object {
        private const val INDEX_VERSION = 1.0
        val FONT_FILE = Regex("\\.(ttf|otf|ttc|otc)$", RegexOption.IGNORE_CASE)
    }
}
