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
