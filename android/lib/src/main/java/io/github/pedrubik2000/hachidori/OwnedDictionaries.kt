package io.github.pedrubik2000.hachidori

import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

const val OWNED = "hdw_owned"

object OwnedDictionaries {
    private fun ask(backend: DictionaryBackend, vararg a: String) = backend.call(OWNED, JSONArray(a.toList()).toString()).also {
        if (it.startsWith("!native-error:")) throw java.io.IOException("owner store: ${it.removePrefix("!native-error:")}")
    }

    fun import(backend: DictionaryBackend, zip: File, owner: String, key: String): JSONObject {
        val name = "/owned-${UUID.randomUUID()}.zip"
        ParcelFileDescriptor.AutoCloseOutputStream(backend.openStream(name, true)).use { out -> zip.inputStream().use { it.copyTo(out) } }
        return JSONObject(ask(backend, "import", owner, key, name))
    }

    fun remove(backend: DictionaryBackend, owner: String, key: String): Boolean = ask(backend, "remove", owner, key, "") == "true"

    fun keys(backend: DictionaryBackend, owner: String): List<String> =
        JSONArray(ask(backend, "list", owner, "", "")).let { a -> List(a.length()) { a.getString(it) } }
}
