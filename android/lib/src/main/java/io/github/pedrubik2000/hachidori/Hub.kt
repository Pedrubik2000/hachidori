package io.github.pedrubik2000.hachidori

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal const val POPUP_TAB = 3
internal const val HD_HOST = "hachidori.appassets.androidplatform.net"
internal const val HD_BASE = "https://$HD_HOST/"
private const val LINK_ORIGIN = "hoshi://hoshidicts"
private const val KUMA3 = "io.github.pedrubik2000.kuma3"
private const val NO_RECEIVER = "Could not establish connection. Receiving end does not exist."

internal class Hub(context: Context, extensionDir: File, private val backend: DictionaryBackend, private val open: (String) -> Unit) {
    private class Ctx(val id: Int, val view: WebView, val tabId: Int, val page: Boolean, val url: String, val frameId: Int, val tabUrl: String)
    private class Request(val sender: Int, val targets: MutableSet<Int>, var listeners: Boolean = false)
    private class Port(val connector: Int, val receivers: MutableSet<Int>)
    private class Mail(val to: Int, val json: String)
    private class Sock(val ctx: Int, val ws: WebSocket)

    private val main = Handler(Looper.getMainLooper())
    private val appContext = context.applicationContext
    private val ctxs = HashMap<Int, Ctx>()
    private val requests = HashMap<String, Request>()
    private val ports = HashMap<String, Port>()
    private val inbox = ConcurrentHashMap<Int, Mail>()
    private val file = AtomicFile(File(context.filesDir, "hachidori-storage.json"))
    private val store = runCatching { JSONObject(String(file.readFully())) }.getOrDefault(JSONObject())
    internal val manifest = File(extensionDir, "manifest.json").readText()
    private var nextCtx = 0
    private var nextKey = 0
    private var nextWs = 0
    private val socks = HashMap<Int, Sock>()
    private val http by lazy { OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build() }
    private val local by lazy { http.newBuilder().readTimeout(2, java.util.concurrent.TimeUnit.MINUTES).build() }
    private var nextPost = 0
    private val posts = HashMap<Int, Pair<Int, () -> Unit>>()
    @Volatile var appAnki: ((JSONObject) -> JSONObject)? = null
    @Volatile var wordAudio: String? = null
    @Volatile var scenePicture: (() -> ByteArray?)? = null
    @Volatile var sceneAudio: (() -> ByteArray?)? = null
    @Volatile var removeNotes: ((List<Long>) -> Boolean)? = null
    private var nextScene = 0
    private val sceneWorker by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }
    private val ankiWorker by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }
    private val settingsWorker by lazy { java.util.concurrent.Executors.newSingleThreadExecutor() }
    private val seenSettings = AtomicFile(File(context.filesDir, "hachidori-settings-seen.json"))
    private val settingsBy = android.os.Build.MODEL + ":" + context.packageName

    internal fun presetAnki(template: JSONObject): Boolean = locked {
        val old = store.optJSONObject("options") ?: JSONObject()
        if (old.opt("profiles") is JSONArray) return@locked false
        val anki = JSONObject((old.optJSONObject("anki") ?: JSONObject()).toString())
        if (!anki.has("url")) anki.put("url", "http://127.0.0.1:8765")
        if (!anki.has("apiKey")) anki.put("apiKey", "")
        anki.put("templates", JSONArray().put(template))
        for (key in template.keys()) if (key != "id" && key != "name") anki.put(key, template.get(key))
        val new = JSONObject(old.toString()).put("anki", anki).put("revision", old.optLong("revision", 0) + 1)
        store.put("options", new)
        changed(0, JSONObject().put("options", JSONObject().put("newValue", new).put("oldValue", old)))
        true
    }
    var onPopupHidden: () -> Unit = {}
    var onPopupShown: () -> Unit = {}
    var onPopupGone: () -> Unit = {}
    var onPopupTap: (Double, Double) -> Unit = { _, _ -> }

    private fun parse(s: String): Any = org.json.JSONTokener(s).nextValue()

    private fun <T> locked(f: () -> T): T = synchronized(this, f)

    private fun log(line: String) = Log.i("Hachidori", line)

    private fun kind(json: String) = Regex("\"(?:type|t)\":\"([^\"]*)\"").find(json.take(400))?.groupValues?.get(1) ?: "?"

    private fun deliver(to: Int, message: JSONObject) {
        val ctx = ctxs[to] ?: return
        val key = ++nextKey
        inbox[key] = Mail(to, message.toString())
        main.post { if (ctxs[to] != null) ctx.view.evaluateJavascript("window.__hdIn&&__hdIn($to,$key)", null) }
    }

    private fun sender(ctx: Ctx) = JSONObject().put("url", ctx.url).put("frameId", ctx.frameId).put("documentId", "doc${ctx.id}").apply {
        if (!ctx.page) put("tab", JSONObject().put("id", ctx.tabId).put("windowId", 1).put("url", ctx.tabUrl))
    }

    private fun finish(r: String, has: Boolean, value: String?, err: String? = null) {
        val request = requests.remove(r) ?: return
        val reply = JSONObject().put("t", "rep").put("r", r).put("has", has)
        if (value != null) reply.put("v", parse(value))
        if (err != null) reply.put("err", err)
        deliver(request.sender, reply)
    }

    private fun gone(r: String, id: Int, listened: Boolean) {
        val request = requests[r] ?: return
        request.targets.remove(id)
        if (listened) request.listeners = true
        if (request.targets.isEmpty()) finish(r, false, null, if (request.listeners) null else NO_RECEIVER)
    }

    private fun route(from: Ctx, r: String, json: String, targets: List<Ctx>, label: String) {
        log("route $label from=${from.id} to=${targets.map { it.id }} type=${kind(json)}")
        requests[r] = Request(from.id, targets.map { it.id }.toMutableSet())
        if (targets.isEmpty()) finish(r, false, null, NO_RECEIVER)
        val message = parse(json)
        for (t in targets) deliver(t.id, JSONObject().put("t", "msg").put("r", r).put("m", message).put("s", sender(from)))
    }

    private fun closePort(p: String, from: Int) {
        val port = ports[p] ?: return
        if (from == port.connector) {
            ports.remove(p)
            port.receivers.forEach { deliver(it, JSONObject().put("t", "pd").put("p", p)) }
        } else if (port.receivers.remove(from) && port.receivers.isEmpty()) {
            ports.remove(p)
            deliver(port.connector, JSONObject().put("t", "pd").put("p", p))
        }
    }

    private var reason = ""
    private val dictLock = Any()

    private fun refuse(why: String) = locked { reason = why }

    private fun clearList(): Boolean = backend.clearVisible().also { if (!it) refuse("dictionary list could not be saved") }

    private fun linked(sharing: JSONObject? = locked { store.optJSONObject("sharing") }): Boolean = sharing?.optJSONObject("client")?.optString("address").orEmpty().isNotEmpty()

    private fun dictionaryState() {
        if (linked()) return
        val old = locked { store.optJSONObject(DICTIONARY_STATE) }
        val next = backend.state(old)
        if (next?.toString() == old?.toString()) return
        locked {
            if (next == null) store.remove(DICTIONARY_STATE) else store.put(DICTIONARY_STATE, next)
            changed(-1, JSONObject().put(DICTIONARY_STATE, JSONObject().apply { if (next != null) put("newValue", next); if (old != null) put("oldValue", old) }))
        }
    }

    private fun write() {
        val out = file.startWrite()
        try {
            out.write(store.toString().toByteArray())
            file.finishWrite(out)
        } catch (e: java.io.IOException) {
            file.failWrite(out)
        }
    }

    private val saver = Runnable { locked { write() } }

    fun dictionariesChanged() {
        synchronized(dictLock) { dictionaryState() }
        syncSettings()
    }

    fun syncSettings() = settingsWorker.execute { runCatching { syncSettingsNow() }.onFailure { log("settings sync: $it") } }

    private fun syncSettingsNow() {
        if (linked()) return
        val (opts, dicts, sel) = locked { Triple(store.optJSONObject("options"), store.optJSONObject(DICTIONARY_STATE), store.optJSONObject(SettingsNames.SELECTION)) }
        val base = SettingsNames.flatten(opts, dicts)
        val flat = SettingsNames.withActive(base, sel)
        val seen = runCatching { JSONObject(String(seenSettings.readFully())) }.getOrNull()
        val t = if (seen == null) 0L else System.currentTimeMillis()
        val before = HachidoriSettings.exchange(backend)
        val out = JSONObject()
        for ((n, v) in flat) if (when {
            n == SettingsNames.ACTIVE -> seen?.has(n) == true && !SettingsNames.same(seen.opt(n), v)
            seen == null -> !before.has(n)
            else -> !SettingsNames.same(seen.opt(n), v)
        }) {
            val value = if (n.startsWith("hd.d.")) SettingsNames.keepMissing(v, before.optJSONObject(n)?.opt("v")) else v
            out.put(n, JSONObject().put("v", value).put("t", t).put("by", settingsBy))
        }
        val file = if (out.length() > 0) HachidoriSettings.exchange(backend, out) else before
        val changes = file.keys().asSequence().map { it to file.getJSONObject(it).opt("v") }
            .filter { (n, v) -> v != null && v != JSONObject.NULL && !SettingsNames.same(v, flat[n]) && !(n !in flat && seen?.has(n) == true) }.toMap()
        val (o0, d) = SettingsNames.apply(opts, dicts, changes)
        val o = SettingsNames.withWordAudio(o0 ?: opts, wordAudio) ?: o0
        val s = SettingsNames.select(o ?: opts, sel, changes[SettingsNames.ACTIVE])
        val now = if (s != null || (o != null || d != null) && !SettingsNames.sameMaps(SettingsNames.flatten(o ?: opts, d ?: dicts), base)) {
            if (locked { store.opt("options") !== opts || store.opt(DICTIONARY_STATE) !== dicts || store.opt(SettingsNames.SELECTION) !== sel }) return syncSettings()
            File(appContext.filesDir, "hachidori-storage.before-settings-sync.json").takeUnless { it.exists() }?.let { f -> runCatching { f.writeText(locked { store.toString() }) } }
            val applied = d?.let { synchronized(dictLock) { backend.apply(it) } }
            val ok = locked {
                if (store.opt("options") !== opts || store.opt(DICTIONARY_STATE) !== dicts || store.opt(SettingsNames.SELECTION) !== sel) return@locked false
                val c = JSONObject()
                fun swap(k: String, v: JSONObject) { c.put(k, JSONObject().put("newValue", v).apply { store.opt(k)?.let { put("oldValue", it) } }); store.put(k, v) }
                o?.let { swap("options", it) }
                applied?.let { swap(DICTIONARY_STATE, it) }
                s?.let { swap(SettingsNames.SELECTION, it) }
                changed(-1, c)
                true
            }
            if (!ok) {
                if (applied != null) locked { store.optJSONObject(DICTIONARY_STATE) }?.let { synchronized(dictLock) { backend.apply(it) } }
                return syncSettings()
            }
            log("settings sync: took ${changes.keys}")
            SettingsNames.withActive(SettingsNames.flatten(o0 ?: opts, applied ?: dicts), s ?: sel)
        } else flat
        val w = seenSettings.startWrite()
        try { w.write(JSONObject(now).toString().toByteArray()); seenSettings.finishWrite(w) } catch (e: java.io.IOException) { seenSettings.failWrite(w); log("settings sync: seen file not written: $e") }
        if (o !== o0) syncSettings()
    }

    fun flush() {
        main.removeCallbacks(saver)
        locked { write() }
    }

    private fun allowedHost(host: String): Boolean {
        val h = host.lowercase()
        if (h == "localhost" || h == "::1" || h.endsWith(".ts.net")) return true
        val n = h.split('.').map { it.toIntOrNull() ?: return false }
        if (n.size != 4 || n.any { it !in 0..255 }) return false
        return n[0] == 127 || n[0] == 10 || (n[0] == 172 && n[1] in 16..31) || (n[0] == 192 && n[1] == 168) || (n[0] == 100 && n[1] in 64..127)
    }

    private fun remove(id: Int) {
        ctxs.remove(id)
        log("unregister $id")
        inbox.values.removeIf { it.to == id }
        requests.keys.toList().forEach { gone(it, id, false) }
        socks.filterValues { it.ctx == id }.forEach { (w, sock) -> sock.ws.cancel(); socks.remove(w) }
        ports.filterValues { id == it.connector || id in it.receivers }.keys.forEach { closePort(it, id) }
    }

    fun dropView(view: WebView) = locked {
        ctxs.values.filter { it.view === view }.map { it.id }.forEach(::remove)
    }

    fun busy(view: WebView): Boolean = locked {
        val ids = ctxs.values.filter { it.view === view }.map { it.id }.toSet()
        requests.values.any { it.sender in ids || it.targets.any(ids::contains) } ||
            ports.values.any { it.connector in ids || it.receivers.any(ids::contains) }
    }

    fun closeAll() = locked {
        socks.values.forEach { it.ws.cancel() }
        socks.clear()
    }

    private fun wsEvent(w: Int, event: String, data: String = "", code: Int = 0) {
        val sock = socks[w] ?: return
        log("ws $w $event code=$code")
        deliver(sock.ctx, JSONObject().put("t", "ws").put("w", w).put("e", event).put("d", data).put("code", code))
        if (event == "close") socks.remove(w)
    }

    private fun changed(from: Int, changes: JSONObject) {
        if (changes.length() == 0) return
        log("storage change from=$from keys=${changes.keys().asSequence().toList()}")
        ctxs.keys.forEach { deliver(it, JSONObject().put("t", "sc").put("c", changes)) }
        main.removeCallbacks(saver)
        main.postDelayed(saver, 500)
    }

    inner class Bridge(private val view: WebView, private val tab: Int, private val trusted: Boolean) {

        private fun own(id: Int) = ctxs[id]?.takeIf { it.view === view }

        @JavascriptInterface fun base() = HD_BASE
        @JavascriptInterface fun manifest() = this@Hub.manifest
        @JavascriptInterface fun tabId() = tab

        @JavascriptInterface fun take(key: Int): String = locked {
            val mail = inbox[key]
            if (mail == null || ctxs[mail.to]?.view !== view) "{}" else inbox.remove(key)!!.json
        }

        @JavascriptInterface fun register(json: String): Int = locked {
            val info = runCatching { JSONObject(json) }.getOrNull() ?: return@locked -1
            val claimed = info.optString("url")
            val page = trusted && claimed.startsWith(HD_BASE)
            if (trusted && !page) return@locked -1
            val ctx = Ctx(++nextCtx, view, tab, page, claimed, if (info.optInt("frameId") == 0) 0 else 1, info.optString("tabUrl"))
            ctxs[ctx.id] = ctx
            log("register ${ctx.id} page=$page tab=$tab frame=${ctx.frameId} $claimed")
            ctx.id
        }

        @JavascriptInterface fun unregister(id: Int) = locked {
            if (own(id) != null) remove(id)
        }

        @JavascriptInterface fun send(from: Int, r: String, json: String) = locked {
            val src = own(from) ?: return@locked
            route(src, r, json, ctxs.values.filter { it.page && it.id != from }, "msg")
        }

        @JavascriptInterface fun tabSend(from: Int, r: String, tabId: Int, json: String) = locked {
            val src = own(from) ?: return@locked
            route(src, r, json, if (!trusted) emptyList() else ctxs.values.filter { !it.page && it.tabId == tabId }, "tab$tabId")
        }

        @JavascriptInterface fun run(from: Int, tabId: Int, documentIds: String, code: String): Int = locked {
            if (!trusted || own(from) == null) return@locked 0
            val docs = runCatching { JSONArray(documentIds) }.getOrNull()?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }.orEmpty()
            val tab = ctxs.values.filter { !it.page && it.tabId == tabId }
            if (tab.any { it.frameId != 0 && "doc${it.id}" in docs }) return@locked 0
            val views = tab.filter { it.frameId == 0 && (docs.isEmpty() || "doc${it.id}" in docs) }.map { it.view }.distinct()
            main.post { views.filter { v -> locked { ctxs.values.any { it.view === v } } }.forEach { it.evaluateJavascript(code, null) } }
            views.size
        }

        @JavascriptInterface fun tabs(): String = locked {
            val out = JSONArray()
            if (trusted) ctxs.values.filter { !it.page }.distinctBy { it.tabId }.forEach { out.put(JSONObject().put("id", it.tabId).put("url", it.tabUrl)) }
            out.toString()
        }

        @JavascriptInterface fun reply(r: String, from: Int, has: Boolean, json: String) = locked {
            if (own(from) == null || from !in (requests[r]?.targets ?: return@locked)) return@locked
            if (has) finish(r, true, json) else gone(r, from, json != "none")
        }

        @JavascriptInterface fun connect(from: Int, p: String, name: String) = locked {
            val src = own(from) ?: return@locked
            val targets = if (!trusted) emptyList() else ctxs.values.filter { it.page && it.id != from }
            log("connect $name from=$from to=${targets.map { it.id }}")
            if (targets.isEmpty()) {
                deliver(from, JSONObject().put("t", "pd").put("p", p))
                return@locked
            }
            ports[p] = Port(from, targets.map { it.id }.toMutableSet())
            for (t in targets) deliver(t.id, JSONObject().put("t", "pc").put("p", p).put("name", name).put("s", sender(src)))
        }

        @JavascriptInterface fun portSend(p: String, from: Int, json: String) = locked {
            val port = ports[p] ?: return@locked
            if (own(from) == null || (from != port.connector && from !in port.receivers)) return@locked
            log("port $p from=$from type=${kind(json)}")
            val to = if (from == port.connector) port.receivers.toList() else listOf(port.connector)
            to.forEach { deliver(it, JSONObject().put("t", "pm").put("p", p).put("m", parse(json))) }
        }

        @JavascriptInterface fun portClose(p: String, from: Int) = locked {
            if (own(from) != null) closePort(p, from)
        }

        @JavascriptInterface fun sGet(keys: String): String {
            if (keys == "null" || DICTIONARY_STATE in keys) synchronized(dictLock) { dictionaryState() }
            return locked {
                if (keys == "null") return@locked store.toString()
                val list = JSONArray(keys)
                val out = JSONObject()
                for (i in 0 until list.length()) store.opt(list.getString(i))?.let { out.put(list.getString(i), it) }
                out.toString()
            }
        }

        @JavascriptInterface fun sSet(from: Int, json: String): Boolean {
            if (!trusted || locked { own(from) } == null) return false
            val items = JSONObject(json)
            items.optJSONObject(DICTIONARY_STATE)?.takeUnless { linked() || linked(items.optJSONObject("sharing")) }?.let { incoming ->
                val applied = synchronized(dictLock) {
                    dictionaryState()
                    val current = locked { store.optJSONObject(DICTIONARY_STATE)?.optLong("revision", -1) ?: -1 }
                    if (incoming.optLong("revision", -1) <= current) {
                        log("dictionaryState write refused: revision ${incoming.optLong("revision", -1)} after $current")
                        refuse("dictionary list changed, retry")
                        return false
                    }
                    backend.apply(incoming)
                } ?: run {
                    refuse("dictionary list could not be saved")
                    return false
                }
                items.put(DICTIONARY_STATE, applied)
            }
            return locked {
                val changes = JSONObject()
                for (k in items.keys()) {
                    val old = store.opt(k)
                    val new = items.get(k)
                    if (old?.toString() == new.toString()) continue
                    changes.put(k, JSONObject().put("newValue", new).apply { if (old != null) put("oldValue", old) })
                    store.put(k, new)
                }
                changed(from, changes)
                if (changes.has("options") || changes.has(DICTIONARY_STATE) || changes.has(SettingsNames.SELECTION)) syncSettings()
                true
            }
        }

        @JavascriptInterface fun sReason(): String = locked { reason.also { reason = "" } }

        @JavascriptInterface fun sRemove(from: Int, keys: String): Boolean {
            if (!trusted || locked { own(from) } == null) return false
            val list = JSONArray(keys)
            if ((0 until list.length()).any { list.getString(it) == DICTIONARY_STATE } && !linked() && !synchronized(dictLock) { clearList() }) return false
            return locked {
                val changes = JSONObject()
                for (i in 0 until list.length()) store.remove(list.getString(i))?.let { changes.put(list.getString(i), JSONObject().put("oldValue", it)) }
                changed(from, changes)
                true
            }
        }

        @JavascriptInterface fun sClear(from: Int): Boolean {
            if (!trusted || locked { own(from) } == null) return false
            if (!linked() && !synchronized(dictLock) { clearList() }) return false
            return locked {
                val changes = JSONObject()
                for (k in store.keys().asSequence().toList()) changes.put(k, JSONObject().put("oldValue", store.remove(k)))
                changed(from, changes)
                true
            }
        }

        @JavascriptInterface fun wsOpen(from: Int, url: String): Int = locked {
            if (!trusted || own(from) == null || !(url.startsWith("ws://") || url.startsWith("wss://"))) return@locked -1
            val request = runCatching { okhttp3.Request.Builder().url(url).header("Origin", LINK_ORIGIN).build() }.getOrNull() ?: return@locked -1
            if (!allowedHost(request.url.host)) {
                log("ws refused ${request.url.host}")
                return@locked -1
            }
            val w = ++nextWs
            log("ws $w open ${url.substringBefore('?')}")
            val ws = http.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = locked { wsEvent(w, "open") }
                override fun onMessage(webSocket: WebSocket, text: String) = locked { wsEvent(w, "message", text) }
                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = locked { wsEvent(w, "message", bytes.utf8()) }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    runCatching { webSocket.close(code, null) }.onFailure { webSocket.close(1000, null) }
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = locked { wsEvent(w, "close", reason, code) }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = locked {
                    wsEvent(w, "error")
                    wsEvent(w, "close", "", 1006)
                }
            })
            socks[w] = Sock(from, ws)
            w
        }

        @JavascriptInterface fun httpPost(from: Int, url: String, body: String): Int = locked {
            val target = url.toHttpUrlOrNull()
            if (!trusted || own(from) == null || target == null || target.scheme != "http" || target.host !in setOf("127.0.0.1", "localhost")) return@locked -1
            val h = ++nextPost
            appAnki?.takeIf { target.port == 8765 }?.let { hook ->
                posts[h] = from to {}
                ankiWorker.execute {
                    if (locked { posts.remove(h) } == null) return@execute
                    val reply = runCatching { hook(JSONObject(body)) }.getOrElse { JSONObject().put("result", JSONObject.NULL).put("error", it.message ?: it.toString()) }
                    locked { deliver(from, JSONObject().put("t", "http").put("h", h).put("s", 200).put("d", reply.toString())) }
                }
                return@locked h
            }
            val browse = runCatching { JSONObject(body) }.getOrNull()?.takeIf { target.port == 8765 && it.optString("action") == "guiBrowse" }
            if (browse != null) {
                val query = browse.optJSONObject("params")?.optString("query").orEmpty()
                main.post {
                    val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("anki://x-callback-url/browser?search=" + android.net.Uri.encode(query)))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    runCatching { appContext.startActivity(android.content.Intent(intent).setPackage(KUMA3)) }
                        .recoverCatching { appContext.startActivity(intent) }
                        .onFailure { log("guiBrowse: ${it.message}") }
                }
                deliver(from, JSONObject().put("t", "http").put("h", h).put("s", 200).put("d", JSONObject().put("result", JSONArray()).put("error", JSONObject.NULL).toString()))
                return@locked h
            }
            val request = okhttp3.Request.Builder().url(target).post(body.toRequestBody("application/json".toMediaType())).build()
            val call = local.newCall(request)
            posts[h] = from to { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) = locked { posts.remove(h); deliver(from, JSONObject().put("t", "http").put("h", h).put("s", 0)) }
                override fun onResponse(call: okhttp3.Call, response: Response) {
                    val text = response.use { r -> runCatching { r.body.string() }.getOrNull()?.let { r.code to it } }
                    locked { posts.remove(h); deliver(from, JSONObject().put("t", "http").put("h", h).put("s", text?.first ?: 0).put("d", text?.second ?: "")) }
                }
            })
            h
        }

        @JavascriptInterface fun httpAbort(from: Int, h: Int) = locked {
            if (trusted && own(from) != null && posts[h]?.first == from) posts.remove(h)?.second?.invoke()
        }

        @JavascriptInterface fun wsSend(from: Int, w: Int, text: String) = locked {
            val sock = socks[w]
            if (own(from) != null && sock?.ctx == from) sock.ws.send(text)
        }

        @JavascriptInterface fun wsClose(from: Int, w: Int, code: Int, reason: String) = locked {
            val sock = socks[w]
            if (own(from) != null && sock?.ctx == from) sock.ws.close(if (code == 1000 || code in 3000..4999) code else 1000, reason.take(100))
        }

        @JavascriptInterface fun popupShown() {
            if (tab == POPUP_TAB) main.post { onPopupShown() }
        }

        @JavascriptInterface fun popupTap(x: Double, y: Double) {
            if (tab == POPUP_TAB) main.post { onPopupTap(x, y) }
        }

        @JavascriptInterface fun popupHidden() {
            if (tab == POPUP_TAB) main.post { onPopupHidden() }
        }

        @JavascriptInterface fun popupGone() {
            if (tab == POPUP_TAB) main.post { onPopupGone() }
        }

        @JavascriptInterface fun openUrl(url: String) {
            if (!trusted) return
            log("openUrl $url")
            main.post { open(url) }
        }

        @JavascriptInterface fun download(json: String): Int {
            if (trusted) log("download ignored ${json.take(120)}")
            return 0
        }

        private fun withoutId3(bytes: ByteArray): ByteArray {
            if (bytes.size < 10 || bytes[0] != 'I'.code.toByte() || bytes[1] != 'D'.code.toByte() || bytes[2] != '3'.code.toByte()) return bytes
            val size = (6..9).fold(0) { n, i -> (n shl 7) or (bytes[i].toInt() and 0x7f) } + 10 + (if (bytes[5].toInt() and 0x10 != 0) 10 else 0)
            return if (size < bytes.size) bytes.copyOfRange(size, bytes.size) else bytes
        }

        private fun sceneBytes(hook: (() -> ByteArray?)?, png: Boolean): String {
            if (hook == null) return ""
            var bytes = runCatching { hook() }.onFailure { log("scene hook: ${it.message}") }.getOrNull() ?: return ""
            if (png) bytes = java.io.ByteArrayOutputStream().also { out ->
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out) ?: return ""
            }.toByteArray()
            return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        }

        @JavascriptInterface fun scene(from: Int, audio: Boolean, png: Boolean): Int = locked {
            if (!trusted || own(from) == null) return@locked -1
            val k = ++nextScene
            sceneWorker.execute {
                val data = if (audio) sceneBytes(this@Hub.sceneAudio?.let { hook -> { hook()?.let(::withoutId3) } }, false)
                    else sceneBytes(this@Hub.scenePicture, png)
                locked { deliver(from, JSONObject().put("t", "scene").put("k", k).put("d", data)) }
            }
            k
        }
        @JavascriptInterface fun scenePicture(from: Int, png: Boolean) =
            if (!trusted || locked { own(from) } == null) "" else sceneBytes(this@Hub.scenePicture, png)
        @JavascriptInterface fun sceneAudio(from: Int) =
            if (!trusted || locked { own(from) } == null) "" else sceneBytes(this@Hub.sceneAudio?.let { hook -> { hook()?.let(::withoutId3) } }, false)
        @JavascriptInterface fun hasScenePicture() = trusted && this@Hub.scenePicture != null
        @JavascriptInterface fun hasSceneAudio() = trusted && this@Hub.sceneAudio != null
        @JavascriptInterface fun canRemoveNote() = trusted && this@Hub.removeNotes != null
        @JavascriptInterface fun removeNotes(ids: String): Boolean {
            val remove = this@Hub.removeNotes?.takeIf { trusted } ?: return false
            return runCatching { remove(JSONArray(ids).let { a -> List(a.length()) { a.getLong(it) } }) }.onFailure { log("removeNotes: ${it.message}") }.getOrDefault(false)
        }
    }
}
