package io.github.pedrubik2000.hachidori

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI

interface PcBackend {
    fun call(fn: String, args: String): String
    fun fs(op: String, a: String, b: String, c: String): String
    fun state(stored: JSONObject?): JSONObject?
    fun apply(state: JSONObject): JSONObject?
    fun clearVisible(): Boolean
}

class PcRemote(private val port: Int = PcStore.PC_PORT) : PcBackend {
    private fun ask(m: JSONObject): String {
        val c = URI("http://127.0.0.1:$port/hd/call").toURL().openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 3000
            c.readTimeout = 600_000
            c.outputStream.use { it.write(m.toString().toByteArray(Charsets.UTF_8)) }
            if (c.responseCode != 200) throw java.io.IOException("store $port: ${c.responseCode} ${c.errorStream?.readBytes()?.toString(Charsets.UTF_8).orEmpty()}")
            return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally { c.disconnect() }
    }

    private fun obj(s: String) = s.takeIf { it.isNotEmpty() }?.let(::JSONObject)

    override fun call(fn: String, args: String) = ask(JSONObject().put("m", "call").put("fn", fn).put("a", args))
    override fun fs(op: String, a: String, b: String, c: String) = ask(JSONObject().put("m", "fs").put("op", op).put("a", a).put("b", b).put("c", c))
    override fun state(stored: JSONObject?) = obj(ask(JSONObject().put("m", "state").put("s", stored?.toString().orEmpty())))
    override fun apply(state: JSONObject) = obj(ask(JSONObject().put("m", "apply").put("s", state.toString())))
    override fun clearVisible() = ask(JSONObject().put("m", "clear")).toBoolean()

    fun alive(): Boolean = runCatching { ask(JSONObject().put("m", "list")); true }.getOrDefault(false)
}
