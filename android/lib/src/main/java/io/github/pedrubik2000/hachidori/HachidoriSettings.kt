package io.github.pedrubik2000.hachidori

import org.json.JSONArray
import org.json.JSONObject

object HachidoriSettings {
    fun exchange(backend: DictionaryBackend, theirs: JSONObject = JSONObject()): JSONObject {
        val r = backend.call(SETTINGS, JSONArray(listOf(theirs.toString())).toString())
        if (r.startsWith("!native-error:") || r.isEmpty()) throw java.io.IOException("owner store: ${r.removePrefix("!native-error:")}")
        return JSONObject(r)
    }

    fun value(backend: DictionaryBackend, name: String): Any? = exchange(backend).optJSONObject(name)?.opt("v")?.takeIf { it != JSONObject.NULL }
}
