package com.pagepatch.desktop

import com.pagepatch.core.fonts.FontFace
import com.pagepatch.core.fonts.FontSource
import com.pagepatch.core.fonts.describeFile
import java.io.File

/**
 * Fonts for drawing text whose font isn't embedded: the folder in `-Dpagepatch.fonts` (the repository's fonts/ for
 * `:desktop:run`), then the system's font folders. Files are read when first needed, the way core's tests list fonts/.
 */
class DesktopFonts : FontSource {
    private val fontFile = Regex("\\.(ttf|otf|ttc|otc)$", RegexOption.IGNORE_CASE)

    private fun dirs(): List<File> {
        val home = System.getProperty("user.home")
        return listOfNotNull(System.getProperty("pagepatch.fonts")?.let { File(it) }) +
            listOf("/usr/share/fonts", "/usr/local/share/fonts", "$home/.local/share/fonts", "$home/.fonts").map { File(it) }
    }

    private fun files(dir: File, out: MutableList<File>, depth: Int = 0): MutableList<File> {
        if (depth > 6) return out
        for (e in dir.listFiles().orEmpty().sortedBy { it.name }) {
            if (e.isDirectory) files(e, out, depth + 1) else if (fontFile.containsMatchIn(e.name)) out.add(e)
        }
        return out
    }

    private val faces: List<FontFace> by lazy {
        dirs().flatMap { files(it, ArrayList()) }.flatMap { f ->
            try {
                describeFile(f.readBytes(), f.path, "system")
            } catch (e: Exception) {
                // A font file core can't read is left out, as the app does with system fonts.
                System.err.println("pagepatch: skipped font ${f.path}: ${e.message}")
                emptyList()
            }
        }
    }

    override fun list(): List<FontFace> = faces
    override fun bytes(face: FontFace): ByteArray = File(face.file).readBytes()
}
