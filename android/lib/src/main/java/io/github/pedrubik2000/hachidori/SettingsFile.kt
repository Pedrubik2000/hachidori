package io.github.pedrubik2000.hachidori

import org.json.JSONObject
import java.io.File

const val SETTINGS = "hdw_settings"

object SettingsSignal {
    private val heard = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun listen(f: () -> Unit) { heard += f }

    fun fire() = heard.forEach { runCatching(it) }
}

class SettingsFile(private val file: File, private val changed: () -> Unit = {}) {
    @Synchronized fun all(): JSONObject = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrDefault(JSONObject())

    fun merge(theirs: JSONObject): JSONObject {
        val (mine, dirty) = write(theirs)
        if (dirty) changed()
        return mine
    }

    @Synchronized private fun write(theirs: JSONObject): Pair<JSONObject, Boolean> {
        val mine = all()
        var dirty = false
        for (k in theirs.keys()) {
            val b = theirs.optJSONObject(k)?.takeIf { it.has("v") && it.opt("t") is Number } ?: continue
            val a = mine.optJSONObject(k)
            if (a == null || newer(b, a)) { mine.put(k, b); dirty = true }
        }
        if (dirty) {
            val tmp = File(file.path + ".tmp")
            tmp.writeText(mine.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }
        return mine to dirty
    }

    companion object {
        fun newer(b: JSONObject, a: JSONObject): Boolean =
            b.getLong("t") > a.optLong("t") || b.getLong("t") == a.optLong("t") && b.getLong("t") != 0L && b.optString("by") > a.optString("by")
    }
}
