package io.github.pedrubik2000.hachidori

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HachidoriPcTest {
    private val dll = File(System.getProperty("hachidori.dll").orEmpty())
    private val zip = File(System.getProperty("hachidori.zipjp").orEmpty())
    private val ext = File(System.getProperty("hachidori.ext").orEmpty())
    private val jcef = File(System.getProperty("hachidori.jcef").orEmpty())

    private val ask = "new Promise(r => chrome.runtime.sendMessage({type: 'hd_lookup', target: 'hoshidicts-offscreen', requestId: 'pc-test', text: '食べた', maxResults: 16, scanLength: 3}, rep => r(JSON.stringify(rep))))"

    private fun ready() = dll.isFile && zip.isFile && File(ext, "manifest.json").isFile && jcef.path.isNotEmpty()

    private fun store(data: File) = PcStore(File(data, "dicts"), dll, languages = File(ext, "vendor/languages")).also {
        assertTrue(it.importZip(zip).getBoolean("success"))
    }

    @Test fun aForeignOriginCannotUseTheBridge() {
        if (!ready()) { println("skipped: set HACHIDORI_DLL, HACHIDORI_ZIPJP, HACHIDORI_EXT, HACHIDORI_JCEF"); return }
        val data = Files.createTempDirectory("hdorigin").toFile()
        val hub = PcHub(File(data, "app"), ext, store(data), {}, {})
        val page = object : PcPage { override fun eval(js: String) {} }
        val server = PcServer(ext, hub.bridge(page, BACKGROUND_TAB, true), null, { _, _ -> }, {})
        val args = org.json.JSONArray().put(org.json.JSONObject().put("url", HD_BASE + "background.html").put("frameId", 0).toString()).toString().toByteArray()
        val url = "https://$HD_HOST/__hd/N/register"
        assertEquals(403, server.answer(url, "POST", args, "https://evil.example").status)
        assertEquals(403, server.answer("https://evil.example/__hd/N/register", "POST", args).status)
        assertEquals(403, server.answer(url, "POST", args, "null").status)
        assertTrue(hub.ctxs.isEmpty(), "a refused call registers nothing")
        assertEquals(200, server.answer(url, "POST", args, "https://$CONTENT_HOST").status)
        assertEquals(1, hub.ctxs.size)
    }

    @Test fun sceneHooksGiveAudioWithoutId3AndPicturesAsPng() {
        if (!ready()) { println("skipped: set HACHIDORI_DLL, HACHIDORI_ZIPJP, HACHIDORI_EXT, HACHIDORI_JCEF"); return }
        val data = Files.createTempDirectory("hdscene").toFile()
        val hub = PcHub(File(data, "app"), ext, store(data), {}, {})
        val page = object : PcPage { override fun eval(js: String) {} }
        val bg = hub.bridge(page, BACKGROUND_TAB, true)
        val popup = hub.bridge(page, POPUP_TAB, false)
        val id = bg.register(org.json.JSONObject().put("url", HD_BASE + "background.html").put("frameId", 0).toString())
        assertEquals(false, bg.hasSceneAudio())
        assertEquals("", bg.sceneAudio(id))
        val mp3 = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 1, 2)
        hub.sceneAudio = { byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 0, 0, 0, 2, 9, 9) + mp3 }
        val jpg = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(java.awt.image.BufferedImage(4, 3, java.awt.image.BufferedImage.TYPE_INT_RGB), "jpg", it) }.toByteArray()
        hub.scenePicture = { jpg }
        val b64 = java.util.Base64.getDecoder()
        assertTrue(b64.decode(bg.sceneAudio(id)).contentEquals(mp3), "the ID3 header is cut")
        val png = b64.decode(bg.scenePicture(id, true))
        assertEquals(4, javax.imageio.ImageIO.read(png.inputStream()).width)
        assertTrue(png.copyOfRange(1, 4).contentEquals("PNG".toByteArray()))
        assertTrue(b64.decode(bg.scenePicture(id, false)).contentEquals(jpg))
        assertEquals(false, popup.hasScenePicture())
        assertEquals("", popup.scenePicture(id, true))
        assertEquals(-1, popup.scene(id, true, false))
        assertTrue(bg.scene(id, true, false) > 0)
        hub.shutdown()
    }

    @Test fun theHostRemovesNotesOnlyForTheTrustedBridgeThatHasTheHook() {
        if (!ready()) { println("skipped: set HACHIDORI_DLL, HACHIDORI_ZIPJP, HACHIDORI_EXT, HACHIDORI_JCEF"); return }
        val data = Files.createTempDirectory("hdremove").toFile()
        val hub = PcHub(File(data, "app"), ext, store(data), {}, {})
        val page = object : PcPage { override fun eval(js: String) {} }
        val bg = hub.bridge(page, BACKGROUND_TAB, true)
        val popup = hub.bridge(page, POPUP_TAB, false)
        assertEquals(false, bg.canRemoveNote())
        assertEquals(false, bg.removeNotes("[1]"))
        val seen = ArrayList<List<Long>>()
        hub.removeNotes = { seen += it; true }
        assertEquals(true, bg.canRemoveNote())
        assertEquals(true, bg.removeNotes("[41,42]"))
        assertEquals(listOf(listOf(41L, 42L)), seen)
        assertEquals(false, popup.canRemoveNote())
        assertEquals(false, popup.removeNotes("[43]"))
        assertEquals(1, seen.size)
        hub.shutdown()
    }

    @Test fun aTapOnAWordInThePopupLooksItUpAndTheReplyHasTheEntry() {
        if (!ready()) { println("skipped: set HACHIDORI_DLL, HACHIDORI_ZIPJP, HACHIDORI_EXT, HACHIDORI_JCEF"); return }
        val data = Files.createTempDirectory("hdpc").toFile()
        val store = store(data)
        store.call("hdw_reset", "[]")
        val log = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val server = store.serve(0)
        val remote = PcRemote(server.address.port)
        assertTrue(remote.alive(), "the served store answers")
        assertEquals(false, PcRemote(1).alive())
        val pc = HachidoriPc()
        pc.log = { log += it }
        val bounds = java.util.concurrent.ConcurrentLinkedQueue<java.awt.Rectangle>()
        pc.onPopupBounds = { bounds += it }
        var reply = ""
        try {
            pc.start(File(data, "app"), ext, remote, jcef, enable = true, app = "test")
            val deadline = System.currentTimeMillis() + 90_000
            while (System.currentTimeMillis() < deadline && log.none { "from=3" in it && "type=hd_lookup" in it }) {
                if (!pc.isShowing) pc.showPopup("食べた", 0, 40, 40, false)
                Thread.sleep(1000)
            }
            val tapped = log.any { "from=3" in it && "type=hd_lookup" in it }
            val host = pc.evaluateInPopupFrames("document.querySelector('hachidori-host') ? 'host' : 'none'", 5000)
            fun good(r: String) = "食べる" in r && Regex("\"dictionaryCount\":[1-9]").containsMatchIn(r) && Regex("\"results\":\\[\\s*\\{").containsMatchIn(r)
            while (System.currentTimeMillis() < deadline && !good(reply)) {
                reply = pc.evaluateInPopupFrames(ask, 10000).joinToString()
                if (!good(reply)) Thread.sleep(1500)
            }
            println("tapped=$tapped host=$host lookups=${log.count { it.startsWith("native hdw_lookup") }}")
            if (!tapped) println("LOG: " + log.toList().takeLast(40).joinToString("\n"))
            println("REPLY: " + reply.replace('\n', '|').take(300))
            assertTrue(tapped, "the tap on the shown word sent hd_lookup from the popup page")
            assertTrue(host.any { it.endsWith("host") }, "the popup page holds the Hachidori host element")
            assertTrue(good(reply), "the engine replied with the entry for 食べる")
            println("BOUNDS: ${bounds.lastOrNull()}")
            assertTrue(bounds.any { it.width > 50 && it.height > 50 && it.x >= 0 && it.y >= 0 && it.x + it.width <= 1000 && it.y + it.height <= 700 }, "the popup box was reported inside the page")
            fun darkNow() = pc.evaluateInPopupFrames("matchMedia('(prefers-color-scheme: dark)').matches", 5000).any { it.endsWith("true") }
            pc.showPopup("食べた", 0, 40, 40, true)
            Thread.sleep(1500)
            assertTrue(darkNow(), "dark = true makes the popup page dark")
            pc.showPopup("食べた", 0, 40, 40, false)
            Thread.sleep(1500)
            assertEquals(false, darkNow(), "dark = false brings the light theme back")
            assertTrue(pc.isShowing, "shown before Esc")
            val canvas = pc.popupComponent()!!
            val browser = (HachidoriPc::class.java.getDeclaredField("popup").apply { isAccessible = true }.get(pc) as PcCefPage).browser!!
            val send = Class.forName("org.cef.browser.CefBrowser_N").getDeclaredMethod("sendKeyEvent", java.awt.event.KeyEvent::class.java).apply { isAccessible = true }
            browser.setFocus(true)
            for (id in listOf(java.awt.event.KeyEvent.KEY_PRESSED, java.awt.event.KeyEvent.KEY_RELEASED))
                send.invoke(browser, java.awt.event.KeyEvent(canvas, id, System.currentTimeMillis(), 0, java.awt.event.KeyEvent.VK_ESCAPE, java.awt.event.KeyEvent.CHAR_UNDEFINED))
            val escEnd = System.currentTimeMillis() + 3000
            while (pc.isShowing && System.currentTimeMillis() < escEnd) Thread.sleep(50)
            assertEquals(false, pc.isShowing, "Esc inside the popup hides it")
        } finally {
            if (!Regex("\"dictionaryCount\":[1-9]").containsMatchIn(reply)) File("build/hachidori-pc-reply.txt").apply { parentFile.mkdirs() }.writeText(reply)
            pc.dispose()
            server.stop(0)
        }
    }
}
