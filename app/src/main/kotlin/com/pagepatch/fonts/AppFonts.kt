package com.pagepatch.fonts

import android.content.res.AssetManager
import android.graphics.Typeface
import android.graphics.fonts.SystemFonts
import android.os.Build
import com.pagepatch.core.fonts.FontFace
import com.pagepatch.core.fonts.FontSource
import com.pagepatch.core.fonts.UnsupportedFontException
import com.pagepatch.core.fonts.describeFile
import com.pagepatch.core.fonts.describeUserFont
import com.pagepatch.core.json.Json
import java.io.File

/**
 * The fonts edits may embed, in ranking order: fonts the user added (copied to `userDir`), the bundled set in
 * the APK assets, then the system fonts. Each file is described once; the index is cached in `indexFile` and a
 * file is described again only when its size or date changes (bundled fonts: when the app version changes).
 * Call `list` off the main thread: the first one reads every font.
 */
class AppFonts(
    private val assets: AssetManager,
    private val userDir: File,
    private val indexFile: File,
    private val appVersion: Long,
    private val systemFonts: () -> List<File> = ::systemFontFiles,
) : FontSource {
    /** Font files that could not be read, with the reason, for the font picker to show. */
    val unreadable = ArrayList<Pair<String, String>>()

    @Volatile private var faces: List<FontFace>? = null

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

    override fun bytes(face: FontFace): ByteArray =
        if (face.source == "bundled") assets.open(face.file.removePrefix(ASSET)).use { it.readBytes() } else File(face.file).readBytes()

    /** The face as an Android typeface, for the font picker's samples; null when the platform can't load it. */
    fun typeface(face: FontFace): Typeface? {
        val b = if (face.source == "bundled") Typeface.Builder(assets, face.file.removePrefix(ASSET)) else Typeface.Builder(File(face.file))
        face.face?.let { b.setTtcIndex(it) }
        return b.build()
    }

    private class Entry(val name: String, val stamp: String, val source: String, val read: () -> ByteArray, val license: () -> String?)

    private fun entries(): List<Entry> {
        val out = ArrayList<Entry>()
        for (f in userDir.listFiles().orEmpty().filter { FONT_FILE.containsMatchIn(it.name) }.sortedBy { it.name }) {
            out.add(Entry(f.path, "${f.length()}:${f.lastModified()}", "local", f::readBytes) { null })
        }
        // A device lists the top-level folders; Robolectric lists every path, so only the first segment is kept.
        for (dir in assets.list("").orEmpty().map { it.substringBefore('/') }.distinct().sorted()) {
            val files = assets.list(dir).orEmpty()
            val license = if ("LICENSE_FONT" in files) "$dir/LICENSE_FONT" else null
            for (name in files.filter { FONT_FILE.containsMatchIn(it) }.sorted()) {
                val path = "$dir/$name"
                out.add(Entry(ASSET + path, "app:$appVersion", "bundled", { assets.open(path).use { it.readBytes() } }) {
                    license?.let { l -> assets.open(l).use { String(it.readBytes(), Charsets.UTF_8).take(4000) } }
                })
            }
        }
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
        private const val ASSET = "asset:"
        private const val INDEX_VERSION = 1.0
        private val FONT_FILE = Regex("\\.(ttf|otf|ttc|otc)$", RegexOption.IGNORE_CASE)

        /** Font files of the system: the platform's list on API 29+, the fonts folder before. */
        fun systemFontFiles(): List<File> =
            if (Build.VERSION.SDK_INT >= 29) SystemFonts.getAvailableFonts().mapNotNull { it.file }.filter { FONT_FILE.containsMatchIn(it.name) }
            else File("/system/fonts").listFiles().orEmpty().filter { FONT_FILE.containsMatchIn(it.name) }
    }
}
