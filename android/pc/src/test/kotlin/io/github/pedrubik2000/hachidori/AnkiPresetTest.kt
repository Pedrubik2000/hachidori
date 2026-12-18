package io.github.pedrubik2000.hachidori

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AnkiPresetTest {
    private val bear = "🐻 Japanese"

    private fun options(vararg templates: JSONObject): JSONObject {
        val anki = JSONObject().put("url", "http://127.0.0.1:8765").put("apiKey", "k").put("templates", JSONArray(templates.toList()))
        templates.firstOrNull()?.let { t -> for (k in t.keys()) if (k != "id" && k != "name") anki.put(k, t.get(k)) }
        return JSONObject().put("revision", 4).put("popupOpacityPercent", 90).put("anki", anki)
    }

    private fun tags(o: JSONObject) = o.getJSONArray("tags").let { a -> (0 until a.length()).map(a::getString) }

    @Test
    fun noTemplateYetWritesTheGivenOne() {
        val new = presetOptions(JSONObject(), ankiTemplate("Japanese Mined", bear, mapOf("Word" to "{expression}"), listOf("hachidori", "kumapie::pc")), false)!!
        val anki = new.getJSONObject("anki")
        assertEquals("Japanese Mined", anki.getJSONArray("templates").getJSONObject(0).getString("deck"))
        assertEquals("Japanese Mined", anki.getString("deck"))
        assertEquals("http://127.0.0.1:8765", anki.getString("url"))
        assertEquals(1L, new.getLong("revision"))
    }

    @Test
    fun theSameNoteTypeIsLeftAloneWithoutRefresh() {
        val mine = ankiTemplate("Kiku", bear, mapOf("Word" to "{expression}"), listOf("hachidori", "kumapie::pc")).put("duplicateBehavior", "new")
        val extra = ankiTemplate("Other", "Lapis", mapOf("Expression" to "{expression}")).put("id", "t2")
        assertNull(presetOptions(options(mine, extra), ankiTemplate("Japanese Mined", bear, mapOf("Word" to "{reading}"), listOf("hachidori")), false))
    }

    @Test
    fun refreshChangesOnlyTheMappingAndAddsMissingTags() {
        val mine = ankiTemplate("Kiku", bear, mapOf("Word" to "{expression}"), listOf("mine", "hachidori")).put("duplicateBehavior", "new")
        val extra = ankiTemplate("Other", "Lapis", mapOf("Expression" to "{expression}")).put("id", "t2")
        val given = ankiTemplate("Japanese Mined", bear, mapOf("Word" to "{expression}", "Picture" to "{screenshot}"), listOf("hachidori", "kumapie::pc"))
        val new = presetOptions(options(mine, extra), given, true)!!
        val anki = new.getJSONObject("anki")
        val first = anki.getJSONArray("templates").getJSONObject(0)
        assertEquals("Kiku", first.getString("deck"))
        assertEquals("new", first.getString("duplicateBehavior"))
        assertEquals(listOf("mine", "hachidori", "kumapie::pc"), tags(first))
        assertTrue(first.getJSONObject("fieldTemplates").has("Picture"))
        assertTrue(first.getBoolean("captureScreenshot"))
        assertEquals("Lapis", anki.getJSONArray("templates").getJSONObject(1).getString("model"))
        assertEquals("Kiku", anki.getString("deck"))
        assertTrue(anki.getJSONObject("fieldTemplates").has("Picture"))
        assertEquals(listOf("mine", "hachidori", "kumapie::pc"), tags(anki))
        assertEquals("k", anki.getString("apiKey"))
        assertEquals(90, new.getInt("popupOpacityPercent"))
        assertEquals(5L, new.getLong("revision"))
    }

    @Test
    fun refreshWithNothingNewWritesNothing() {
        val given = ankiTemplate("Japanese Mined", bear, mapOf("Word" to "{expression}"), listOf("hachidori", "kumapie::pc"))
        val mine = JSONObject(given.toString()).put("deck", "Kiku")
        assertNull(presetOptions(options(mine), given, true))
    }

    @Test
    fun anotherNoteTypeIsReplacedAndKeepsItsTags() {
        val old = ankiTemplate("Mining", "Lapis", mapOf("Expression" to "{expression}"), listOf("lapis", "hachidori"))
        val new = presetOptions(options(old), ankiTemplate("Japanese Mined", bear, mapOf("Word" to "{expression}"), listOf("hachidori", "kumapie::pc")), false)!!
        val list = new.getJSONObject("anki").getJSONArray("templates")
        assertEquals(1, list.length())
        assertEquals(bear, list.getJSONObject(0).getString("model"))
        assertEquals("Japanese Mined", list.getJSONObject(0).getString("deck"))
        assertEquals(listOf("lapis", "hachidori", "kumapie::pc"), tags(list.getJSONObject(0)))
        assertEquals(bear, new.getJSONObject("anki").getString("model"))
    }

    @Test
    fun onlyTheAnkiTemplateOfAnAppThatOwnsItStaysOnTheDevice() {
        assertTrue(staysOnDevice("hd.p.ja.anki", true))
        assertEquals(false, staysOnDevice("hd.p.ja.anki", false))
        assertEquals(false, staysOnDevice("hd.p.ja.popupOpacityPercent", true))
        assertEquals(false, staysOnDevice("hd.d.ja", true))
    }

    @Test
    fun aTemplateKeptOnlyAtTheTopLevelCountsAsTheStoredOne() {
        val flat = JSONObject().put("anki", JSONObject().put("deck", "Kiku").put("model", bear).put("tags", JSONArray(listOf("hachidori"))))
        assertNull(presetOptions(flat, ankiTemplate("Japanese Mined", bear, mapOf("Word" to "{expression}")), false))
    }
}
