package io.github.pedrubik2000.hachidori

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class SeededDictionariesTest {
    private class FileBackend(dir: File) : PcBackend {
        val file = SettingsFile(File(dir, "settings.json"))
        var applied = 0
        override fun call(fn: String, args: String) = if (fn == SETTINGS) file.merge(JSONObject(JSONArray(args).getString(0))).toString() else ""
        override fun fs(op: String, a: String, b: String, c: String) = ""
        override fun state(stored: JSONObject?) = stored
        override fun apply(state: JSONObject): JSONObject { applied++; return state }
        override fun clearVisible() = false
    }

    private fun row(id: String) = JSONObject().put("id", id).put("path", "/dicts/$id").put("enabled", true).put("termCount", 1)

    private fun hubWith(dir: File, backend: FileBackend): PcHub {
        File(dir, "manifest.json").writeText("{}")
        val hub = PcHub(File(dir, "app"), dir, backend, {}, {})
        hub.locked { hub.store.put(DICTIONARY_STATE, JSONObject().put("schemaVersion", 1).put("revision", 3).put("groups", JSONArray()).put("dictionaries", JSONArray().put(row("JMdict")).put(row("JPDB")))) }
        return hub
    }

    private fun ids(hub: PcHub) = hub.locked { hub.store.getJSONObject(DICTIONARY_STATE) }.getJSONArray("dictionaries").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }

    @Test fun aFirstSyncKeepsTheDictionariesOverAStaleSeed() {
        val dir = Files.createTempDirectory("hdseed").toFile()
        val backend = FileBackend(dir)
        backend.file.merge(JSONObject().put("hd.d.ja", JSONObject().put("v", JSONObject().put("groups", JSONArray())
            .put("dictionaries", JSONArray().put(JSONObject().put("id", "JPDB").put("enabled", false)))).put("t", 0).put("by", "pc:x:kumapie")))
        val hub = hubWith(dir, backend)
        PcSettingsSync(hub, AtomicFile(File(dir, "seen.json")), dir, "pc").run()
        assertEquals(listOf("JMdict", "JPDB"), ids(hub))
        assertEquals(0, backend.applied)
        hub.shutdown()
    }

    @Test fun aRealEditStillWins() {
        val dir = Files.createTempDirectory("hdseed").toFile()
        val backend = FileBackend(dir)
        backend.file.merge(JSONObject().put("hd.d.ja", JSONObject().put("v", JSONObject().put("groups", JSONArray())
            .put("dictionaries", JSONArray().put(JSONObject().put("id", "JPDB").put("enabled", true)).put(JSONObject().put("id", "JMdict").put("enabled", true)))).put("t", 5).put("by", "tablet")))
        val hub = hubWith(dir, backend)
        PcSettingsSync(hub, AtomicFile(File(dir, "seen.json")), dir, "pc").run()
        assertEquals(1, backend.applied)
        hub.shutdown()
    }
}
