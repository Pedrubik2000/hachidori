package io.github.pedrubik2000.hachidori

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption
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

    fun alive(): Boolean = try { ask(JSONObject().put("m", "ping")); true } catch (e: java.io.IOException) { e.message.orEmpty().startsWith("store $port: ") }
}

class PcShared(private val dir: File, private val port: Int = PcStore.PC_PORT, private val log: (String) -> Unit = {}, private val make: () -> PcStore) : PcBackend {
    private var lock: FileLock? = null
    private var server: HttpServer? = null
    private val session = mutableListOf<Pair<String, String>>()
    @Volatile private var target: PcBackend = choose()

    val local: PcStore? get() = target as? PcStore

    @Synchronized private fun choose(): PcBackend {
        dir.mkdirs()
        val c = FileChannel.open(File(dir, "host.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        lock = runCatching { c.tryLock() }.getOrNull() ?: return PcRemote(port).also { c.close() }
        val store = make()
        server = store.serve(port)
        log("store host on $port")
        return store
    }

    private fun <T> on(f: (PcBackend) -> T): T {
        val t = target
        return try { f(t) } catch (e: java.io.IOException) {
            if (t !is PcRemote) throw e
            val next = synchronized(this) {
                if (target === t) target = choose().also { n -> if (n is PcStore) synchronized(session) { session.forEach { (fn, a) -> n.call(fn, a) } } }
                target
            }
            f(next)
        }
    }

    override fun call(fn: String, args: String): String {
        synchronized(session) { if (fn == "hdw_reset") session.clear() else if (fn in PcStore.REPLAY) session += fn to args }
        return on { it.call(fn, args) }
    }
    override fun fs(op: String, a: String, b: String, c: String) = on { it.fs(op, a, b, c) }
    override fun state(stored: JSONObject?) = on { it.state(stored) }
    override fun apply(state: JSONObject) = on { it.apply(state) }
    override fun clearVisible() = on { it.clearVisible() }

    @Synchronized fun close() {
        server?.stop(0)
        lock?.let { it.release(); it.channel().close() }
        server = null; lock = null
    }
}
