package io.github.pedrubik2000.hachidori

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class PcSettingsSync(private val hub: PcHub, private val seenSettings: AtomicFile, private val dataDir: File, private val by: String) {

    private fun exchange(theirs: JSONObject = JSONObject()): JSONObject {
        val r = hub.backend.call(SETTINGS, JSONArray(listOf(theirs.toString())).toString())
        if (r.startsWith("!native-error:") || r.isEmpty()) throw java.io.IOException("owner store: ${r.removePrefix("!native-error:")}")
        return JSONObject(r)
    }

    private fun seededDictionaries(n: String, file: JSONObject, seen: JSONObject?, flat: Map<String, Any?>) =
        seen == null && n.startsWith("hd.d.") && n in flat && file.optJSONObject(n)?.optLong("t") == 0L

    fun run() {
        if (hub.linked()) return
        val (opts, dicts, sel) = hub.locked { Triple(hub.store.optJSONObject("options"), hub.store.optJSONObject(DICTIONARY_STATE), hub.store.optJSONObject(SettingsNames.SELECTION)) }
        val base = SettingsNames.flatten(opts, dicts)
        val flat = SettingsNames.withActive(base, sel)
        val seen = runCatching { JSONObject(String(seenSettings.readFully())) }.getOrNull()
        val t = if (seen == null) 0L else System.currentTimeMillis()
        val before = exchange()
        val out = JSONObject()
        for ((n, v) in flat) if (when {
            n == SettingsNames.ACTIVE -> seen?.has(n) == true && !SettingsNames.same(seen.opt(n), v)
            seen == null -> !before.has(n)
            else -> !SettingsNames.same(seen.opt(n), v)
        }) {
            val value = if (n.startsWith("hd.d.")) SettingsNames.keepMissing(v, before.optJSONObject(n)?.opt("v")) else v
            out.put(n, JSONObject().put("v", value).put("t", t).put("by", by))
        }
        val file = if (out.length() > 0) exchange(out) else before
        val changes = file.keys().asSequence().map { it to file.getJSONObject(it).opt("v") }
            .filter { (n, v) -> v != null && v != JSONObject.NULL && !SettingsNames.same(v, flat[n]) && !(n !in flat && seen?.has(n) == true) && !seededDictionaries(n, file, seen, flat) }.toMap()
        val (o0, d) = SettingsNames.apply(opts, dicts, changes)
        val o = SettingsNames.withWordAudio(o0 ?: opts, hub.wordAudio) ?: o0
        val s = SettingsNames.select(o ?: opts, sel, changes[SettingsNames.ACTIVE])
        val now = if (s != null || (o != null || d != null) && !SettingsNames.sameMaps(SettingsNames.flatten(o ?: opts, d ?: dicts), base)) {
            if (hub.locked { hub.store.opt("options") !== opts || hub.store.opt(DICTIONARY_STATE) !== dicts || hub.store.opt(SettingsNames.SELECTION) !== sel }) return hub.syncSettings()
            File(dataDir, "hachidori-storage.before-settings-sync.json").takeUnless { it.exists() }?.let { f -> runCatching { f.writeText(hub.locked { hub.store.toString() }) } }
            val applied = d?.let { synchronized(hub.dictLock) { hub.backend.apply(it) } }
            val ok = hub.locked {
                if (hub.store.opt("options") !== opts || hub.store.opt(DICTIONARY_STATE) !== dicts || hub.store.opt(SettingsNames.SELECTION) !== sel) return@locked false
                val c = JSONObject()
                fun swap(k: String, v: JSONObject) { c.put(k, JSONObject().put("newValue", v).apply { hub.store.opt(k)?.let { put("oldValue", it) } }); hub.store.put(k, v) }
                o?.let { swap("options", it) }
                applied?.let { swap(DICTIONARY_STATE, it) }
                s?.let { swap(SettingsNames.SELECTION, it) }
                hub.changed(-1, c)
                true
            }
            if (!ok) {
                if (applied != null) hub.locked { hub.store.optJSONObject(DICTIONARY_STATE) }?.let { synchronized(hub.dictLock) { hub.backend.apply(it) } }
                return hub.syncSettings()
            }
            hub.log("settings sync: took ${changes.keys}")
            SettingsNames.withActive(SettingsNames.flatten(o0 ?: opts, applied ?: dicts), s ?: sel)
        } else flat
        val w = seenSettings.startWrite()
        try { w.write(JSONObject(now).toString().toByteArray()); seenSettings.finishWrite(w) } catch (e: java.io.IOException) { seenSettings.failWrite(w); hub.log("settings sync: seen file not written: $e") }
        if (o !== o0) hub.syncSettings()
    }
}
