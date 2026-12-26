package com.pagepatch.core

import com.pagepatch.core.fonts.FontFace
import com.pagepatch.core.fonts.FontSource
import com.pagepatch.core.fonts.describeFile
import java.io.File

/** The app's font set in fonts/, listed as the reference's goldens see it: `configureFonts({ dirs: [fonts] })`. */
object TestFonts : FontSource {
    private val FONT_FILE = Regex("\\.(ttf|otf|ttc|otc|woff2?)$", RegexOption.IGNORE_CASE)

    /** Node's readdirSync order (byte order of names), directories walked where they appear, up to depth 6. */
    private fun files(dir: File, out: MutableList<File>, depth: Int = 0): MutableList<File> {
        if (depth > 6) return out
        for (e in dir.listFiles().orEmpty().sortedBy { it.name }) {
            if (e.isDirectory) files(e, out, depth + 1) else if (FONT_FILE.containsMatchIn(e.name)) out.add(e)
        }
        return out
    }

    private fun licenseText(f: File): String? {
        for (dir in listOf(f.parentFile, f.parentFile.parentFile)) for (name in listOf("LICENSE_FONT", "OFL.txt", "OFL-1.1.txt")) {
            val p = File(dir, name)
            if (p.exists()) return p.readText().take(4000)
        }
        return null
    }

    private val faces: List<FontFace> by lazy {
        files(File(Goldens.root, "fonts"), ArrayList()).flatMap { describeFile(it.readBytes(), it.path, "local", licenseText(it)) }
    }

    override fun list(): List<FontFace> = faces
    override fun bytes(face: FontFace): ByteArray = File(face.file).readBytes()
}
