package io.github.pedrubik2000.hachidori

import android.util.AtomicFile
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal const val DICTIONARY_STATE = "dictionaryState"
internal const val ROOT = "/dicts/"
internal const val LIST_FILE = "dictionaries.json"
const val MEDIA_BYTES = "hdw_media_bytes"
internal val ROOT_SAFE = setOf("rmdir", "unlink", "rename", "put")
private const val HIDDEN_PREFIX = "kumapie series characters · al:"
private val ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

internal fun folderName(title: String): String {
    if (title.isNotEmpty() && title != "." && title != ".." && title.none { it == '/' || it == '\\' || it == '\u0000' }) return title
    var hash = 0x811c9dc5.toInt()
    for (b in title.toByteArray(Charsets.UTF_8)) hash = (hash xor (b.toInt() and 0xff)) * 0x01000193
    return title.map { if (it == '/' || it == '\\' || it == ':' || it == '\u0000') '_' else it }.joinToString("") + " #%08x".format(hash)
}

object DictionaryListLock

internal class DictionaryStore(val dir: File) {
    init { dir.mkdirs() }
    private val listFile = File(dir, LIST_FILE)
    private val file = AtomicFile(listFile)
    private val indexes = HashMap<String, Pair<Long, JSONObject>>()
    private var refusedAt = 0L
    private var refusedSet = emptySet<String>()

    private fun load(): List<JSONObject>? {
        var last: Throwable? = null
        repeat(5) { i ->
            try {
                val a = JSONArray(String(file.readFully(), Charsets.UTF_8))
                return (0 until a.length()).map { a.getJSONObject(it) }
            } catch (e: Exception) {
                if (e is java.io.FileNotFoundException && !listFile.exists()) return emptyList()
                last = e
                if (i < 4) Thread.sleep(100)
            }
        }
        Log.w("Hachidori", "dictionaries.json unreadable, list left as it is: $last")
        return null
    }

    private fun save(list: List<JSONObject>): Boolean {
        val out = file.startWrite()
        return try {
            out.write(JSONArray(list).toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
            true
        } catch (e: java.io.IOException) {
            file.failWrite(out)
            Log.w("Hachidori", "dictionaries.json not written: $e")
            false
        }
    }

    private fun hidden(e: JSONObject) = e.optString("title").startsWith(HIDDEN_PREFIX)

    private fun owned(e: JSONObject) = e.has("owner")

    private fun index(folder: String): JSONObject? {
        val f = File(File(dir, folder), "index.json")
        if (!f.isFile) return null
        val stamp = f.lastModified() xor f.length()
        indexes[folder]?.takeIf { it.first == stamp }?.let { return it.second }
        return runCatching { JSONObject(f.readText()) }.getOrNull()?.also { indexes[folder] = stamp to it }
    }

    private fun supported(e: JSONObject): Boolean {
        val folder = e.getString("folder")
        val title = index(folder)?.optString("title") ?: return true
        return folder.substringAfterLast('/') == folderName(title)
    }

    private fun stamp() = listFile.lastModified() xor (listFile.length() shl 40)

    fun refused(): Set<String> = synchronized(DictionaryListLock) {
        val stamp = stamp()
        if (stamp != refusedAt) refusedOf(load() ?: return refusedSet, stamp)
        refusedSet
    }

    private fun refusedOf(all: List<JSONObject>, stamp: Long): Set<String> {
        if (stamp != refusedAt) {
            val odd = all.filterNot(::hidden).filterNot(::supported).map { it.getString("folder") }
            if (odd.isNotEmpty()) Log.w("Hachidori", "dictionaries kept out of Hachidori (folder is not the upstream folder name of the title): $odd")
            refusedSet = all.filter(::hidden).map { it.getString("folder") }.toSet() + odd
            refusedAt = stamp
        }
        return refusedSet
    }

    private fun longKey(folder: String): Int = runCatching {
        val h = File(File(dir, folder), "scan.idx").inputStream().use { it.readNBytes(16) }
        val b = java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        if (h.size == 16 && b.getInt(0) == 0x49534448 && b.getInt(4) == 1) b.getShort(12).toInt() and 0xffff else 0
    }.getOrDefault(0)

    private fun id(title: String) = MessageDigest.getInstance("SHA-256").digest(title.toByteArray(Charsets.UTF_8)).take(16).joinToString("") { "%02x".format(it) }

    private fun n(o: JSONObject?, vararg path: String): Long {
        var cur: JSONObject? = o
        for (p in path.dropLast(1)) cur = cur?.optJSONObject(p)
        return cur?.optLong(path.last()) ?: 0
    }

    private fun text(v: String?): Any = if (v.isNullOrBlank() || v == "null") JSONObject.NULL else v

    private fun row(e: JSONObject, index: JSONObject, old: JSONObject?, syncEnabled: Boolean): JSONObject {
        val folder = e.getString("folder")
        val title = index.optString("title", e.getString("title"))
        val installed = index.optLong("importDate", -1).takeIf { it > 0 }?.let { ISO.format(Instant.ofEpochMilli(it)) }
            ?: old?.optString("installedAt")?.takeIf { it.isNotEmpty() } ?: ISO.format(Instant.ofEpochMilli(File(dir, folder).lastModified()))
        val r = old?.let { JSONObject(it.toString()) } ?: JSONObject()
            .put("displayName", JSONObject.NULL).put("favorite", false).put("lastUpdateCheck", JSONObject.NULL)
            .put("isUpdatable", index.optBoolean("isUpdatable"))
            .put("indexUrl", text(index.optString("indexUrl"))).put("downloadUrl", text(index.optString("downloadUrl")))
        if (old == null || syncEnabled) r.put("enabled", e.optBoolean("enabled", true))
        return r.put("id", id(title)).put("title", title).put("path", ROOT + folder)
            .put("revision", index.optString("revision"))
            .put("language", text(index.optString("sourceLanguage"))).put("frequencyMode", text(index.optString("frequencyMode")))
            .put("termCount", n(index, "counts", "terms", "total"))
            .put("frequencyCount", n(index, "counts", "termMeta", "freq") + n(index, "counts", "kanjiMeta", "freq"))
            .put("pitchCount", n(index, "counts", "termMeta", "pitch") + n(index, "counts", "termMeta", "ipa"))
            .put("kanjiCount", n(index, "counts", "kanji", "total")).put("mediaCount", n(index, "counts", "media", "total"))
            .put("longKeyLength", longKey(folder)).put("installedAt", installed)
    }

    private fun rows(a: JSONArray?) = (0 until (a?.length() ?: 0)).map { a!!.getJSONObject(it) }

    fun state(stored: JSONObject?): JSONObject? = synchronized(DictionaryListLock) { stateLocked(stored) }

    private fun stateLocked(stored: JSONObject?): JSONObject? {
        val profiles = stored?.has("profiles") == true
        val old = rows(stored?.optJSONArray("dictionaries")).associateBy { it.optString("path") }
        val list = load() ?: return stored
        val fresh = list.filterNot(::hidden).filter(::supported).mapNotNull { e ->
            val idx = index(e.getString("folder")) ?: return@mapNotNull null
            row(e, idx, old[ROOT + e.getString("folder")], !profiles)
        }
        if (stored == null && fresh.isEmpty()) return null
        val listed = list.map { ROOT + it.getString("folder") }.toSet()
        val freshPaths = fresh.map { it.getString("path") }.toSet()
        val keptRows = rows(stored?.optJSONArray("dictionaries")).withIndex().filter { (_, r) -> r.optString("path") !in freshPaths && r.optString("path") in listed }
        val next = if (profiles) {
            val freshByPath = fresh.associateBy { it.getString("path") }
            old.values.mapNotNull { freshByPath[it.optString("path")] ?: it.takeIf { r -> r.optString("path") in listed } } + fresh.filter { it.getString("path") !in old }
        } else fresh.toMutableList().also { list -> keptRows.forEach { (i, r) -> list.add(i.coerceAtMost(list.size), r) } }
        val same = stored != null && old.size == next.size && rows(stored.optJSONArray("dictionaries")).let { a ->
            next.indices.all { i -> a[i].let { it.optString("path") == next[i].optString("path") && it.optBoolean("enabled") == next[i].optBoolean("enabled") && it.optString("id") == next[i].optString("id") && it.optLong("termCount") == next[i].optLong("termCount") } }
        }
        val profileMap = stored?.optJSONObject("profiles")?.let { JSONObject(it.toString()) }
        val owners = list.filter(::owned).associateBy { ROOT + it.getString("folder") }
        var joined = false
        if (profileMap != null) for (r in next) {
            val e = owners[r.optString("path")] ?: continue
            val list = profileMap.optJSONObject(e.optString("lang", "ja").ifEmpty { "ja" })?.optJSONArray("dictionaries") ?: continue
            if ((0 until list.length()).none { list.optJSONObject(it)?.optString("id") == r.optString("id") }) {
                list.put(JSONObject().put("id", r.optString("id")).put("enabled", true)); joined = true
            }
        }
        if (same && !joined) return stored
        run {
            val nextByPath = next.associateBy { it.optString("path") }
            val missing = old.keys.filter { it !in nextByPath }
            val added = nextByPath.keys.filter { it !in old }
            val changed = old.filter { (k, v) -> nextByPath[k]?.let { n -> n.optLong("termCount") != v.optLong("termCount") || n.optBoolean("enabled") != v.optBoolean("enabled") || n.optString("id") != v.optString("id") } == true }.keys
            Log.w("Hachidori", "state diff rev=${stored?.optLong("revision")} profiles=$profiles missing=$missing added=$added changed=$changed")
        }
        if (profiles) Log.w("Hachidori", "dictionaryState has profiles: the dictionary set is synced, enabled flags and profile membership are not")
        val out = JSONObject(stored?.toString() ?: """{"schemaVersion":1,"revision":-1,"groups":[]}""")
        if (joined) out.put("profiles", profileMap)
        return out.put("dictionaries", JSONArray(next)).put("revision", out.optLong("revision", -1) + 1)
    }

    fun add(entry: JSONObject): Boolean = synchronized(DictionaryListLock) {
        val list = load() ?: return false
        list.any { it.getString("folder") == entry.getString("folder") } || save(list + entry)
    }

    fun entryOf(report: JSONObject): JSONObject {
        val folder = folderName(report.getString("title"))
        val index = runCatching { JSONObject(File(File(dir, folder), "index.json").readText(Charsets.UTF_8)) }.getOrNull()
        return JSONObject().put("folder", folder).put("title", report.getString("title"))
            .put("lang", index?.optString("sourceLanguage")?.takeIf { it.isNotBlank() } ?: "ja").put("group", "")
            .put("revision", index?.optString("revision").orEmpty()).put("terms", report.optLong("termCount"))
            .put("freq", report.optLong("frequencyCount")).put("pitch", report.optLong("pitchCount"))
            .put("kanji", report.optLong("kanjiCount")).put("updatable", index?.optBoolean("isUpdatable") ?: false)
            .put("enabled", true)
    }

    fun entries(): List<JSONObject> = synchronized(DictionaryListLock) { load() ?: throw java.io.IOException("dictionaries.json unreadable") }

    fun edit(change: (MutableList<JSONObject>) -> Boolean): Boolean = synchronized(DictionaryListLock) {
        val list = load()?.toMutableList() ?: return false
        change(list) && save(list)
    }

    fun clearVisible(): Boolean = synchronized(DictionaryListLock) { clearVisibleLocked() }

    private fun clearVisibleLocked(): Boolean {
        val stamp = stamp()
        val list = load() ?: return false
        val refused = refusedOf(list, stamp)
        return save(list.filter { hidden(it) || owned(it) || it.getString("folder") in refused })
    }

    fun apply(state: JSONObject, keepAll: Boolean = false): JSONObject? = synchronized(DictionaryListLock) { applyLocked(state, keepAll) }

    private fun applyLocked(state: JSONObject, keepAll: Boolean): JSONObject? {
        val rows = rows(state.optJSONArray("dictionaries"))
        val profiles = state.has("profiles")
        val stamp = stamp()
        val list = load() ?: return null
        if (rows.isEmpty() && list.any { !hidden(it) && !owned(it) }) return null.also { Log.w("Hachidori", "empty dictionaryState refused: the list has ${list.size} dictionaries") }
        val byFolder = list.associateBy { it.getString("folder") }
        val refused = refusedOf(list, stamp)
        val shown = ArrayList<JSONObject>()
        for (r in rows) {
            val folder = r.optString("path").removePrefix(ROOT)
            val existing = byFolder[folder]
            if (existing?.let(::owned) == true && !profiles) existing.put("enabled", r.optBoolean("enabled", true))
            if (folder in refused || existing?.let(::owned) == true) continue
            val e = existing ?: JSONObject().put("folder", folder).put("title", r.optString("title")).put("lang", (r.opt("language") as? String)?.takeIf { it.isNotBlank() } ?: "ja").put("group", "")
            e.put("revision", r.optString("revision")).put("terms", r.optLong("termCount")).put("freq", r.optLong("frequencyCount"))
                .put("pitch", r.optLong("pitchCount")).put("kanji", r.optLong("kanjiCount"))
                .put("updatable", r.optBoolean("isUpdatable")).put("indexUrl", r.opt("indexUrl")?.takeIf { it != JSONObject.NULL }).put("downloadUrl", r.opt("downloadUrl")?.takeIf { it != JSONObject.NULL })
            if (existing == null || !profiles) e.put("enabled", r.optBoolean("enabled", true))
            shown += e
        }
        if (keepAll) shown += list.filter { e -> !hidden(e) && !owned(e) && e.getString("folder") !in refused && shown.none { it.getString("folder") == e.getString("folder") } }
        val kept = list.filter { hidden(it) || owned(it) || it.getString("folder") in refused }
        val out = ArrayList<JSONObject>()
        var next = 0
        for (e in list) {
            if (e in kept) out += e else if (next < shown.size) out += shown[next++]
        }
        out += shown.drop(next)
        return if (save(out)) state else null
    }
}
