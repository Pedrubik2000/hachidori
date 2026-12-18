package io.github.pedrubik2000.hachidori

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsNamesTest {
    private fun e(v: Any, t: Long, by: String = "a") = JSONObject().put("v", v).put("t", t).put("by", by)

    @Test fun theFileKeepsTheNewestValueOfEachName() {
        val f = SettingsFile(File(Files.createTempDirectory("hdset").toFile(), "s.json"))
        f.merge(JSONObject().put("x", e(1, 10)).put("y", e(1, 10)))
        val all = f.merge(JSONObject().put("x", e(2, 5)).put("y", e(2, 20)).put("z", JSONObject().put("v", 3)))
        assertEquals(1, all.getJSONObject("x").getInt("v"))
        assertEquals(2, all.getJSONObject("y").getInt("v"))
        assertFalse(all.has("z"))
        assertEquals(9, f.merge(JSONObject().put("x", e(9, 10, "b"))).getJSONObject("x").getInt("v"), "a tie goes to the larger device name")
        f.merge(JSONObject().put("seed", e(1, 0, "a")))
        assertEquals(1, f.merge(JSONObject().put("seed", e(2, 0, "z"))).getJSONObject("seed").getInt("v"), "a first seed never replaces a name")
    }

    @Test fun aSyncedAnkiDeckReplacesTheOldFirstTemplateCopy() {
        val pc = JSONObject("""{"anki":{"url":"http://pc","deck":"Japanese Mined","model":"Kuma","tags":["h"],"templates":[{"id":"default","deck":"Japanese Mined","model":"Kuma","tags":["h"]}]}}""")
        val tablet = JSONObject("""{"anki":{"url":"http://tab","deck":"Default","model":"Basic","tags":["x"],"fields":{"Front":"{expression}"},"duplicateScope":"collection","duplicateBehavior":"prevent","captureScreenshot":true,"fieldTemplates":{},"templates":[{"id":"default","deck":"Default","model":"Basic"}]}}""")
        val (o, _) = SettingsNames.apply(tablet, null, SettingsNames.flatten(pc, null))
        val a = o!!.getJSONObject("anki")
        assertEquals("Japanese Mined", a.getString("deck"))
        assertEquals("Kuma", a.getString("model"))
        assertEquals("Japanese Mined", a.getJSONArray("templates").getJSONObject(0).getString("deck"))
        assertFalse(a.has("fields"), "an old copy the template lacks must not win back over the template")
        assertEquals("http://tab", a.getString("url"))
        val edited = JSONObject(tablet.toString()).also { it.getJSONObject("anki").put("deck", "Japanese Mined") }
        val sent = SettingsNames.flatten(edited, null).getValue("hd.p.ja.anki") as JSONObject
        assertEquals("Japanese Mined", sent.getJSONArray("templates").getJSONObject(0).getString("deck"), "an edit made on the first-template copy travels")
    }

    @Test fun aSingleProfileRecordTravelsWithoutItsMachineKeys() {
        val opts = JSONObject("""{"revision":5,"hoverEnabled":true,"scanLength":16,"keybinds":["k"],"lowMemoryMode":true,"anki":{"url":"http://x","apiKey":"s","templates":[1]}}""")
        val flat = SettingsNames.flatten(opts, null)
        assertEquals(setOf("hd.g.hoverEnabled", "hd.p.ja.scanLength", "hd.p.ja.anki"), flat.keys)
        val other = JSONObject("""{"revision":2,"scanLength":10,"keybinds":["mine"],"anki":{"url":"http://mine"}}""")
        val (o, d) = SettingsNames.apply(other, null, flat + ("hd.g.keybinds" to JSONArray().put("theirs")))
        assertEquals(16, o!!.getInt("scanLength"))
        assertEquals("mine", o.getJSONArray("keybinds").getString(0))
        assertEquals("http://mine", o.getJSONObject("anki").getString("url"))
        assertEquals(1, o.getJSONObject("anki").getJSONArray("templates").getInt(0))
        assertEquals(3, o.getInt("revision"))
        assertEquals(null, d)
    }

    @Test fun profilesAndTheirDictionaryListsTravel() {
        val opts = JSONObject("""{"revision":1,"profiles":[{"id":"ja","language":"ja","settings":{"scanLength":16},"packSettings":{}}]}""")
        val (o, _) = SettingsNames.apply(opts, null, mapOf(
            "hd.profiles" to JSONArray("""[{"id":"ja","language":"ja"},{"id":"en","language":"en"}]"""),
            "hd.p.en.scanLength" to 8, "hd.p.ja.scanLength" to JSONObject.NULL))
        val ps = o!!.getJSONArray("profiles")
        assertEquals("en", ps.getJSONObject(1).getString("id"))
        assertEquals(8, ps.getJSONObject(1).getJSONObject("settings").getInt("scanLength"))
        assertEquals(16, ps.getJSONObject(0).getJSONObject("settings").getInt("scanLength"), "a NULL never removes a setting")
        assertTrue("hd.p.en.scanLength" in SettingsNames.flatten(o, null))
    }

    @Test fun machineKeysStayHomeOnEveryPathAndAnkiTemplatesSurviveANull() {
        val opts = JSONObject("""{"revision":1,"profiles":[{"id":"ja","language":"ja","settings":{"lowMemoryMode":true,"scanLength":3},"packSettings":{}}]}""")
        assertEquals(setOf("hd.profiles", "hd.p.ja.scanLength", "hd.p.ja.pack"), SettingsNames.flatten(opts, null).keys)
        val single = JSONObject("""{"revision":1,"anki":{"templates":[7]}}""")
        val (o, _) = SettingsNames.apply(single, null, mapOf("hd.p.ja.sharing" to true, "hd.p.ja.lowMemoryMode" to true, "hd.p.ja.anki" to JSONObject.NULL))
        assertEquals(null, o, "nothing to apply")
        assertEquals(7, single.getJSONObject("anki").getJSONArray("templates").getInt(0))
    }

    @Test fun aListPutKeepsDictionariesThisDeviceLacksInTheirPlace() {
        val ours = JSONObject("""{"dictionaries":[{"id":"a","enabled":true},{"id":"c","enabled":true}],"groups":[]}""")
        val theirs = JSONObject("""{"dictionaries":[{"id":"a","enabled":true},{"id":"x","enabled":false},{"id":"c","enabled":true}],"groups":[]}""")
        val kept = SettingsNames.keepMissing(ours, theirs) as JSONObject
        val ids = kept.getJSONArray("dictionaries").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }
        assertEquals(listOf("a", "x", "c"), ids)
        assertTrue(SettingsNames.same(JSONObject("""{"a":1,"b":[1,2]}"""), JSONObject("""{"b":[1,2],"a":1}""")))
    }

    @Test fun aSingleProfileDictionaryListTakesTheOrderAndFlags() {
        val dicts = JSONObject("""{"revision":4,"dictionaries":[{"id":"a","enabled":true},{"id":"b","enabled":true},{"id":"c","enabled":true}],"groups":[]}""")
        val (_, d) = SettingsNames.apply(null, dicts, mapOf("hd.d.ja" to JSONObject("""{"dictionaries":[{"id":"b","enabled":false},{"id":"zz","enabled":true},{"id":"a","enabled":true}],"groups":[]}""")))
        val rows = d!!.getJSONArray("dictionaries")
        assertEquals(listOf("b", "a", "c"), (0 until rows.length()).map { rows.getJSONObject(it).getString("id") })
        assertFalse(rows.getJSONObject(0).getBoolean("enabled"))
        assertEquals(5, d.getInt("revision"))
    }

    @Test fun aSyncedDictionaryListNeverDropsADictionaryThisDeviceHas() {
        val dicts = JSONObject("""{"revision":4,"dictionaries":[{"id":"a","enabled":true},{"id":"b","enabled":true}],"groups":[]}""")
        for (incoming in listOf("""{"dictionaries":[],"groups":[]}""", """{"dictionaries":[{"id":"b","enabled":false}],"groups":[]}""")) {
            val (_, d) = SettingsNames.apply(null, dicts, mapOf("hd.d.ja" to JSONObject(incoming)))
            val ids = (d ?: dicts).getJSONArray("dictionaries").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }
            assertEquals(setOf("a", "b"), ids.toSet(), incoming)
        }
    }
}
