package io.github.pedrubik2000.hachidori

import org.json.JSONArray
import org.json.JSONObject

internal class PcBridge(private val hub: PcHub, private val view: PcPage, private val tab: Int, private val trusted: Boolean) {
    private fun own(id: Int) = hub.ctxs[id]?.takeIf { it.view === view }

    fun jsLog(text: String) = hub.log("js tab=$tab $text")

    fun base() = HD_BASE
    fun manifest() = hub.manifest
    fun tabId() = tab

    fun take(key: Int): String = hub.locked { hub.take(key, view) }

    fun register(json: String): Int = hub.locked { hub.register(view, tab, trusted, json) }

    fun unregister(id: Int) = hub.locked { if (own(id) != null) hub.remove(id) }

    fun send(from: Int, r: String, json: String) = hub.locked {
        val src = own(from) ?: return@locked
        hub.whenUp(src) { if (own(from) != null) hub.route(src, r, json, hub.ctxs.values.filter { it.page && it.id != from }, "msg") }
    }

    fun tabSend(from: Int, r: String, tabId: Int, json: String) = hub.locked {
        val src = own(from) ?: return@locked
        hub.route(src, r, json, if (!trusted) emptyList() else hub.ctxs.values.filter { !it.page && it.tabId == tabId }, "tab$tabId")
    }

    fun run(from: Int, tabId: Int, documentIds: String, code: String): Int = hub.locked {
        if (!trusted || own(from) == null) return@locked 0
        val docs = runCatching { JSONArray(documentIds) }.getOrNull()?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }.orEmpty()
        val tab = hub.ctxs.values.filter { !it.page && it.tabId == tabId }
        if (tab.any { it.frameId != 0 && "doc${it.id}" in docs }) return@locked 0
        val views = tab.filter { it.frameId == 0 && (docs.isEmpty() || "doc${it.id}" in docs) }.map { it.view }.distinct()
        hub.post { views.filter { v -> hub.locked { hub.ctxs.values.any { it.view === v } } }.forEach { it.eval(code) } }
        views.size
    }

    fun tabs(): String = hub.locked {
        val out = JSONArray()
        if (trusted) hub.ctxs.values.filter { !it.page }.distinctBy { it.tabId }.forEach { out.put(JSONObject().put("id", it.tabId).put("url", it.tabUrl)) }
        out.toString()
    }

    fun reply(r: String, from: Int, has: Boolean, json: String) = hub.locked {
        if (own(from) == null) return@locked
        val targets = hub.requestTargets(r) ?: return@locked
        if (from !in targets) return@locked
        if (has) hub.finish(r, true, json) else hub.gone(r, from, json != "none")
    }

    fun connect(from: Int, p: String, name: String) = hub.locked {
        val src = own(from) ?: return@locked
        hub.whenUp(src) { if (own(from) != null) hub.connect(src, p, name, if (!trusted) emptyList() else hub.ctxs.values.filter { it.page && it.id != from }) }
    }

    fun portSend(p: String, from: Int, json: String) = hub.locked { if (own(from) != null) hub.portSend(p, from, json) }

    fun portClose(p: String, from: Int) = hub.locked { if (own(from) != null) hub.closePort(p, from) }

    fun sGet(keys: String): String {
        if (keys == "null" || DICTIONARY_STATE in keys) synchronized(hub.dictLock) { hub.dictionaryState() }
        return hub.locked {
            if (keys == "null") return@locked hub.store.toString()
            val list = JSONArray(keys)
            val out = JSONObject()
            for (i in 0 until list.length()) hub.store.opt(list.getString(i))?.let { out.put(list.getString(i), it) }
            out.toString()
        }
    }

    fun sSet(from: Int, json: String): Boolean {
        if (!trusted || hub.locked { own(from) } == null) return false
        val items = JSONObject(json)
        items.optJSONObject(DICTIONARY_STATE)?.takeUnless { hub.linked() || hub.linked(items.optJSONObject("sharing")) }?.let { incoming ->
            val applied = synchronized(hub.dictLock) {
                hub.dictionaryState()
                val current = hub.locked { hub.store.optJSONObject(DICTIONARY_STATE)?.optLong("revision", -1) ?: -1 }
                if (incoming.optLong("revision", -1) <= current) {
                    hub.log("dictionaryState write refused: revision ${incoming.optLong("revision", -1)} after $current")
                    hub.refuse("dictionary list changed, retry")
                    return false
                }
                hub.backend.apply(incoming)
            } ?: run {
                hub.refuse("dictionary list could not be saved")
                return false
            }
            items.put(DICTIONARY_STATE, applied)
        }
        return hub.locked {
            val changes = JSONObject()
            for (k in items.keys()) {
                val old = hub.store.opt(k)
                val new = items.get(k)
                if (old?.toString() == new.toString()) continue
                changes.put(k, JSONObject().put("newValue", new).apply { if (old != null) put("oldValue", old) })
                hub.store.put(k, new)
            }
            hub.changed(from, changes)
            if (changes.has("options") || changes.has(DICTIONARY_STATE) || changes.has(SettingsNames.SELECTION)) hub.syncSettings()
            true
        }
    }

    fun sReason(): String = hub.reason()

    fun sRemove(from: Int, keys: String): Boolean {
        if (!trusted || hub.locked { own(from) } == null) return false
        val list = JSONArray(keys)
        if ((0 until list.length()).any { list.getString(it) == DICTIONARY_STATE } && !hub.linked() && !synchronized(hub.dictLock) { hub.clearList() }) return false
        return hub.locked {
            val changes = JSONObject()
            for (i in 0 until list.length()) hub.store.remove(list.getString(i))?.let { changes.put(list.getString(i), JSONObject().put("oldValue", it)) }
            hub.changed(from, changes)
            true
        }
    }

    fun sClear(from: Int): Boolean {
        if (!trusted || hub.locked { own(from) } == null) return false
        if (!hub.linked() && !synchronized(hub.dictLock) { hub.clearList() }) return false
        return hub.locked {
            val changes = JSONObject()
            for (k in hub.store.keys().asSequence().toList()) changes.put(k, JSONObject().put("oldValue", hub.store.remove(k)))
            hub.changed(from, changes)
            true
        }
    }

    fun wsOpen(from: Int, url: String): Int = hub.locked {
        if (!trusted || own(from) == null || !(url.startsWith("ws://") || url.startsWith("wss://"))) -1 else hub.net.wsOpen(from, url)
    }

    fun wsSend(from: Int, w: Int, text: String) = hub.locked { if (own(from) != null) hub.net.wsSend(from, w, text) }

    fun wsClose(from: Int, w: Int, code: Int, reason: String) = hub.locked { if (own(from) != null) hub.net.wsClose(from, w, code, reason) }

    fun httpPost(from: Int, url: String, body: String): Int = hub.locked {
        if (!trusted || own(from) == null) -1 else hub.net.httpPost(from, url, body)
    }

    fun httpAbort(from: Int, h: Int) = hub.locked { if (trusted && own(from) != null) hub.net.httpAbort(from, h) }

    fun popupShown() { if (tab == POPUP_TAB) hub.post { hub.onPopupShown() } }

    fun popupTap(x: Double, y: Double) { if (tab == POPUP_TAB) hub.post { hub.onPopupTap(x, y) } }

    fun popupBounds(x: Double, y: Double, w: Double, h: Double) { if (tab == POPUP_TAB) hub.post { hub.onPopupBounds(x, y, w, h) } }

    fun popupHidden() { if (tab == POPUP_TAB) hub.post { hub.onPopupHidden() } }

    fun popupEscape() { if (tab == POPUP_TAB) hub.post { hub.onPopupEscape() } }

    fun popupGone() { if (tab == POPUP_TAB) hub.post { hub.onPopupGone() } }

    fun openUrl(url: String) {
        if (!trusted) return
        hub.log("openUrl $url")
        hub.post { hub.open(url) }
    }

    fun download(json: String): Int {
        if (trusted) hub.log("download ignored ${json.take(120)}")
        return 0
    }

    private fun withoutId3(bytes: ByteArray): ByteArray {
        if (bytes.size < 10 || bytes[0] != 'I'.code.toByte() || bytes[1] != 'D'.code.toByte() || bytes[2] != '3'.code.toByte()) return bytes
        val size = (6..9).fold(0) { n, i -> (n shl 7) or (bytes[i].toInt() and 0x7f) } + 10 + (if (bytes[5].toInt() and 0x10 != 0) 10 else 0)
        return if (size < bytes.size) bytes.copyOfRange(size, bytes.size) else bytes
    }

    private fun sceneBytes(audio: Boolean, png: Boolean): String {
        val hook = (if (audio) hub.sceneAudio else hub.scenePicture) ?: return ""
        var bytes = runCatching { hook() }.onFailure { hub.log("scene hook: ${it.message}") }.getOrNull() ?: return ""
        if (audio) bytes = withoutId3(bytes)
        else if (png) bytes = java.io.ByteArrayOutputStream().also { out ->
            val image = javax.imageio.ImageIO.read(bytes.inputStream()) ?: return ""
            javax.imageio.ImageIO.write(image, "png", out)
        }.toByteArray()
        return java.util.Base64.getEncoder().encodeToString(bytes)
    }

    fun scene(from: Int, audio: Boolean, png: Boolean): Int = hub.locked {
        if (!trusted || own(from) == null) return@locked -1
        val k = ++hub.nextScene
        hub.sceneWorker.execute {
            val data = sceneBytes(audio, png)
            hub.locked { hub.deliver(from, JSONObject().put("t", "scene").put("k", k).put("d", data)) }
        }
        k
    }

    fun scenePicture(from: Int, png: Boolean) = if (!trusted || hub.locked { own(from) } == null) "" else sceneBytes(false, png)

    fun sceneAudio(from: Int) = if (!trusted || hub.locked { own(from) } == null) "" else sceneBytes(true, false)

    fun hasScenePicture() = trusted && hub.scenePicture != null

    fun hasSceneAudio() = trusted && hub.sceneAudio != null

    fun canRemoveNote() = trusted && hub.removeNotes != null

    fun removeNotes(ids: String): Boolean {
        val remove = hub.removeNotes?.takeIf { trusted } ?: return false
        return remove(JSONArray(ids).let { a -> List(a.length()) { a.getLong(it) } })
    }
}
