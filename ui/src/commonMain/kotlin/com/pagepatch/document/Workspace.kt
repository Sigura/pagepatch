package com.pagepatch.document

import com.pagepatch.core.json.Json
import java.io.File
import java.io.IOException
import java.util.UUID

enum class Mode { VIEW, EDIT }

/**
 * One document being read or edited: where it came from, the op list and where the reader is. The private copy
 * of the source sits next to it; together they restore the document after process death.
 */
data class WorkspaceState(
    val id: String,
    val uri: String,
    val name: String,
    val writable: Boolean,
    val mode: Mode,
    val ops: List<Json>,
    val revision: Int,
    val page: Int,
    val zoom: Double,
    val changedAt: Long,
) {
    fun toJson(): Json = Json.obj(
        "uri" to Json.Str(uri), "name" to Json.Str(name), "writable" to Json.Bool(writable), "mode" to Json.Str(mode.name),
        "ops" to Json.Arr(ops), "revision" to Json.Num(revision.toDouble()), "page" to Json.Num(page.toDouble()),
        "zoom" to Json.Num(zoom), "changedAt" to Json.Num(changedAt.toDouble()),
    )

    companion object {
        fun fromJson(id: String, j: Json): WorkspaceState {
            val o = j.obj
            return WorkspaceState(
                id, o.getValue("uri").str, o.getValue("name").str, o.getValue("writable").bool, Mode.valueOf(o.getValue("mode").str),
                o.getValue("ops").arr, o.getValue("revision").num.toInt(), o.getValue("page").num.toInt(), o.getValue("zoom").num,
                o.getValue("changedAt").num.toLong(),
            )
        }
    }
}

/** Workspaces in app-private storage: `<root>/<id>/source.pdf` and `<root>/<id>/state.json`. */
class Workspaces(private val root: File) {
    fun newId(): String = UUID.randomUUID().toString()

    fun copyOf(id: String) = File(File(root, id), "source.pdf")

    fun exists(id: String) = copyOf(id).exists() && File(File(root, id), STATE).exists()

    fun read(id: String): WorkspaceState? {
        val f = File(File(root, id), STATE)
        if (!f.exists() || !copyOf(id).exists()) return null
        return WorkspaceState.fromJson(id, Json.parse(f.readText()))
    }

    /** Writes the state atomically, so a kill mid-write leaves the previous state. Writers may overlap: each has its own temporary file. */
    fun write(state: WorkspaceState) {
        val dir = File(root, state.id)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create $dir")
        val tmp = File.createTempFile(STATE, ".tmp", dir)
        tmp.writeText(state.toJson().stringify())
        if (!tmp.renameTo(File(dir, STATE))) throw IOException("Could not write the state of ${state.name}")
    }

    fun delete(id: String) {
        File(root, id).deleteRecursively()
    }

    /** The workspaces that can be restored. */
    fun list(): List<WorkspaceState> = ids().mapNotNull { read(it) }

    fun ids(): List<String> = root.listFiles().orEmpty().filter { it.isDirectory }.map { it.name }

    /** Deletes workspaces whose last change is older than `ttlMs` (D5), and leftovers without a state. */
    fun purge(now: Long, ttlMs: Long) {
        for (id in ids()) {
            val changed = try {
                read(id)?.changedAt
            } catch (e: Exception) {
                // An unreadable state can't be restored; it goes like an expired one.
                null
            }
            if (changed == null || now - changed > ttlMs) delete(id)
        }
    }

    private companion object {
        const val STATE = "state.json"
    }
}
