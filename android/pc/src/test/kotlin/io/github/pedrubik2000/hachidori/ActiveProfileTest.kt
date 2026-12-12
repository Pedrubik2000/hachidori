package io.github.pedrubik2000.hachidori

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ActiveProfileTest {
    private class FileBackend(dir: File) : PcBackend {
        val file = SettingsFile(File(dir, "settings.json"))
        override fun call(fn: String, args: String) = if (fn == SETTINGS) file.merge(JSONObject(JSONArray(args).getString(0))).toString() else ""
        override fun fs(op: String, a: String, b: String, c: String) = ""
        override fun state(stored: JSONObject?) = stored
        override fun apply(state: JSONObject) = state
        override fun clearVisible() = false
    }

    private fun profile(id: String) = JSONObject().put("id", id).put("language", "ja").put("settings", JSONObject()).put("packSettings", JSONObject())

    @Test fun theActiveProfileFollowsTheDeviceFileAndNeverSeedsADefault() {
        val dir = Files.createTempDirectory("hdactive").toFile()
        val backend = FileBackend(dir)
        File(dir, "manifest.json").writeText("{}")
        val hub = PcHub(File(dir, "app"), dir, backend, {}, {})
        val seen = AtomicFile(File(dir, "seen.json"))
        fun run() = PcSettingsSync(hub, seen, dir, "pc").run()
        fun active() = hub.locked { hub.store.optJSONObject(SettingsNames.SELECTION) }?.optString("activeProfileId")
        fun fileActive() = backend.file.all().optJSONObject(SettingsNames.ACTIVE)?.opt("v")
        hub.locked {
            hub.store.put("options", JSONObject().put("revision", 1).put("profiles", JSONArray().put(profile("ja")).put(profile("en"))))
            hub.store.put(SettingsNames.SELECTION, JSONObject().put("revision", 3).put("activeProfileId", "ja"))
        }

        run()
        assertNull(fileActive(), "the first sync leaves local.activeProfile to the owner app")
        assertFalse(backend.file.all().keys().asSequence().any { it.startsWith("hd.") && "activeProfile" in it })

        backend.file.merge(JSONObject().put(SettingsNames.ACTIVE, JSONObject().put("v", "en").put("t", 10).put("by", "kumapie")))
        run()
        assertEquals("en", active(), "the owner app's choice switches Hachidori")
        assertEquals(4, hub.locked { hub.store.getJSONObject(SettingsNames.SELECTION) }.getInt("revision"))

        hub.locked { hub.store.put(SettingsNames.SELECTION, JSONObject().put("revision", 5).put("activeProfileId", "ja")) }
        run()
        assertEquals("ja", fileActive(), "a switch inside Hachidori reaches the file")

        backend.file.merge(JSONObject().put(SettingsNames.ACTIVE, JSONObject().put("v", "zz").put("t", System.currentTimeMillis() + 60_000).put("by", "kumapie")))
        run()
        assertEquals("ja", active(), "an unknown profile id changes nothing")
        hub.shutdown()
    }
}
