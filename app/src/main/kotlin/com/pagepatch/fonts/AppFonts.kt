package com.pagepatch.fonts

import android.content.res.AssetManager
import android.graphics.Typeface
import android.graphics.fonts.SystemFonts
import android.os.Build
import com.pagepatch.core.fonts.FontFace
import java.io.File

/**
 * [FontLibrary] over the bundled set in the APK assets (bundled fonts are described again when the app version
 * changes) and the system's fonts.
 */
class AppFonts(
    private val assets: AssetManager,
    userDir: File,
    indexFile: File,
    private val appVersion: Long,
    systemFonts: () -> List<File> = ::systemFontFiles,
) : FontLibrary(userDir, indexFile, systemFonts) {
    // A device lists the top-level folders; Robolectric lists every path, so only the first segment is kept.
    override fun bundled(): List<BundledFont> = assets.list("").orEmpty().map { it.substringBefore('/') }.distinct().sorted().flatMap { dir ->
        val files = assets.list(dir).orEmpty()
        val license = if ("LICENSE_FONT" in files) "$dir/LICENSE_FONT" else null
        files.filter { FONT_FILE.containsMatchIn(it) }.sorted().map { name ->
            val path = "$dir/$name"
            BundledFont(ASSET + path, dir, "app:$appVersion", { assets.open(path).use { it.readBytes() } }) {
                license?.let { l -> assets.open(l).use { String(it.readBytes(), Charsets.UTF_8) } }
            }
        }
    }

    override fun readBundled(name: String): ByteArray = assets.open(name.removePrefix(ASSET)).use { it.readBytes() }

    /** The face as an Android typeface, for the font picker's samples; null when the platform can't load it. */
    fun typeface(face: FontFace): Typeface? {
        val b = if (face.source == "bundled") Typeface.Builder(assets, face.file.removePrefix(ASSET)) else Typeface.Builder(File(face.file))
        face.face?.let { b.setTtcIndex(it) }
        return b.build()
    }

    companion object {
        private const val ASSET = "asset:"

        /** Font files of the system: the platform's list on API 29+, the fonts folder before. */
        fun systemFontFiles(): List<File> =
            if (Build.VERSION.SDK_INT >= 29) SystemFonts.getAvailableFonts().mapNotNull { it.file }.filter { FONT_FILE.containsMatchIn(it.name) }
            else File("/system/fonts").listFiles().orEmpty().filter { FONT_FILE.containsMatchIn(it.name) }
    }
}
