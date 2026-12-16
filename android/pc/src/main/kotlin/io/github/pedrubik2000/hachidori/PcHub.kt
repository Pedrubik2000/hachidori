package io.github.pedrubik2000.hachidori

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal const val SETTINGS_TAB = 2
internal const val POPUP_TAB = 3
internal const val BACKGROUND_TAB = -1
internal const val HD_HOST = "hachidori.appassets.androidplatform.net"
internal const val HD_BASE = "https://$HD_HOST/"
internal const val CONTENT_HOST = "appassets.androidplatform.net"
private const val NO_RECEIVER = "Could not establish connection. Receiving end does not exist."
private const val HOLD_MS = 120_000L

interface PcPage {
    fun eval(js: String)
}

internal class PcHub(private val dataDir: File, extensionDir: File, internal val backend: PcBackend, internal val open: (String) -> Unit, private val logger: (String) -> Unit, private val by: String = "pc") {
    internal class Ctx(val id: Int, val view: PcPage, val tabId: Int, val page: Boolean, val url: String, val frameId: Int, val tabUrl: String)
    private class Request(val sender: Int, val targets: MutableSet<Int>, var listeners: Boolean = false)
    private class Port(val connector: Int, val receivers: MutableSet<Int>)
    private class Mail(val to: Int, val json: String)

    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "hachidori-hub").apply { isDaemon = true } }
    private var pendingSave: ScheduledFuture<*>? = null
    internal val ctxs = HashMap<Int, Ctx>()
    private val requests = HashMap<String, Request>()
    private val ports = HashMap<String, Port>()
    private val inbox = ConcurrentHashMap<Int, Mail>()
    private val file = AtomicFile(File(dataDir, "hachidori-storage.json"))
    internal val store = runCatching { JSONObject(String(file.readFully())) }.getOrDefault(JSONObject())
    internal val manifest = File(extensionDir, "manifest.json").readText()
    internal val net = PcNet(this)
    private var nextCtx = 0
    private var nextKey = 0
    private val settingsWorker = Executors.newSingleThreadExecutor { Thread(it, "hachidori-settings").apply { isDaemon = true } }
    private val seenSettings = AtomicFile(File(dataDir, "hachidori-settings-seen.json"))
    internal val dictLock = Any()
    private var reason = ""
    private var up = false
    private val held = ArrayList<() -> Unit>()
    @Volatile var appAnki: ((JSONObject) -> JSONObject)? = null
    @Volatile var ankiSeen: ((String, String) -> Unit)? = null
    @Volatile var removeNotes: ((List<Long>) -> Boolean)? = null
    @Volatile var wordAudio: String? = null
    @Volatile var onPopupHidden: () -> Unit = {}
    @Volatile var onPopupShown: () -> Unit = {}
    @Volatile var onPopupGone: () -> Unit = {}
    @Volatile var onPopupEscape: () -> Unit = {}
    @Volatile var onPopupTap: (Double, Double) -> Unit = { _, _ -> }
    @Volatile var onPopupBounds: (Double, Double, Double, Double) -> Unit = { _, _, _, _ -> }
    @Volatile var scenePicture: (() -> ByteArray?)? = null
    @Volatile var sceneAudio: (() -> ByteArray?)? = null
    internal val sceneWorker = Executors.newSingleThreadExecutor { Thread(it, "hachidori-scene").apply { isDaemon = true } }
    internal var nextScene = 0

    init { dataDir.mkdirs() }

    internal fun <T> locked(f: () -> T): T = synchronized(this, f)

    internal fun post(r: () -> Unit) { runCatching { timer.execute { runCatching(r).onFailure { log("task: $it") } } } }

    internal fun log(line: String) = logger(line)

    internal fun parse(s: String): Any = org.json.JSONTokener(s).nextValue()

    private fun kind(json: String) = Regex("\"(?:type|t)\":\"([^\"]*)\"").find(json.take(400))?.groupValues?.get(1) ?: "?"

    internal fun deliver(to: Int, message: JSONObject) {
        val ctx = ctxs[to] ?: return
        val key = ++nextKey
        inbox[key] = Mail(to, message.toString())
        post { if (ctxs[to] != null) ctx.view.eval("window.__hdIn&&__hdIn($to,$key)") }
    }

    internal fun whenUp(from: Ctx, run: () -> Unit) {
        if (up || from.tabId == BACKGROUND_TAB) return run()
        log("held from=${from.id} until the background is up")
        held += run
        timer.schedule({ locked { if (held.remove(run)) run() } }, HOLD_MS, TimeUnit.MILLISECONDS)
    }

    fun backgroundUp() = locked {
        up = true
        val waiting = held.toList()
        held.clear()
        waiting.forEach { runCatching(it).onFailure { e -> log("held: $e") } }
    }

    internal fun requestTargets(r: String): Set<Int>? = requests[r]?.targets

    internal fun take(key: Int, view: PcPage): String {
        val mail = inbox[key]
        return if (mail == null || ctxs[mail.to]?.view !== view) "{}" else inbox.remove(key)!!.json
    }

    private fun sender(ctx: Ctx) = JSONObject().put("url", ctx.url).put("frameId", ctx.frameId).put("documentId", "doc${ctx.id}").apply {
        if (!ctx.page) put("tab", JSONObject().put("id", ctx.tabId).put("windowId", 1).put("url", ctx.tabUrl))
    }

    internal fun finish(r: String, has: Boolean, value: String?, err: String? = null) {
        val request = requests.remove(r) ?: return
        val reply = JSONObject().put("t", "rep").put("r", r).put("has", has)
        if (value != null) reply.put("v", parse(value))
        if (err != null) reply.put("err", err)
        deliver(request.sender, reply)
    }

    internal fun gone(r: String, id: Int, listened: Boolean) {
        val request = requests[r] ?: return
        request.targets.remove(id)
        if (listened) request.listeners = true
        if (request.targets.isEmpty()) finish(r, false, null, if (request.listeners) null else NO_RECEIVER)
    }

    internal fun route(from: Ctx, r: String, json: String, targets: List<Ctx>, label: String) {
        log("route $label from=${from.id} to=${targets.map { it.id }} type=${kind(json)}")
        requests[r] = Request(from.id, targets.map { it.id }.toMutableSet())
        if (targets.isEmpty()) finish(r, false, null, NO_RECEIVER)
        val message = parse(json)
        for (t in targets) deliver(t.id, JSONObject().put("t", "msg").put("r", r).put("m", message).put("s", sender(from)))
    }

    internal fun connect(from: Ctx, p: String, name: String, targets: List<Ctx>) {
        log("connect $name from=${from.id} to=${targets.map { it.id }}")
        if (targets.isEmpty()) return deliver(from.id, JSONObject().put("t", "pd").put("p", p))
        ports[p] = Port(from.id, targets.map { it.id }.toMutableSet())
        for (t in targets) deliver(t.id, JSONObject().put("t", "pc").put("p", p).put("name", name).put("s", sender(from)))
    }

    internal fun portSend(p: String, from: Int, json: String) {
        val port = ports[p] ?: return
        if (ctxs[from] == null || (from != port.connector && from !in port.receivers)) return
        val to = if (from == port.connector) port.receivers.toList() else listOf(port.connector)
        to.forEach { deliver(it, JSONObject().put("t", "pm").put("p", p).put("m", parse(json))) }
    }

    internal fun closePort(p: String, from: Int) {
        val port = ports[p] ?: return
        if (from == port.connector) {
            ports.remove(p)
            port.receivers.forEach { deliver(it, JSONObject().put("t", "pd").put("p", p)) }
        } else if (port.receivers.remove(from) && port.receivers.isEmpty()) {
            ports.remove(p)
            deliver(port.connector, JSONObject().put("t", "pd").put("p", p))
        }
    }

    internal fun register(view: PcPage, tab: Int, trusted: Boolean, json: String): Int {
        val info = runCatching { JSONObject(json) }.getOrNull() ?: return -1
        val claimed = info.optString("url")
        val page = trusted && claimed.startsWith(HD_BASE)
        if (trusted && !page) return -1
        val ctx = Ctx(++nextCtx, view, tab, page, claimed, if (info.optInt("frameId") == 0) 0 else 1, info.optString("tabUrl"))
        ctxs[ctx.id] = ctx
        log("register ${ctx.id} page=$page tab=$tab frame=${ctx.frameId} $claimed")
        return ctx.id
    }

    internal fun remove(id: Int) {
        ctxs.remove(id)
        log("unregister $id")
        inbox.values.removeIf { it.to == id }
        requests.keys.toList().forEach { gone(it, id, false) }
        net.drop(id)
        ports.filterValues { id == it.connector || id in it.receivers }.keys.forEach { closePort(it, id) }
    }

    fun dropView(view: PcPage) = locked { ctxs.values.filter { it.view === view }.map { it.id }.forEach(::remove) }

    fun closeAll() = locked { net.closeAll() }

    internal fun refuse(why: String) = locked { reason = why }

    internal fun reason(): String = locked { reason.also { reason = "" } }

    internal fun linked(sharing: JSONObject? = locked { store.optJSONObject("sharing") }): Boolean = sharing?.optJSONObject("client")?.optString("address").orEmpty().isNotEmpty()

    internal fun clearList(): Boolean = backend.clearVisible().also { if (!it) refuse("dictionary list could not be saved") }

    internal fun dictionaryState(fromApp: Boolean = false) {
        if (linked()) return
        val old = locked { store.optJSONObject(DICTIONARY_STATE) }
        val next = backend.state(old)
        if (next?.toString() == old?.toString()) return
        locked {
            if (next == null) store.remove(DICTIONARY_STATE) else store.put(DICTIONARY_STATE, next)
            changed(-1, JSONObject().put(DICTIONARY_STATE, JSONObject().apply { if (next != null) put("newValue", next); if (old != null) put("oldValue", old) })
                .apply { if (fromApp) put("hdHostDictionaries", JSONObject().put("newValue", true)) })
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

    fun flush() {
        pendingSave?.cancel(false)
        locked { write() }
    }

    internal fun changed(from: Int, changes: JSONObject) {
        if (changes.length() == 0) return
        log("storage change from=$from keys=${changes.keys().asSequence().toList()}")
        ctxs.keys.forEach { deliver(it, JSONObject().put("t", "sc").put("c", changes)) }
        pendingSave?.cancel(false)
        pendingSave = timer.schedule({ runCatching { locked { write() } } }, 500, TimeUnit.MILLISECONDS)
    }

    fun dictionariesChanged() {
        synchronized(dictLock) { dictionaryState(fromApp = true) }
        syncSettings()
    }

    fun syncSettings() = settingsWorker.execute { runCatching { PcSettingsSync(this, seenSettings, dataDir, by).run() }.onFailure { log("settings sync: $it") } }

    internal fun ankiDeck(): String? = locked { store.optJSONObject("options")?.optJSONObject("anki")?.optString("deck") }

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

    fun bridge(view: PcPage, tab: Int, trusted: Boolean) = PcBridge(this, view, tab, trusted)

    fun shutdown() {
        flush()
        closeAll()
        timer.shutdownNow()
        settingsWorker.shutdownNow()
        sceneWorker.shutdownNow()
    }
}
