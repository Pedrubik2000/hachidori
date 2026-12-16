package io.github.pedrubik2000.hachidori

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HoldUntilBackgroundTest {
    private object NoBackend : PcBackend {
        override fun call(fn: String, args: String) = ""
        override fun fs(op: String, a: String, b: String, c: String) = ""
        override fun state(stored: JSONObject?) = stored
        override fun apply(state: JSONObject) = state
        override fun clearVisible() = false
    }

    private class Page : PcPage {
        val keys = LinkedBlockingQueue<Int>()
        override fun eval(js: String) { Regex(",(\\d+)\\)$").find(js)?.let { keys += it.groupValues[1].toInt() } }
    }

    private fun ctx(url: String, frame: Int = 0) = JSONObject().put("url", HD_BASE + url).put("frameId", frame).toString()

    @Test fun aSettingsMessageSentBeforeTheBackgroundIsUpReachesItOnceItIs() {
        val dir = Files.createTempDirectory("hdhold").toFile()
        File(dir, "manifest.json").writeText("{}")
        val hub = PcHub(File(dir, "app"), dir, NoBackend, {}, {})
        val settingsView = Page()
        val bgView = Page()
        val settings = hub.bridge(settingsView, SETTINGS_TAB, true)
        val bg = hub.bridge(bgView, BACKGROUND_TAB, true)
        val from = settings.register(ctx("settings.html"))
        settings.send(from, "r1", """{"type":"hd_status","target":"hoshidicts-offscreen"}""")
        assertNull(settingsView.keys.poll(300, TimeUnit.MILLISECONDS), "no 'Receiving end does not exist' reply while the background is loading")

        val bgId = bg.register(ctx("background.html"))
        assertNull(bgView.keys.poll(300, TimeUnit.MILLISECONDS), "still held until the background has loaded")
        hub.backgroundUp()
        val key = bgView.keys.poll(5, TimeUnit.SECONDS)
        assertTrue(key != null, "the held message is delivered to the background")
        val mail = JSONObject(bg.take(key))
        assertEquals("msg", mail.getString("t"))
        assertEquals("hd_status", mail.getJSONObject("m").getString("type"))

        bg.reply("r1", bgId, true, """{"ok":true}""")
        val back = settingsView.keys.poll(5, TimeUnit.SECONDS)
        assertTrue(back != null, "the reply reaches the settings page")
        assertEquals(true, JSONObject(settings.take(back)).getBoolean("has"))

        settings.send(from, "r2", """{"type":"hd_status"}""")
        assertTrue(bgView.keys.poll(5, TimeUnit.SECONDS) != null, "once up, messages go straight through")
        hub.shutdown()
    }

    @Test fun theBackgroundsOwnMessagesAreNeverHeld() {
        val dir = Files.createTempDirectory("hdhold2").toFile()
        File(dir, "manifest.json").writeText("{}")
        val hub = PcHub(File(dir, "app"), dir, NoBackend, {}, {})
        val bgView = Page()
        val bg = hub.bridge(bgView, BACKGROUND_TAB, true)
        bg.register(ctx("background.html"))
        val frame = bg.register(ctx("offscreen.html", 1))
        bg.send(frame, "r1", """{"type":"hd_engine_config"}""")
        assertTrue(bgView.keys.poll(5, TimeUnit.SECONDS) != null, "the offscreen frame reaches the background page before load end")
        hub.shutdown()
    }
}
