package io.github.pedrubik2000.hachidori

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors

class PcStore(dir: File, dll: File, private val stage: File = File(dir.absoluteFile.parentFile, "hdw-stage")) {
    private val dicts = DictionaryStore(dir.absoluteFile)
    private val root = dicts.dir.canonicalFile.toPath()

    init {
        stage.deleteRecursively(); stage.mkdirs()
        NativeEngine.load(dll)
        NativeEngine.setRoot(dicts.dir.canonicalPath.toByteArray())
    }

    private fun inside(f: File, base: File) = f.canonicalFile.toPath().startsWith(base.canonicalFile.toPath())

    private fun blocked(f: File): Boolean {
        val parts = root.relativize(f.canonicalFile.toPath()).map { it.toString().lowercase() }.filter { it.isNotEmpty() }
        if (parts.firstOrNull()?.startsWith(LIST_FILE) == true) return true
        val refused = dicts.refused().map { it.lowercase() }.toSet()
        return (1..parts.size).any { parts.take(it).joinToString("/") in refused }
    }

    private fun resolve(p: String): File? {
        val f = when {
            p == "/dicts" -> dicts.dir
            p.startsWith(ROOT) -> File(dicts.dir, p.removePrefix(ROOT))
            else -> File(stage, p.trimStart('/'))
        }
        return when {
            inside(f, dicts.dir) -> f.takeUnless(::blocked)
            inside(f, stage) -> f
            else -> null
        }
    }

    private fun path(p: String) = resolve(p)?.canonicalPath

    private fun binary(bytes: ByteArray, n: Int = bytes.size) = String(bytes, 0, n, Charsets.ISO_8859_1)

    private fun resolved(fn: String, a: Array<String>): Boolean {
        fun at(i: Int): Boolean = path(a[i])?.also { a[i] = it } != null
        return when (fn) {
            "hdw_import" -> at(0) && at(1)
            "hdw_add_dict", "hdw_remove_dict", "hdw_hash_index_paged" -> at(0)
            "hdw_lookup_dictionary" -> at(1)
            "hdw_set_dict_order" -> runCatching {
                val j = JSONArray(a[0])
                val out = JSONArray()
                for (i in 0 until j.length()) out.put(path(j.getString(i)) ?: return false)
                a[0] = out.toString()
                true
            }.getOrDefault(false)
            else -> true
        }
    }

    fun call(fn: String, args: String): String {
        val a = JSONArray(args).let { j -> Array(j.length()) { j.getString(it) } }
        if (!resolved(fn, a)) return if (fn == "hdw_import") IMPORT_REFUSED else ""
        return synchronized(NativeEngine) {
            val r = NativeEngine.call(fn, Array(a.size) { a[it].toByteArray(Charsets.UTF_8) })
            if (fn == "hdw_media_data") binary(NativeEngine.media()) else r
        }
    }

    fun importZip(zip: File): JSONObject {
        val report = JSONObject(synchronized(NativeEngine) {
            NativeEngine.call("hdw_import", arrayOf(zip.canonicalPath, dicts.dir.canonicalPath, "0").map { it.toByteArray(Charsets.UTF_8) }.toTypedArray())
        })
        if (report.optBoolean("success")) synchronized(DictionaryListLock) {
            val folder = folderName(report.getString("title"))
            val index = runCatching { JSONObject(File(File(dicts.dir, folder), "index.json").readText(Charsets.UTF_8)) }.getOrNull()
            val state = dicts.state(null) ?: JSONObject().put("dictionaries", JSONArray())
            val rows = state.getJSONArray("dictionaries")
            if ((0 until rows.length()).none { rows.getJSONObject(it).optString("path") == ROOT + folder }) {
                rows.put(JSONObject().put("path", ROOT + folder).put("title", report.getString("title")).put("enabled", true)
                    .put("language", index?.optString("sourceLanguage")?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
                    .put("revision", index?.optString("revision").orEmpty()).put("termCount", report.optLong("termCount"))
                    .put("frequencyCount", report.optLong("frequencyCount")).put("pitchCount", report.optLong("pitchCount"))
                    .put("kanjiCount", report.optLong("kanjiCount")))
                dicts.apply(state)
            }
        }
        return report
    }

    fun state(stored: JSONObject?) = dicts.state(stored)

    fun apply(state: JSONObject) = dicts.apply(state)

    fun clearVisible() = dicts.clearVisible()

    fun fs(op: String, a: String, b: String, c: String): String = try {
        "ok:" + run(op, a, b, c)
    } catch (e: FileNotFoundException) {
        "err:ENOENT"
    } catch (e: IOException) {
        "err:" + (e.message?.takeIf { it.startsWith("E") && !it.contains(' ') } ?: "EIO")
    }

    fun read(p: String): File? = resolve(p)?.takeIf { it.isFile }

    private fun move(from: File, to: File) {
        if (from.renameTo(to)) return
        if (from.isDirectory) from.copyRecursively(to, true) else from.copyTo(to, true)
        if (!(if (from.isDirectory) from.deleteRecursively() else from.delete())) throw IOException("EIO")
    }

    private fun run(op: String, a: String, b: String, c: String): String {
        val f = resolve(a) ?: throw IOException("EACCES")
        return when (op) {
            "stat" -> {
                if (!f.exists()) throw FileNotFoundException()
                JSONObject().put("d", f.isDirectory).put("size", f.length()).put("mtime", f.lastModified()).toString()
            }
            "readdir" -> {
                if (!f.isDirectory) throw FileNotFoundException()
                JSONArray(f.list().orEmpty().filter { !(inside(f, dicts.dir) && blocked(File(f, it))) }).toString()
            }
            "mkdir" -> if (f.mkdir()) "" else throw IOException(if (f.exists()) "EEXIST" else "ENOENT")
            "mkdirTree" -> { f.mkdirs(); "" }
            "rmdir" -> if (!f.exists()) throw FileNotFoundException() else if (f.isDirectory && f.delete()) "" else throw IOException("ENOTEMPTY")
            "unlink" -> if (f.isFile && f.delete()) "" else throw FileNotFoundException()
            "rename" -> {
                val to = resolve(b) ?: throw IOException("EACCES")
                if (!f.exists()) throw FileNotFoundException()
                to.parentFile?.mkdirs()
                move(f, to)
                ""
            }
            "read" -> {
                if (!f.isFile) throw FileNotFoundException()
                RandomAccessFile(f, "r").use { r ->
                    val start = b.toLong()
                    val n = minOf(c.toLong().let { if (it < 0) r.length() else it }, r.length() - start).toInt().coerceAtLeast(0)
                    binary(ByteArray(n).also { r.seek(start); r.readFully(it) })
                }
            }
            "put" -> {
                f.parentFile?.mkdirs()
                java.io.FileOutputStream(f, c == "1").use { it.write(b.toByteArray(Charsets.ISO_8859_1)) }
                ""
            }
            else -> throw IOException("ENOSYS")
        }
    }

    fun answer(body: String): String {
        val m = JSONObject(body)
        return when (m.getString("m")) {
            "call" -> call(m.getString("fn"), m.getString("a"))
            "fs" -> fs(m.getString("op"), m.optString("a"), m.optString("b"), m.optString("c"))
            "state" -> state(m.optString("s").takeIf { it.isNotEmpty() }?.let(::JSONObject))?.toString().orEmpty()
            "apply" -> apply(JSONObject(m.getString("s")))?.toString().orEmpty()
            "clear" -> clearVisible().toString()
            else -> throw IllegalArgumentException("unknown m")
        }
    }

    fun serve(port: Int = PC_PORT): HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0).apply {
        fun reply(x: HttpExchange, code: Int, bytes: ByteArray) {
            x.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            x.responseBody.use { it.write(bytes) }
        }
        fun foreign(x: HttpExchange) = x.requestHeaders.containsKey("Origin") ||
            x.requestHeaders.getFirst("Host")?.substringBeforeLast(':') !in setOf("127.0.0.1", "localhost", "[::1]")
        createContext("/hd/call") { x ->
            x.use {
                if (foreign(x)) return@use reply(x, 403, ByteArray(0))
                runCatching { answer(String(x.requestBody.readBytes(), Charsets.UTF_8)) }
                    .onSuccess { reply(x, 200, it.toByteArray(Charsets.UTF_8)) }
                    .onFailure { reply(x, 400, (it.message ?: it.toString()).toByteArray()) }
            }
        }
        createContext("/hd/stream") { x ->
            x.use {
                if (foreign(x)) return@use reply(x, 403, ByteArray(0))
                val f = runCatching { read(JSONObject(String(x.requestBody.readBytes(), Charsets.UTF_8)).getString("path")) }.getOrNull()
                if (f == null) reply(x, 404, ByteArray(0)) else {
                    x.sendResponseHeaders(200, f.length().takeIf { it > 0 } ?: -1)
                    x.responseBody.use { out -> f.inputStream().use { it.copyTo(out) } }
                }
            }
        }
        executor = Executors.newFixedThreadPool(4)
        start()
    }

    companion object {
        const val PC_PORT = 8772
        private const val IMPORT_REFUSED = """{"success":false,"title":"","termCount":0,"metaCount":0,"frequencyCount":0,"pitchCount":0,"kanjiCount":0,"mediaCount":0,"skippedRecordCount":0,"unresolvedRedirectCount":0,"missingResourceCount":0,"unreadableResourceCount":0,"error":"path refused"}"""
    }
}
