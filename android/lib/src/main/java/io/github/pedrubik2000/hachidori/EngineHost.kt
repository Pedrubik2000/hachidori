package io.github.pedrubik2000.hachidori

import android.os.ParcelFileDescriptor
import android.util.Log
import android.webkit.JavascriptInterface
import androidx.webkit.WebMessageCompat
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val STALL_NANOS = 120_000_000_000L

internal class EngineHost(private val backend: DictionaryBackend) {
    private class Stream(val pfd: ParcelFileDescriptor, write: Boolean) {
        val input: FileChannel = FileInputStream(pfd.fileDescriptor).channel
        val output: FileChannel? = if (write) FileOutputStream(pfd.fileDescriptor).channel else null
        val posted = AtomicLong()
        var written = 0L
        var failed = false

        fun append(bytes: ByteArray, from: Int, count: Int) {
            val buffer = ByteBuffer.wrap(bytes, from, count)
            val out = output ?: throw IOException("EBADF")
            while (buffer.hasRemaining()) out.write(buffer)
        }

        fun close() {
            runCatching { input.close() }
            runCatching { output?.close() }
            runCatching { pfd.close() }
        }
    }

    private val lock = ReentrantLock()
    private val arrived = lock.newCondition()
    private val streams = ConcurrentHashMap<Int, Stream>()
    private val writer = Executors.newSingleThreadExecutor()
    private var nextFd = 0

    private fun binary(bytes: ByteArray, n: Int = bytes.size) = String(bytes, 0, n, Charsets.ISO_8859_1)

    @JavascriptInterface fun call(fn: String, args: String): String {
        val t0 = System.nanoTime()
        val out = backend.call(fn, args)
        Log.i("Hachidori", "native $fn ${(System.nanoTime() - t0) / 1_000_000}ms")
        return out
    }

    fun receive(message: WebMessageCompat) {
        val bytes = message.arrayBuffer
        if (bytes.size < 4) return
        val stream = streams[ByteBuffer.wrap(bytes, 0, 4).int]?.also { it.posted.addAndGet((bytes.size - 4).toLong()) } ?: return
        writer.execute {
            try {
                stream.append(bytes, 4, bytes.size - 4)
            } catch (e: IOException) {
                stream.failed = true
            } finally {
                lock.withLock {
                    stream.written += bytes.size - 4
                    arrived.signalAll()
                }
            }
        }
    }

    private fun await(stream: Stream, total: Long) {
        var seen = stream.written
        var deadline = System.nanoTime() + STALL_NANOS
        while (stream.written < total) {
            val left = deadline - System.nanoTime()
            if (left <= 0) throw IOException("EIO")
            arrived.awaitNanos(left)
            if (stream.written != seen) {
                seen = stream.written
                deadline = System.nanoTime() + STALL_NANOS
            }
        }
        if (stream.failed) throw IOException("EIO")
    }

    @JavascriptInterface fun fs(op: String, a: String, b: String, c: String): String = lock.withLock {
        if (op !in STREAM_OPS) return@withLock backend.fs(op, a, b, c)
        try {
            "ok:" + stream(op, a, b, c)
        } catch (e: FileNotFoundException) {
            "err:ENOENT"
        } catch (e: IOException) {
            Log.w("Hachidori", "fs $op $a: $e")
            "err:" + (e.message?.takeIf { it.startsWith("E") && !it.contains(' ') } ?: "EIO")
        }
    }

    private fun stream(op: String, a: String, b: String, c: String): String {
        if (op == "open") {
            val write = b != "r"
            streams[++nextFd] = Stream(backend.openStream(a, write), write)
            return nextFd.toString()
        }
        val s = streams[a.toInt()] ?: throw IOException("EBADF")
        when (op) {
            "write" -> {
                val bytes = b.toByteArray(Charsets.ISO_8859_1)
                await(s, s.posted.getAndAdd(bytes.size.toLong()))
                s.append(bytes, 0, bytes.size)
                s.written += bytes.size
                return ""
            }
            "pread" -> {
                await(s, s.posted.get())
                val buf = ByteArray(c.toInt())
                return binary(buf, s.input.read(ByteBuffer.wrap(buf), b.toLong()).coerceAtLeast(0))
            }
            else -> try {
                if (b.isNotEmpty()) await(s, b.toLong())
                return ""
            } finally {
                streams.remove(a.toInt())
                s.close()
            }
        }
    }

    fun closeAll() = lock.withLock {
        streams.values.forEach { it.close() }
        streams.clear()
    }

    private companion object {
        val STREAM_OPS = setOf("open", "write", "pread", "close")
    }
}
