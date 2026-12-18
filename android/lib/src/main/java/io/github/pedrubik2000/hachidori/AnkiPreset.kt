package io.github.pedrubik2000.hachidori

import org.json.JSONArray
import org.json.JSONObject

internal fun ankiTemplate(deck: String, model: String, fields: Map<String, String>, tags: List<String> = listOf("hachidori")): JSONObject {
    val markers = JSONObject().apply { fields.forEach { (name, value) -> put(name, JSONObject().put("value", value).put("overwriteMode", "coalesce")) } }
    val blank = JSONObject().apply { listOf("expression", "reading", "definition", "sentence", "frequency", "pitch", "audio", "screenshot").forEach { put(it, "") } }
    return JSONObject().put("id", "default").put("name", "Default").put("deck", deck).put("model", model)
        .put("tags", JSONArray(tags)).put("fields", blank).put("duplicateScope", "model")
        .put("duplicateBehavior", "prevent").put("captureScreenshot", fields.values.any { "{screenshot}" in it }).put("fieldTemplates", markers)
}

internal fun presetOptions(old: JSONObject, template: JSONObject, refresh: Boolean): JSONObject? {
    val anki = JSONObject((old.optJSONObject("anki") ?: JSONObject()).toString())
    val list = anki.optJSONArray("templates")
    val first = list?.optJSONObject(0) ?: anki.takeIf { it.optString("model").isNotEmpty() }
    val model = template.optString("model")
    val tags = JSONArray().also { out ->
        val seen = LinkedHashSet<String>()
        for (from in listOf(first?.optJSONArray("tags"), template.optJSONArray("tags"))) if (from != null) for (i in 0 until from.length()) seen += from.getString(i)
        seen.forEach(out::put)
    }
    val written: JSONObject
    if (first != null && model.isNotEmpty() && first.optString("model") == model) {
        if (!refresh) return null
        written = JSONObject(first.toString())
        for (key in listOf("fieldTemplates", "captureScreenshot")) template.opt(key)?.let { written.put(key, it) }
        written.put("tags", tags)
        if (written.toString() == first.toString()) return null
        if (list != null && list.optJSONObject(0) != null) list.put(0, written)
        for (key in listOf("fieldTemplates", "captureScreenshot", "tags")) if (anki.optString("model") == model) anki.put(key, written.get(key))
    } else {
        written = JSONObject(template.toString()).put("tags", tags)
        if (!anki.has("url")) anki.put("url", "http://127.0.0.1:8765")
        if (!anki.has("apiKey")) anki.put("apiKey", "")
        anki.put("templates", JSONArray().put(written))
        for (key in written.keys()) if (key != "id" && key != "name") anki.put(key, written.get(key))
    }
    return JSONObject(old.toString()).put("anki", anki).put("revision", old.optLong("revision", 0) + 1)
}

internal fun staysOnDevice(name: String, appAnki: Boolean): Boolean = appAnki && name.startsWith("hd.p.") && name.endsWith(".anki")
