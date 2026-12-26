package com.pagepatch.core

import com.pagepatch.core.json.Json
import java.io.File

/** The fixtures and goldens written by scripts/export-goldens.sh. */
object Goldens {
    val root = File(System.getProperty("pagepatch.root") ?: error("pagepatch.root is not set"))

    fun fixtures(): List<File> = File(root, "fixtures").listFiles { f -> f.name.endsWith(".pdf") }.orEmpty().sortedBy { it.name }

    fun fixture(name: String) = File(root, "fixtures/$name.pdf")

    fun model(name: String): Json = Json.parse(File(root, "golden/models/$name.json").readText())

    fun viewer(name: String): Json = Json.parse(File(root, "golden/viewer/$name.json").readText())

    /** The first difference between two JSON values, with its path; null when they are equal. */
    fun firstDiff(path: String, a: Json, b: Json): String? {
        if (a is Json.Obj && b is Json.Obj) {
            if (a.fields.keys.toList() != b.fields.keys.toList()) return "$path: keys ${a.fields.keys} != ${b.fields.keys}"
            for ((k, v) in a.fields) firstDiff("$path.$k", v, b.fields[k]!!)?.let { return it }
            return null
        }
        if (a is Json.Arr && b is Json.Arr) {
            for (i in 0 until minOf(a.items.size, b.items.size)) firstDiff("$path[$i]", a.items[i], b.items[i])?.let { return it }
            return if (a.items.size != b.items.size) "$path: length ${a.items.size} != ${b.items.size}" else null
        }
        return if (a == b) null else "$path: ${a.stringify().take(200)} != ${b.stringify().take(200)}"
    }
}
