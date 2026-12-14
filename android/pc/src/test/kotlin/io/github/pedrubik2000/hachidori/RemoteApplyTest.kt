package io.github.pedrubik2000.hachidori

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RemoteApplyTest {
    @Test fun anotherAppsPartialStateNeverRemovesADictionary() {
        val dll = File(System.getProperty("hachidori.dll").orEmpty())
        if (!dll.isFile) { println("skipped: set HACHIDORI_DLL"); return }
        val dir = File(Files.createTempDirectory("hdremote").toFile(), "dicts")
        val names = listOf("JMdict [2026-12-13]", "JMnedict [2026-12-13]", "JPDBv2").map(::folderName)
        names.forEach { File(dir, "$it/index.json").apply { parentFile.mkdirs(); writeText(JSONObject().put("title", it).toString()) } }
        File(dir, LIST_FILE).writeText(JSONArray(names.map { JSONObject().put("folder", it).put("title", it).put("enabled", true) }).toString())
        val store = PcStore(dir, dll)
        val stale = JSONObject().put("revision", 2).put("dictionaries", JSONArray().put(JSONObject().put("path", "/dicts/" + names[2]).put("enabled", false)))
        store.answer(JSONObject().put("m", "apply").put("s", stale.toString()).toString())
        store.answer(JSONObject().put("m", "clear").toString())
        val list = JSONArray(File(dir, LIST_FILE).readText()).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        assertEquals(names.toSet(), list.map { it.getString("folder") }.toSet())
        assertEquals(false, list.first { it.getString("folder") == names[2] }.getBoolean("enabled"))
        names.forEach { assertTrue(File(dir, "$it/index.json").isFile, it) }
    }

    @Test fun anotherAppCanReadButNotChangeDictionaryFiles() {
        val dll = File(System.getProperty("hachidori.dll").orEmpty())
        if (!dll.isFile) { println("skipped: set HACHIDORI_DLL"); return }
        val dir = File(Files.createTempDirectory("hdremotefs").toFile(), "dicts")
        val name = folderName("JMdict [2026-12-13]")
        val index = File(dir, "$name/index.json").apply { parentFile.mkdirs(); writeText(JSONObject().put("title", "JMdict [2026-12-13]").toString()) }
        File(dir, LIST_FILE).writeText(JSONArray().put(JSONObject().put("folder", name).put("title", "JMdict [2026-12-13]").put("enabled", true)).toString())
        val store = PcStore(dir, dll)
        fun fs(op: String, a: String, b: String = "") = store.answer(JSONObject().put("m", "fs").put("op", op).put("a", a).put("b", b).put("c", "").toString())
        assertTrue(fs("stat", "/dicts/$name/index.json").startsWith("ok:"))
        for ((op, a, b) in listOf(Triple("unlink", "/dicts/$name/index.json", ""), Triple("rmdir", "/dicts/$name", ""), Triple("rename", "/dicts/$name", "/x"), Triple("mkdir", "/dicts/new", ""), Triple("put", "/dicts/$name/index.json", "")))
            assertEquals("err:EACCES", fs(op, a, b), op)
        assertEquals("false", store.answer(JSONObject().put("m", "remove").put("folder", name).toString()))
        assertTrue(index.isFile)
        assertTrue(fs("mkdir", "/scratch").startsWith("ok:"))
    }
}
