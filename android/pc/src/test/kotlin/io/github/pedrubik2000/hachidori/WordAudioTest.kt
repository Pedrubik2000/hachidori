package io.github.pedrubik2000.hachidori

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WordAudioTest {
    private val url = "http://127.0.0.1:5050/?term={term}&reading={reading}"

    private fun sources(settings: JSONObject) = settings.getJSONArray("audioSources").let { a -> List(a.length()) { a.getJSONObject(it) } }

    @Test fun theAppsSourceGoesFirstOnceAndASwitchedOffOneStaysOff() {
        val single = JSONObject().put("revision", 4)
        val once = SettingsNames.withWordAudio(single, url)!!
        assertEquals(listOf(url, ""), sources(once).map { it.getString("url") })
        assertEquals(listOf("custom-json", "text-to-speech-reading"), sources(once).map { it.getString("type") })
        assertEquals(5, once.getInt("revision"))
        assertNull(SettingsNames.withWordAudio(once, url), "already there: nothing to do")
        sources(once)[0].put("enabled", false)
        assertNull(SettingsNames.withWordAudio(once, url), "switched off by him: stays off")
        assertNull(SettingsNames.withWordAudio(single, null))

        val tts = JSONObject().put("id", "mine").put("type", "custom").put("enabled", true).put("url", "https://a/{term}").put("voice", "")
        val multi = JSONObject().put("profiles", JSONArray()
            .put(JSONObject().put("id", "ja").put("settings", JSONObject().put("audioSources", JSONArray().put(tts))))
            .put(JSONObject().put("id", "en").put("language", "en")))
        val both = SettingsNames.withWordAudio(multi, url)!!.getJSONArray("profiles")
        assertEquals(listOf(SettingsNames.WORD_AUDIO_ID, "mine"), sources(both.getJSONObject(0).getJSONObject("settings")).map { it.getString("id") })
        assertNull(both.getJSONObject(1).optJSONObject("settings")?.optJSONArray("audioSources"), "an English profile keeps its own sources")
        val edited = JSONObject(once.toString()).also { sources(it)[0].put("url", "http://192.168.0.65:5050/?term={term}") }
        assertNull(SettingsNames.withWordAudio(edited, url), "his own URL on our entry stays")
    }

    @Test fun aPcSyncPutsItInHachidoriAndInTheSettingsFile() {
        val dir = Files.createTempDirectory("hdword").toFile()
        File(dir, "manifest.json").writeText("{}")
        val file = SettingsFile(File(dir, "settings.json"))
        val backend = object : PcBackend {
            override fun call(fn: String, args: String) = if (fn == SETTINGS) file.merge(JSONObject(JSONArray(args).getString(0))).toString() else ""
            override fun fs(op: String, a: String, b: String, c: String) = ""
            override fun state(stored: JSONObject?) = stored
            override fun apply(state: JSONObject) = state
            override fun clearVisible() = false
        }
        val hub = PcHub(File(dir, "app"), dir, backend, {}, {})
        hub.wordAudio = url
        hub.locked { hub.store.put("options", JSONObject().put("revision", 1)) }
        val seen = AtomicFile(File(dir, "seen.json"))
        PcSettingsSync(hub, seen, dir, "pc").run()
        assertEquals(url, sources(hub.locked { hub.store.getJSONObject("options") })[0].getString("url"))
        val end = System.currentTimeMillis() + 5000
        while (!file.all().has("hd.p.ja.audioSources") && System.currentTimeMillis() < end) Thread.sleep(50)
        val synced = file.all().getJSONObject("hd.p.ja.audioSources").getJSONArray("v")
        assertEquals(url, synced.getJSONObject(0).getString("url"))
        hub.shutdown()
    }
}
