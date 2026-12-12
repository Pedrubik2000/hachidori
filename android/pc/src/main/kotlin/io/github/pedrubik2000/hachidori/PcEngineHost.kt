package io.github.pedrubik2000.hachidori

import java.util.concurrent.ConcurrentHashMap

internal class PcEngineHost(private val store: PcBackend, private val log: (String) -> Unit) {
    private class Stream(val path: String, val write: Boolean)

    private val streams = ConcurrentHashMap<Int, Stream>()
    private var nextFd = 0

    fun call(fn: String, args: String): String {
        val t0 = System.nanoTime()
        val out = try { store.call(fn, args) } catch (e: Exception) { "!native-error:${e.message}" }
        log("native $fn ${(System.nanoTime() - t0) / 1_000_000}ms")
        return out
    }

    fun fs(op: String, a: String, b: String, c: String): String = when (op) {
        "open" -> open(a, b)
        "write" -> stream(a) { s -> if (s.write) store.fs("put", s.path, b, "1") else "err:EBADF" }
        "pread" -> stream(a) { s -> store.fs("read", s.path, b, c) }
        "close" -> if (streams.remove(a.toIntOrNull()) != null) "ok:" else "err:EBADF"
        else -> store.fs(op, a, b, c)
    }

    private fun open(path: String, flags: String): String {
        val write = flags != "r"
        val ready = if (write) store.fs("put", path, "", "0") else store.fs("stat", path, "", "")
        if (!ready.startsWith("ok:")) return ready
        val fd = synchronized(this) { ++nextFd }
        streams[fd] = Stream(path, write)
        return "ok:$fd"
    }

    private fun stream(fd: String, op: (Stream) -> String): String = streams[fd.toIntOrNull()]?.let(op) ?: "err:EBADF"

    fun closeAll() = streams.clear()
}
