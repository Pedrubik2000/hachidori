package io.github.pedrubik2000.hachidori

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PcStoreTest {
    private val dll = File(System.getProperty("hachidori.dll").orEmpty())
    private val zip = File(System.getProperty("hachidori.zip").orEmpty())
    private val lang = File("../../extension/vendor/languages/ja")

    private fun PcStore.c(fn: String, vararg a: String) = answer(JSONObject().put("m", "call").put("fn", fn).put("a", JSONArray(a.toList()).toString()).toString())

    @Test fun aJapaneseTitleImportsAndLooksUp() {
        val jp = File(System.getProperty("hachidori.zipjp").orEmpty())
        if (!dll.isFile || !jp.isFile) { println("skipped: set HACHIDORI_DLL and HACHIDORI_ZIPJP"); return }
        val store = PcStore(File(Files.createTempDirectory("hdjp").toFile(), "dicts"), dll)
        assertTrue(store.importZip(jp).getBoolean("success"))
        val rows = store.state(null)!!.getJSONArray("dictionaries")
        assertEquals("大辞林テスト", rows.getJSONObject(0).getString("title"))
        assertEquals("1", store.c("hdw_add_dict", rows.getJSONObject(0).getString("path"), "0", "0", "0"))
        assertEquals("1", store.c("hdw_language_load", File(lang, "language.json").readText(), File(lang, "transforms.json").readText()))
        assertTrue(JSONObject(store.c("hdw_lookup", "食べた", "4", "16", "{\"language\":\"ja\"}")).getJSONArray("results").length() > 0)
        store.c("hdw_reset"); store.c("hdw_init_storage", "0")
        fun client() = JSONObject(store.c("hdw_lookup", "食べる", "4", "16", "{\"language\":\"ja\"}")).getJSONArray("results").length()
        assertEquals(0, client())
        store.answer(JSONObject().put("m", "lookup").put("text", "食べる").toString())
        assertEquals(0, client(), "a linked device's own session comes back after a store lookup")
        val dictPath = rows.getJSONObject(0).getString("path")
        store.c("hdw_add_dict", dictPath, "0", "0", "0")
        assertTrue(client() > 0)
        store.c("hdw_remove_dict", dictPath, "0", "0", "0")
        store.answer(JSONObject().put("m", "lookup").put("text", "食べる").toString())
        assertEquals(0, client(), "a dictionary the device removed does not come back on replay")
        assertEquals(false, store.remove("dictionaries.json"))
        assertEquals(1, store.state(null)!!.getJSONArray("dictionaries").length())
        val folder = JSONArray(store.answer("{\"m\":\"list\"}")).getJSONObject(0).getString("folder")
        assertTrue(store.setOrder(listOf(folder, folder)))
        assertEquals(1, JSONArray(store.answer("{\"m\":\"list\"}")).length())
    }

    @Test fun twoClientsLookUpWithTheirOwnProfileAndEditTheListOneStepAtATime() {
        val jp = File(System.getProperty("hachidori.zipjp").orEmpty())
        if (!dll.isFile || !jp.isFile) { println("skipped: set HACHIDORI_DLL and HACHIDORI_ZIPJP"); return }
        val store = PcStore(File(Files.createTempDirectory("hdlist").toFile(), "dicts"), dll, languages = File("../../extension/vendor/languages"))
        val folder = JSONObject(store.answer(JSONObject().put("m", "import").put("path", jp.path).toString())).getString("folder")
        fun look(vararg dicts: String) = JSONObject(store.answer(JSONObject().put("m", "lookup").put("text", "食べた").put("dictionaries", JSONArray(dicts.toList())).toString())).getJSONArray("results").length()
        assertTrue(look(folder) > 0)
        assertEquals(0, look())
        store.c("hdw_reset")
        assertTrue(look(folder) > 0, "a linked device resetting the engine does not break the next stateless lookup")
        assertTrue(store.setEnabled(folder, false))
        assertEquals(false, JSONArray(store.answer("{\"m\":\"list\"}")).getJSONObject(0).getBoolean("enabled"))
        assertTrue(runCatching { store.remove("") }.isFailure)
        assertTrue(runCatching { store.remove("../x") }.isFailure)
        assertTrue(store.remove(folder))
        assertEquals(0, JSONArray(store.answer("{\"m\":\"list\"}")).length())
        assertEquals(0, look())
    }

    @Test fun ownedDictionariesShowButSurviveSyncedStatesAndClears() {
        val jp = File(System.getProperty("hachidori.zipjp").orEmpty())
        val zm = File(System.getProperty("hachidori.zipmedia").orEmpty())
        if (!dll.isFile || !jp.isFile || !zm.isFile) { println("skipped: set HACHIDORI_DLL, HACHIDORI_ZIPJP and HACHIDORI_ZIPMEDIA"); return }
        val dir = File(Files.createTempDirectory("hdowned").toFile(), "dicts")
        val store = PcStore(dir, dll)
        assertTrue(store.importZip(jp).getBoolean("success"))
        assertTrue(store.importZip(zm).getBoolean("success"))
        val list = File(dir, LIST_FILE)
        val rows = JSONArray(list.readText())
        (0 until rows.length()).map { rows.getJSONObject(it) }.first { it.getString("title") == "Media Test" }.put("owner", "app.kumahon").put("key", "al:1")
        list.writeText(rows.toString())
        fun titles(s: JSONObject?) = s!!.getJSONArray("dictionaries").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("title") } }
        val state = store.state(null)
        assertEquals(listOf("大辞林テスト", "Media Test"), titles(state))
        val jpId = state!!.getJSONArray("dictionaries").getJSONObject(0).getString("id")
        val withProfiles = JSONObject(state.toString()).put("profiles", JSONObject().put("ja", JSONObject().put("groups", JSONArray())
            .put("dictionaries", JSONArray().put(JSONObject().put("id", jpId).put("enabled", true)))))
        val joined = store.state(withProfiles)!!.getJSONObject("profiles").getJSONObject("ja").getJSONArray("dictionaries")
        assertEquals(listOf(jpId, state.getJSONArray("dictionaries").getJSONObject(1).getString("id")), (0 until joined.length()).map { joined.getJSONObject(it).getString("id") }, "an owned dictionary joins its language's profile")
        val onlyJp = JSONObject(state.toString()).put("dictionaries", JSONArray().put(state!!.getJSONArray("dictionaries").getJSONObject(0))).put("revision", 9)
        store.apply(onlyJp)
        assertEquals(listOf("大辞林テスト", "Media Test"), JSONArray(list.readText()).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("title") } })
        val off = JSONObject(state.toString()).put("revision", 10)
        off.getJSONArray("dictionaries").getJSONObject(1).put("enabled", false)
        store.apply(off)
        assertEquals(false, JSONArray(list.readText()).getJSONObject(1).getBoolean("enabled"))
        zm.copyTo(File(dir.parentFile, "hdw-stage/m.zip"))
        assertTrue(JSONObject(store.c("hdw_import", "/m.zip", "/dicts/.owned-x", "0")).getBoolean("success"))
        assertTrue(File(dir, ".owned-x/${folderName("Media Test")}/index.json").isFile, "an import into a scratch folder inside the store lands there")
        store.clearVisible()
        assertEquals(listOf("Media Test"), JSONArray(list.readText()).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("title") } })
    }

    @Test fun mediaBytesComeBackInOneCall() {
        val zm = File(System.getProperty("hachidori.zipmedia").orEmpty())
        if (!dll.isFile || !zm.isFile) { println("skipped: set HACHIDORI_DLL and HACHIDORI_ZIPMEDIA"); return }
        val store = PcStore(File(Files.createTempDirectory("hdmedia").toFile(), "dicts"), dll)
        assertTrue(store.importZip(zm).getBoolean("success"))
        val png = java.util.zip.ZipFile(zm).use { z -> z.getInputStream(z.getEntry("img/a.png")).readBytes() }
        assertTrue(png.contentEquals(store.media("Media Test", "img/a.png")))
        assertEquals(null, store.media("Media Test", "img/none.png"))
        assertTrue(png.contentEquals(store.c(MEDIA_BYTES, "Media Test", "img/a.png").toByteArray(Charsets.ISO_8859_1)))
        assertEquals("", store.c(MEDIA_BYTES, "Media Test", "img/none.png"))
        val http = store.serve(0)
        try {
            fun get(path: String) = (URL("http://127.0.0.1:${http.address.port}/hd/media").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true
                outputStream.use { it.write(JSONObject().put("dictionary", "Media Test").put("path", path).toString().toByteArray()) }
            }
            assertTrue(png.contentEquals(get("img/a.png").inputStream.readBytes()))
            assertEquals(404, get("img/none.png").responseCode)
        } finally { http.stop(0) }
    }

    @Test fun aSecondAppUsesTheHostAndTakesOverWhenItQuits() {
        if (!dll.isFile || !zip.isFile) { println("skipped: set HACHIDORI_DLL and HACHIDORI_ZIP"); return }
        val dicts = File(Files.createTempDirectory("hdshared").toFile(), "dicts")
        val port = java.net.ServerSocket(0).use { it.localPort }
        val a = PcShared(dicts, port) { PcStore(dicts, dll) }
        val b = PcShared(dicts, port) { PcStore(dicts, dll) }
        try {
            assertTrue(a.local != null && b.local == null, "the first app hosts, the second uses it")
            assertTrue(a.local!!.importZip(zip).getBoolean("success"))
            val path = b.state(null)!!.getJSONArray("dictionaries").getJSONObject(0).getString("path")
            fun c(fn: String, vararg x: String) = b.call(fn, JSONArray(x.toList()).toString())
            assertEquals("1", c("hdw_init_storage", "0"))
            assertEquals("1", c("hdw_add_dict", path, "0", "0", "0"))
            assertEquals("1", c("hdw_language_load", File(lang, "language.json").readText(), File(lang, "transforms.json").readText()))
            fun hits() = JSONObject(c("hdw_lookup", "食べた", "16", "16", "{\"language\":\"ja\"}")).getJSONArray("results").length()
            assertTrue(hits() > 0)
            a.close()
            a.local!!.call("hdw_reset", "[]")
            assertTrue(hits() > 0, "after the host quits the second app hosts with the same session")
            assertTrue(b.local != null)
        } finally { a.close(); b.close() }
    }

    @Test fun importsLooksUpAndServesOverLoopback() {
        if (!dll.isFile || !zip.isFile) { println("skipped: set HACHIDORI_DLL and HACHIDORI_ZIP"); return }
        val dir = Files.createTempDirectory("hdpc").toFile()
        File(dir, "dicts").mkdirs()
        File(dir, "dicts/dictionaries.json").writeText("[{\"folder\":\"half\",\"title\":\"half\"}]")
        val store = PcStore(File(dir, "dicts"), dll)
        assertTrue(store.importZip(zip).getBoolean("success"))
        assertTrue("\"half\"" in File(dir, "dicts/dictionaries.json").readText())
        val rows = store.state(null)!!.getJSONArray("dictionaries")
        assertEquals(1, rows.length())
        val path = rows.getJSONObject(0).getString("path")
        assertEquals("1", store.c("hdw_init_storage", "0"))
        assertEquals("1", store.c("hdw_add_dict", path, "0", "0", "0"))
        assertEquals("1", store.c("hdw_language_load", File(lang, "language.json").readText(), File(lang, "transforms.json").readText()))
        val hit = JSONObject(store.c("hdw_lookup", "食べさせられなかった", "16", "16", "{\"language\":\"ja\"}"))
        assertEquals("食べる", hit.getJSONArray("results").getJSONObject(0).getString("deinflected"))
        assertEquals("", store.c("hdw_add_dict", "/dicts/../../x", "0", "0", "0"))
        assertEquals("err:EACCES", store.fs("stat", "/dicts/../../x", "", ""))
        assertTrue(LIST_FILE !in store.fs("readdir", "/dicts", "", "", ).removePrefix("ok:"))
        assertEquals("err:EACCES", store.fs("put", "/dicts/Dictionaries.JSON", "x", ""))
        assertEquals("", store.c("hdw_remove_dict", "/dicts/", "0", "0", "0"))
        assertEquals("", store.c("hdw_remove_dict", "/dicts", "0", "0", "0"))
        assertEquals("err:EACCES", store.fs("rmdir", "/dicts/", "", ""))
        assertEquals("err:EACCES", store.fs("rename", "/dicts", "/stage-x", ""))
        assertEquals("err:EACCES", store.fs("rename", path, "/dicts", ""))
        assertTrue(File(dir, "dicts/dictionaries.json").isFile && store.state(null)!!.getJSONArray("dictionaries").length() == 1)
        assertEquals("err:EACCES", store.fs("read", "/dicts/dictionaries.json", "0", "-1"))
        val http = store.serve(0)
        try {
            val u = URL("http://127.0.0.1:${http.address.port}/hd/call").openConnection() as HttpURLConnection
            u.requestMethod = "POST"; u.doOutput = true
            u.outputStream.use { it.write(JSONObject().put("m", "call").put("fn", "hdw_lookup").put("a", JSONArray(listOf("食べる", "4", "16", "{\"language\":\"ja\"}")).toString()).toString().toByteArray()) }
            assertEquals(200, u.responseCode)
            assertTrue(JSONObject(u.inputStream.readBytes().toString(Charsets.UTF_8)).getJSONArray("results").length() > 0)
            val web = URL("http://127.0.0.1:${http.address.port}/hd/call").openConnection() as HttpURLConnection
            web.requestMethod = "POST"; web.doOutput = true; web.setRequestProperty("Origin", "https://evil.example")
            web.outputStream.use { it.write("{\"m\":\"clear\"}".toByteArray()) }
            assertEquals(403, web.responseCode)
            assertEquals(1, store.state(null)!!.getJSONArray("dictionaries").length())
            val s = URL("http://127.0.0.1:${http.address.port}/hd/stream").openConnection() as HttpURLConnection
            s.requestMethod = "POST"; s.doOutput = true
            s.outputStream.use { it.write("{\"path\":\"$path/index.json\"}".toByteArray()) }
            assertEquals(200, s.responseCode)
            assertTrue(JSONObject(s.inputStream.readBytes().toString(Charsets.UTF_8)).has("title"))
        } finally { http.stop(0) }
    }
}
