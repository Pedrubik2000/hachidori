package io.github.pedrubik2000.hachidori

import android.os.ParcelFileDescriptor
import org.json.JSONObject

interface DictionaryBackend {
    fun call(fn: String, args: String): String
    fun fs(op: String, a: String, b: String, c: String): String
    fun openStream(path: String, write: Boolean): ParcelFileDescriptor
    fun state(stored: JSONObject?): JSONObject?
    fun apply(state: JSONObject): JSONObject?
    fun clearVisible(): Boolean
}
