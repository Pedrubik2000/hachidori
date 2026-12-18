package io.github.pedrubik2000.hachidori

import org.json.JSONArray
import org.json.JSONObject

object SettingsNames {
    private val GLOBAL = setOf(
        "hoverEnabled", "googleDocs", "customPopupCss", "userScripts", "smallerAnkiCards", "youtubeMining", "experimental",
        "videoAudioFormat", "videoAudioBitrate", "videoImageFormat", "videoImageQuality", "automaticBackupDays",
        "useLessRamByDefault", "lowMemoryMode", "dictionaryEntryStorage", "dictionaryIndexStorage",
        "showToolbarSearchButton", "searchClickLookup", "searchRomajiConversion", "searchWindowWidthPx",
        "searchWindowHeightPx", "keybinds", "searchHistoryEnabled", "searchHistoryLimit",
    )
    private val MACHINE = setOf("keybinds", "useLessRamByDefault", "lowMemoryMode", "dictionaryEntryStorage", "dictionaryIndexStorage", "sharing")
    private val SKIP = setOf("revision", "profiles", "anki")
    const val JA = "ja"
    const val ACTIVE = "local.activeProfile"
    const val SELECTION = "languageSelection"

    fun withActive(flat: Map<String, Any>, selection: JSONObject?): Map<String, Any> =
        selection?.optString("activeProfileId")?.takeIf { it.isNotEmpty() }?.let { flat + (ACTIVE to it) } ?: flat

    fun select(options: JSONObject?, selection: JSONObject?, id: Any?): JSONObject? {
        val want = id as? String ?: return null
        if (profiles(options)?.any { it.optString("id") == want } != true) return null
        if (selection?.optString("activeProfileId") == want) return null
        val s = selection?.let { JSONObject(it.toString()) } ?: JSONObject()
        return s.put("activeProfileId", want).put("revision", s.optLong("revision", 0) + 1)
    }

    const val WORD_AUDIO_ID = "app-word-audio"

    fun withWordAudio(options: JSONObject?, url: String?): JSONObject? {
        if (url.isNullOrEmpty()) return null
        val o = options?.let { JSONObject(it.toString()) } ?: return null
        val targets = profiles(o)?.filter { it.optString("language", JA).ifEmpty { JA } == JA }
            ?.map { p -> p.optJSONObject("settings") ?: JSONObject().also { p.put("settings", it) } } ?: listOf(o)
        var changed = false
        for (t in targets) {
            val list = t.optJSONArray("audioSources")?.let { a -> List(a.length()) { a.optJSONObject(it) }.filterNotNull() }
                ?: listOf(JSONObject().put("id", "default-tts").put("type", "text-to-speech-reading").put("enabled", true).put("url", "").put("voice", ""))
            if (list.any { it.optString("id") == WORD_AUDIO_ID || it.optString("url") == url }) continue
            val ours = JSONObject().put("id", WORD_AUDIO_ID).put("type", "custom-json").put("enabled", true).put("url", url).put("voice", "")
            t.put("audioSources", JSONArray(listOf(ours) + list))
            changed = true
        }
        return if (changed) o.put("revision", o.optLong("revision", 0) + 1) else null
    }

    private fun profiles(o: JSONObject?) = o?.optJSONArray("profiles")?.let { a -> List(a.length()) { a.getJSONObject(it) } }

    private fun canon(v: Any?): String = when (v) {
        is JSONObject -> v.keys().asSequence().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canon(v.opt(it)) }
        is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canon(v.opt(it)) }
        is Number -> v.toDouble().toString()
        is String -> JSONObject.quote(v)
        null -> "null"
        else -> v.toString()
    }

    fun same(a: Any?, b: Any?): Boolean = canon(a) == canon(b)

    fun sameMaps(a: Map<String, Any>, b: Map<String, Any>) = a.keys == b.keys && a.all { (k, v) -> same(v, b[k]) }

    fun keepMissing(ours: Any, theirs: Any?): Any {
        val o = ours as? JSONObject ?: return ours
        val t = (theirs as? JSONObject)?.optJSONArray("dictionaries") ?: return ours
        val list = o.optJSONArray("dictionaries")?.let { a -> MutableList(a.length()) { a.getJSONObject(it) } } ?: return ours
        val have = list.map { it.optString("id") }.toSet()
        for (i in 0 until t.length()) t.optJSONObject(i)?.takeIf { it.optString("id") !in have }?.let { list.add(i.coerceAtMost(list.size), it) }
        return JSONObject(o.toString()).put("dictionaries", JSONArray(list))
    }

    fun flatten(options: JSONObject?, dicts: JSONObject?): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        val o = options ?: JSONObject()
        val ps = profiles(o)
        for (k in o.keys()) {
            if (k in SKIP || k in MACHINE) continue
            if (k in GLOBAL) out["hd.g.$k"] = o.get(k) else if (ps == null) out["hd.p.$JA.$k"] = o.get(k)
        }
        if (ps == null) o.optJSONObject("anki")?.let { a -> a.opt("templates")?.let { out["hd.p.$JA.anki"] = JSONObject().put("templates", projected(a, it)) } }
        else {
            out["hd.profiles"] = JSONArray(ps.map { JSONObject().put("id", it.getString("id")).put("language", it.optString("language")) })
            for (p in ps) {
                val id = p.getString("id")
                p.optJSONObject("settings")?.let { s -> for (k in s.keys()) if (k !in MACHINE) out["hd.p.$id.$k"] = s.get(k) }
                p.optJSONObject("packSettings")?.let { out["hd.p.$id.pack"] = it }
            }
        }
        val d = dicts ?: return out
        val dp = d.optJSONObject("profiles")
        if (dp != null) for (id in dp.keys()) out["hd.d.$id"] = dp.get(id)
        else if (d.has("dictionaries")) out["hd.d.$JA"] = JSONObject()
            .put("dictionaries", JSONArray(rows(d).map { JSONObject().put("id", it.optString("id")).put("enabled", it.optBoolean("enabled", true)) }))
            .put("groups", d.optJSONArray("groups") ?: JSONArray())
        return out
    }

    private val ANKI_FIRST_TEMPLATE = listOf("deck", "model", "tags", "fields", "duplicateScope", "duplicateBehavior", "captureScreenshot", "fieldTemplates")

    private fun projected(anki: JSONObject, templates: Any): Any {
        val list = templates as? JSONArray ?: return templates
        val first = list.optJSONObject(0) ?: return templates
        if (!ANKI_FIRST_TEMPLATE.all { anki.has(it) } || ANKI_FIRST_TEMPLATE.all { same(anki.opt(it), first.opt(it)) }) return templates
        val merged = JSONObject(first.toString()).also { m -> ANKI_FIRST_TEMPLATE.forEach { m.put(it, anki.get(it)) } }
        return JSONArray(list.toString()).put(0, merged)
    }

    private fun withTemplates(anki: JSONObject?, templates: Any): JSONObject {
        val a = (anki ?: JSONObject()).put("templates", templates)
        val first = (templates as? JSONArray)?.optJSONObject(0)
        ANKI_FIRST_TEMPLATE.forEach { k -> if (first != null && first.has(k)) a.put(k, first.get(k)) else a.remove(k) }
        return a
    }

    private fun rows(d: JSONObject) = d.optJSONArray("dictionaries")?.let { a -> List(a.length()) { a.getJSONObject(it) } }.orEmpty()

    fun apply(options: JSONObject?, dicts: JSONObject?, changes: Map<String, Any?>): Pair<JSONObject?, JSONObject?> {
        val o = options?.let { JSONObject(it.toString()) } ?: JSONObject()
        val d = dicts?.let { JSONObject(it.toString()) }
        var oDirty = false; var dDirty = false
        fun set(target: JSONObject, k: String, v: Any?) { if (v == null || v == JSONObject.NULL) target.remove(k) else target.put(k, v) }
        changes["hd.profiles"]?.let { v ->
            val ps = profiles(o) ?: return@let
            val byId = ps.associateBy { it.getString("id") }
            val wanted = (v as? JSONArray)?.let { a -> List(a.length()) { a.getJSONObject(it) } } ?: return@let
            o.put("profiles", JSONArray(wanted.map { w -> byId[w.getString("id")] ?: JSONObject().put("id", w.getString("id")).put("language", w.optString("language")).put("settings", JSONObject()).put("packSettings", JSONObject()) }))
            oDirty = true
        }
        for ((name, v) in changes) {
            if (v == null || v == JSONObject.NULL || name.substringAfterLast('.') in MACHINE) continue
            when {
                name.startsWith("hd.g.") -> name.removePrefix("hd.g.").takeIf { it in GLOBAL && it !in MACHINE }?.let { set(o, it, v); oDirty = true }
                name.startsWith("hd.p.") -> {
                    val id = name.removePrefix("hd.p.").substringBefore('.')
                    val k = name.removePrefix("hd.p.$id.")
                    val ps = profiles(o)
                    if (ps == null) {
                        if (id != JA) continue
                        if (k == "anki") { (v as? JSONObject)?.opt("templates")?.let { o.put("anki", withTemplates(o.optJSONObject("anki"), it)) } ?: continue }
                        else if (k !in GLOBAL && k !in SKIP) set(o, k, v)
                        oDirty = true
                    } else {
                        val p = ps.firstOrNull { it.getString("id") == id } ?: continue
                        if (k == "pack") p.put("packSettings", v as? JSONObject ?: JSONObject())
                        else set(p.optJSONObject("settings") ?: JSONObject().also { p.put("settings", it) }, k, v)
                        oDirty = true
                    }
                }
                name.startsWith("hd.d.") && d != null -> {
                    val id = name.removePrefix("hd.d.")
                    val list = v as? JSONObject ?: continue
                    val dp = d.optJSONObject("profiles")
                    if (dp != null) { dp.put(id, list); dDirty = true; continue }
                    if (id != JA) continue
                    val want = list.optJSONArray("dictionaries")?.let { a -> List(a.length()) { a.getJSONObject(it) } }.orEmpty()
                    val byId = rows(d).associateBy { it.optString("id") }
                    val ordered = want.mapNotNull { w -> byId[w.optString("id")]?.put("enabled", w.optBoolean("enabled", true)) }
                    val rest = rows(d).filter { r -> want.none { it.optString("id") == r.optString("id") } }
                    d.put("dictionaries", JSONArray(ordered + rest)).put("groups", list.optJSONArray("groups") ?: JSONArray())
                    dDirty = true
                }
            }
        }
        if (oDirty) o.put("revision", o.optLong("revision", 0) + 1)
        if (dDirty) d!!.put("revision", d.optLong("revision", -1) + 1)
        return (if (oDirty) o else null) to (if (dDirty) d else null)
    }
}
