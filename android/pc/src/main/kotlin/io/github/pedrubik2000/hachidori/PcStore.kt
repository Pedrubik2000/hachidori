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

class PcStore(dir: File, dll: File, private val stage: File = File(dir.absoluteFile.parentFile, "hdw-stage"), private val languages: File? = null) : PcBackend {
    private var loaded: String? = null
    private val session = mutableListOf<Pair<String, Array<ByteArray>>>()
    private var swapped = false

    private val dicts = DictionaryStore(dir.absoluteFile)
    private val settings = SettingsFile(File(dicts.dir.parentFile, "hachidori-settings.json"), SettingsSignal::fire)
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

    private fun isRoot(p: String) = File(p).canonicalFile == dicts.dir.canonicalFile

    private fun path(p: String) = resolve(p)?.canonicalPath

    private fun binary(bytes: ByteArray, n: Int = bytes.size) = String(bytes, 0, n, Charsets.ISO_8859_1)

    private fun resolved(fn: String, a: Array<String>): Boolean {
        fun at(i: Int): Boolean = path(a[i])?.also { a[i] = it } != null
        return when (fn) {
            "hdw_import" -> at(0) && at(1)
            "hdw_add_dict" -> at(0)
            "hdw_remove_dict", "hdw_hash_index_paged" -> at(0) && !isRoot(a[0])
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

    override fun call(fn: String, args: String): String {
        val a = JSONArray(args).let { j -> Array(j.length()) { j.getString(it) } }
        if (fn == SETTINGS) return settings(JSONObject(a.firstOrNull() ?: "{}")).toString()
        if (!resolved(fn, a)) return if (fn == "hdw_import") IMPORT_REFUSED else ""
        return synchronized(NativeEngine) {
            val args = Array(a.size) { a[it].toByteArray(Charsets.UTF_8) }
            if (fn == "hdw_reset") { session.clear(); swapped = false }
            else if (swapped && session.isNotEmpty()) {
                engineCall("hdw_reset")
                session.forEach { (f, x) -> NativeEngine.call(f, x) }
                swapped = false; loaded = null
            }
            if (fn in SESSION) loaded = null
            val r = NativeEngine.call(if (fn == MEDIA_BYTES) "hdw_media" else fn, args)
            if (fn in REPLAY) session += fn to args
            if (fn == "hdw_remove_dict") forget(a[0])
            when {
                fn == "hdw_media_data" -> binary(NativeEngine.media())
                fn == MEDIA_BYTES -> if ((r.toIntOrNull() ?: 0) > 0) binary(NativeEngine.media()) else ""
                else -> r
            }
        }
    }

    private fun forget(path: String) = session.removeIf { (f, x) -> f == "hdw_add_dict" && String(x[0], Charsets.UTF_8) == path }

    fun settings(theirs: JSONObject): JSONObject = settings.merge(theirs)

    fun media(dictionary: String, path: String): ByteArray? = synchronized(NativeEngine) {
        loadAll()
        if ((engineCall("hdw_media", dictionary, path).toIntOrNull() ?: 0) > 0) NativeEngine.media() else null
    }

    fun importZip(zip: File): JSONObject = synchronized(NativeEngine) { loaded = null; importZipLocked(zip) }

    private fun importZipLocked(zip: File): JSONObject {
        val report = JSONObject(synchronized(NativeEngine) {
            NativeEngine.call("hdw_import", arrayOf(zip.canonicalPath, dicts.dir.canonicalPath, "0").map { it.toByteArray(Charsets.UTF_8) }.toTypedArray())
        })
        if (report.optBoolean("success")) dicts.add(dicts.entryOf(report))
        return report
    }

    override fun state(stored: JSONObject?) = dicts.state(stored)

    override fun apply(state: JSONObject) = dicts.apply(state)

    override fun clearVisible() = dicts.clearVisible()

    override fun fs(op: String, a: String, b: String, c: String): String = try {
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
        if (op in ROOT_SAFE && isRoot(f.path)) throw IOException("EACCES")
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
                val to = resolve(b)?.takeUnless { isRoot(it.path) } ?: throw IOException("EACCES")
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

    private fun folderOf(name: String): String = name.removePrefix(ROOT).trim('/').also {
        require(it.isNotEmpty() && it != "." && it != ".." && it.none { c -> c == '/' || c == '\\' || c == '\u0000' }) { "bad folder" }
    }

    private fun engineCall(fn: String, vararg a: String): String = NativeEngine.call(fn, Array(a.size) { a[it].toByteArray(Charsets.UTF_8) })

    private fun loadAll(): List<JSONObject> {
        val list = runCatching { dicts.entries() }.getOrElse { return emptyList() }.filter { File(dicts.dir, it.getString("folder")).isDirectory }
        val sig = list.joinToString("|") { it.getString("folder") + ":" + it.optLong("terms") + ":" + it.optString("revision") }
        if (sig != loaded) {
            engineCall("hdw_reset")
            engineCall("hdw_init_storage", "0")
            for (e in list) {
                val path = File(dicts.dir, e.getString("folder")).canonicalPath
                listOf("terms", "freq", "pitch", "kanji").forEachIndexed { kind, k -> if (e.optLong(k) > 0) engineCall("hdw_add_dict", path, "$kind", "0", "0") }
            }
            languages?.listFiles()?.filter { File(it, "language.json").isFile }?.forEach { d ->
                engineCall("hdw_language_load", File(d, "language.json").readText(), File(d, "transforms.json").takeIf { it.isFile }?.readText().orEmpty())
            }
            loaded = sig
            swapped = true
        }
        return list
    }

    fun lookup(m: JSONObject): String = synchronized(NativeEngine) {
        loadAll()
        val wanted = m.optJSONArray("dictionaries")?.let { a -> (0 until a.length()).map { File(dicts.dir, folderOf(a.getString(it))).canonicalPath } }
        val options = JSONObject().put("language", m.optString("language", "ja")).apply { wanted?.let { put("dictionaries", JSONArray(it)) } }
        engineCall("hdw_lookup", m.getString("text"), "${m.optInt("maxResults", 16)}", "${m.optInt("scanLength", 16)}", options.toString())
    }

    fun styles(): String = synchronized(NativeEngine) { loadAll(); engineCall("hdw_styles") }

    fun remove(folder: String): Boolean {
        val f = folderOf(folder)
        if (!dicts.edit { list -> list.removeIf { it.getString("folder") == f } }) return false
        return synchronized(NativeEngine) {
            engineCall("hdw_reset"); loaded = null; swapped = true
            forget(File(dicts.dir, f).canonicalPath)
            File(dicts.dir, f).takeIf { it.canonicalFile.parentFile == dicts.dir.canonicalFile }?.deleteRecursively() ?: false
        }
    }

    fun setEnabled(folder: String, on: Boolean): Boolean = folderOf(folder).let { f ->
        dicts.edit { list -> list.firstOrNull { it.getString("folder") == f }?.put("enabled", on) != null }
    }

    fun setOrder(folders: List<String>): Boolean {
        val order = folders.map(::folderOf).distinct()
        return dicts.edit { list ->
            val byFolder = list.associateBy { it.getString("folder") }
            val sorted = order.mapNotNull { byFolder[it] } + list.filter { it.getString("folder") !in order }
            list.clear(); list.addAll(sorted); true
        }
    }

    fun answer(body: String): String {
        val m = JSONObject(body)
        return when (m.getString("m")) {
            "lookup" -> lookup(m)
            "styles" -> styles()
            "import" -> importZip(File(m.getString("path"))).let { r -> r.put("folder", if (r.optBoolean("success")) folderName(r.getString("title")) else JSONObject.NULL) }.toString()
            "remove" -> remove(m.getString("folder")).toString().also { System.err.println("hachidori: ${m.getString("folder")} removed by another app's Delete: $it") }
            "setEnabled" -> setEnabled(m.getString("folder"), m.getBoolean("on")).toString()
            "setOrder" -> setOrder(m.getJSONArray("folders").let { a -> List(a.length()) { a.getString(it) } }).toString()
            "ping" -> "pong"
            "list" -> JSONArray(dicts.entries()).toString()
            "settings" -> settings(m.optJSONObject("s") ?: JSONObject()).toString()
            "call" -> call(m.getString("fn"), m.getString("a"))
            "fs" -> m.getString("op").let { op ->
                if (op in READ_ONLY || listOf(m.optString("a"), m.optString("b")).none { p -> p.isNotEmpty() && resolve(p)?.let { inside(it, dicts.dir) } == true }) fs(op, m.optString("a"), m.optString("b"), m.optString("c"))
                else "err:EACCES".also { System.err.println("hachidori: fs $op ${m.optString("a")} by another app refused") }
            }
            "state" -> state(m.optString("s").takeIf { it.isNotEmpty() }?.let(::JSONObject))?.toString().orEmpty()
            "apply" -> dicts.apply(JSONObject(m.getString("s")), keepAll = true)?.toString().orEmpty()
            "clear" -> "true"
            else -> throw IllegalArgumentException("unknown m")
        }
    }

    fun serve(port: Int = PC_PORT): HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0).apply {
        fun reply(x: HttpExchange, code: Int, bytes: ByteArray) {
            x.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            x.responseBody.use { it.write(bytes) }
        }
        fun foreign(x: HttpExchange) = x.requestHeaders.containsKey("Origin") ||
            x.requestHeaders.getFirst("Host")?.let { h -> if (h.startsWith("[")) h.substringBefore(']') + "]" else h.substringBefore(':') } !in setOf("127.0.0.1", "localhost", "[::1]")
        createContext("/hd/call") { x ->
            x.use {
                if (foreign(x)) return@use reply(x, 403, ByteArray(0))
                runCatching { answer(String(x.requestBody.readBytes(), Charsets.UTF_8)) }
                    .onSuccess { reply(x, 200, it.toByteArray(Charsets.UTF_8)) }
                    .onFailure { reply(x, 400, (it.message ?: it.toString()).toByteArray()) }
            }
        }
        createContext("/hd/media") { x ->
            x.use {
                if (foreign(x)) return@use reply(x, 403, ByteArray(0))
                val bytes = runCatching { JSONObject(String(x.requestBody.readBytes(), Charsets.UTF_8)).let { this@PcStore.media(it.getString("dictionary"), it.getString("path")) } }.getOrNull()
                if (bytes == null) reply(x, 404, ByteArray(0)) else reply(x, 200, bytes)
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
        val PC_PORT = System.getenv("HACHIDORI_PORT")?.toIntOrNull() ?: 8772
        private val READ_ONLY = setOf("stat", "readdir", "read")
        internal val REPLAY = setOf("hdw_init_storage", "hdw_add_dict", "hdw_set_dict_order", "hdw_language_load")
        private val SESSION = setOf("hdw_reset", "hdw_init_storage", "hdw_add_dict", "hdw_remove_dict", "hdw_set_dict_order", "hdw_import", "hdw_language_load")

        private fun home(): File = File(System.getenv("APPDATA")?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home"), "kumapie")
        fun defaultDir(): File = File(home(), "dictionaries")
        fun dictionariesDir(): File = File(home(), "files/yomitan")
        private const val IMPORT_REFUSED = """{"success":false,"title":"","termCount":0,"metaCount":0,"frequencyCount":0,"pitchCount":0,"kanjiCount":0,"mediaCount":0,"skippedRecordCount":0,"unresolvedRedirectCount":0,"missingResourceCount":0,"unreadableResourceCount":0,"error":"path refused"}"""
    }
}
