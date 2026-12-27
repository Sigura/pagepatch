package com.pagepatch.desktop

import com.pagepatch.fonts.BundledFont
import com.pagepatch.fonts.FontLibrary
import java.io.File

/**
 * The shared [FontLibrary] on Linux: fonts the user added in `<dir>/fonts`, the bundled set (the package's
 * fonts/, or the folder in `-Dpagepatch.fonts`: the repository's fonts/ for `:desktop:run` and the tests), then
 * the system's font folders.
 */
class DesktopFonts(dir: File = dataDir()) : FontLibrary(File(dir, "fonts"), File(dir, "font-index.json"), ::systemFontFiles) {
    override fun bundled(): List<BundledFont> {
        val root = bundledFontDir() ?: return emptyList()
        return root.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }.flatMap { family ->
            val license = File(family, "LICENSE_FONT").takeIf { it.isFile }
            family.listFiles().orEmpty().filter { FONT_FILE.containsMatchIn(it.name) }.sortedBy { it.name }.map { f ->
                BundledFont(f.path, family.name, "${f.length()}:${f.lastModified()}", f::readBytes) { license?.readText() }
            }
        }
    }

    override fun readBundled(name: String): ByteArray = File(name).readBytes()
}

/** fonts/ in the package's resources, or the folder `-Dpagepatch.fonts` names. */
fun bundledFontDir(): File? =
    (System.getProperty("pagepatch.fonts") ?: System.getProperty("compose.application.resources.dir")?.let { "$it/fonts" })
        ?.let { File(it) }?.takeIf { it.isDirectory }

private fun systemFontFiles(): List<File> {
    val home = System.getProperty("user.home")
    val out = ArrayList<File>()
    fun walk(dir: File, depth: Int) {
        if (depth > 6) return
        for (e in dir.listFiles().orEmpty().sortedBy { it.name }) {
            if (e.isDirectory) walk(e, depth + 1) else if (FontLibrary.FONT_FILE.containsMatchIn(e.name)) out.add(e)
        }
    }
    for (d in listOf("/usr/share/fonts", "/usr/local/share/fonts", "$home/.local/share/fonts", "$home/.fonts")) walk(File(d), 0)
    return out
}
