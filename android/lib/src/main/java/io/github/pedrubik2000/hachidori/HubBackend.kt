package io.github.pedrubik2000.hachidori

import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection

class HubBackend(private val post: (path: String, body: ByteArray) -> HttpURLConnection, private val cache: File) : DictionaryBackend {
    init { cache.deleteRecursively(); cache.mkdirs() }

    private fun ask(body: JSONObject): String {
        val u = post("/hd/call", body.toString().toByteArray(Charsets.UTF_8))
        try {
            val code = u.responseCode
            val text = (if (code < 400) u.inputStream else u.errorStream)?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
            if (code != 200) throw IOException("PC answered $code $text")
            return text
        } finally { u.disconnect() }
    }

    override fun call(fn: String, args: String): String = try {
        ask(JSONObject().put("m", "call").put("fn", fn).put("a", args))
    } catch (e: IOException) {
        "!native-error:${e.message}"
    }

    override fun fs(op: String, a: String, b: String, c: String): String = try {
        ask(JSONObject().put("m", "fs").put("op", op).put("a", a).put("b", b).put("c", c))
    } catch (e: IOException) {
        "err:EIO"
    }

    override fun openStream(path: String, write: Boolean): ParcelFileDescriptor {
        if (write) throw IOException("EROFS")
        val u = post("/hd/stream", JSONObject().put("path", path).toString().toByteArray(Charsets.UTF_8))
        val f = try { File.createTempFile("hd", null, cache) } catch (e: IOException) { u.disconnect(); throw e }
        try {
            if (u.responseCode == 404) throw java.io.FileNotFoundException()
            if (u.responseCode != 200) throw IOException("EIO")
            u.inputStream.use { i -> f.outputStream().use { i.copyTo(it) } }
        } catch (e: IOException) {
            f.delete(); throw e
        } finally { u.disconnect() }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).also { f.delete() }
    }

    override fun state(stored: JSONObject?): JSONObject? = try {
        ask(JSONObject().put("m", "state").put("s", stored?.toString().orEmpty())).takeIf { it.isNotEmpty() }?.let(::JSONObject)
    } catch (e: IOException) {
        stored
    }

    override fun apply(state: JSONObject): JSONObject? = try {
        ask(JSONObject().put("m", "apply").put("s", state.toString())).takeIf { it.isNotEmpty() }?.let(::JSONObject)
    } catch (e: IOException) {
        null
    }

    override fun clearVisible(): Boolean = try {
        ask(JSONObject().put("m", "clear")) == "true"
    } catch (e: IOException) {
        false
    }
}
