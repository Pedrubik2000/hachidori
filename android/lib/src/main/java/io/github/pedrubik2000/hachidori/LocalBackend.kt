package io.github.pedrubik2000.hachidori

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile

private const val IMPORT_REFUSED = """{"success":false,"title":"","termCount":0,"metaCount":0,"frequencyCount":0,"pitchCount":0,"kanjiCount":0,"mediaCount":0,"skippedRecordCount":0,"unresolvedRedirectCount":0,"missingResourceCount":0,"unreadableResourceCount":0,"error":"path refused"}"""

class LocalBackend private constructor(context: Context, dir: File) : DictionaryBackend {
    private val dicts = DictionaryStore(dir)
    private val settings = SettingsFile(File(dicts.dir.parentFile, "hachidori-settings.json"), SettingsSignal::fire)
    private val stage = File(context.applicationContext.cacheDir, "hdw-stage").apply { deleteRecursively(); mkdirs() }

    init {
        NativeEngine.setRoot(dicts.dir.path.toByteArray())
        dicts.dir.listFiles { f -> f.name.startsWith(".owned-") }?.forEach { it.deleteRecursively() }
    }

    companion object {
        @Volatile private var instance: LocalBackend? = null

        fun get(context: Context, dir: File): LocalBackend =
            instance ?: synchronized(this) { instance ?: LocalBackend(context.applicationContext, dir).also { instance = it } }
    }

    private fun inside(f: File, base: File) = f.canonicalPath.let { it == base.canonicalPath || it.startsWith(base.canonicalPath + "/") }

    private fun blocked(f: File): Boolean {
        val rel = f.canonicalPath.removePrefix(dicts.dir.canonicalPath).trimStart('/')
        if (rel == LIST_FILE) return true
        val parts = rel.split('/')
        val refused = dicts.refused()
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

    private fun path(p: String) = resolve(p)?.path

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
        if (fn == OWNED) return owned(a)
        if (fn == SETTINGS) return settings.merge(JSONObject(a.firstOrNull() ?: "{}")).toString()
        if (!resolved(fn, a)) {
            Log.w("Hachidori", "native $fn refused: path outside the stores")
            return if (fn == "hdw_import") IMPORT_REFUSED else ""
        }
        return synchronized(NativeEngine) {
            val r = NativeEngine.call(if (fn == MEDIA_BYTES) "hdw_media" else fn, Array(a.size) { a[it].toByteArray(Charsets.UTF_8) })
            when {
                fn == "hdw_media_data" -> binary(NativeEngine.media())
                fn == MEDIA_BYTES -> if ((r.toIntOrNull() ?: 0) > 0) binary(NativeEngine.media()) else ""
                else -> r
            }
        }
    }

    private fun owned(a: Array<String>): String {
        if (a.size < 4) return ""
        val (op, owner, key) = a
        fun mine(e: JSONObject) = e.optString("owner") == owner && e.optString("key") == key
        return when (op) {
            "list" -> {
                dropOwned { it.has("owner") && !File(File(dicts.dir, it.getString("folder")), "index.json").isFile }
                val all = try { dicts.entries() } catch (e: IOException) { return "!native-error:${e.message}" }
                JSONArray(all.filter { it.optString("owner") == owner }.map { it.optString("key") }).toString()
            }
            "remove" -> dropOwned(::mine).toString()
            "import" -> {
                val zip = resolve(a[3])?.takeIf { inside(it, stage) && it.isFile } ?: return IMPORT_REFUSED
                val scratch = File(dicts.dir, ".owned-${java.util.UUID.randomUUID()}")
                try {
                    val report = JSONObject(synchronized(NativeEngine) {
                        scratch.mkdirs()
                        NativeEngine.call("hdw_import", arrayOf(zip.path, scratch.path, "0").map { it.toByteArray(Charsets.UTF_8) }.toTypedArray())
                    })
                    if (!report.optBoolean("success")) return report.toString()
                    val folder = folderName(report.getString("title"))
                    val placed = synchronized(NativeEngine) {
                        dicts.edit { l ->
                            val there = File(dicts.dir, folder)
                            val taken = l.any { it.getString("folder") == folder && !mine(it) } || (there.exists() && l.none { it.getString("folder") == folder })
                            if (taken) return@edit false
                            val old = l.filter(::mine).map { File(dicts.dir, it.getString("folder")) }.filter { it.canonicalFile.parentFile == dicts.dir.canonicalFile }
                            val aside = old.associateWith { File(scratch, "old-" + it.name) }
                            aside.forEach { (from, to) -> from.renameTo(to) }
                            if (!File(scratch, folder).renameTo(there)) { aside.forEach { (from, to) -> to.renameTo(from) }; return@edit false }
                            l.removeAll(::mine)
                            l.add(dicts.entryOf(report).put("owner", owner).put("key", key))
                        }
                    }
                    if (placed) report.toString() else report.put("success", false).put("error", "title taken by another dictionary, or the move into the store failed").toString()
                } finally {
                    zip.delete(); scratch.deleteRecursively()
                }
            }
            else -> ""
        }
    }

    private fun dropOwned(match: (JSONObject) -> Boolean): Boolean = synchronized(NativeEngine) {
        val gone = ArrayList<String>()
        dicts.edit { l -> l.filter(match).mapTo(gone) { it.getString("folder") }; l.removeAll(match); gone.isNotEmpty() }
        gone.forEach { f -> File(dicts.dir, f).takeIf { it.canonicalFile.parentFile == dicts.dir.canonicalFile }?.deleteRecursively() }
        gone.isNotEmpty()
    }

    override fun openStream(path: String, write: Boolean): ParcelFileDescriptor {
        val f = resolve(path) ?: throw IOException("EACCES")
        if (!write) {
            if (!f.isFile) throw FileNotFoundException()
            return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        f.parentFile?.mkdirs()
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE)
    }

    override fun state(stored: JSONObject?) = dicts.state(stored)

    override fun apply(state: JSONObject) = dicts.apply(state)

    override fun clearVisible() = dicts.clearVisible()

    override fun fs(op: String, a: String, b: String, c: String): String = try {
        "ok:" + run(op, a, b, c)
    } catch (e: FileNotFoundException) {
        "err:ENOENT"
    } catch (e: IOException) {
        Log.w("Hachidori", "fs $op $a: $e")
        "err:" + (e.message?.takeIf { it.startsWith("E") && !it.contains(' ') } ?: "EIO")
    }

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
}
