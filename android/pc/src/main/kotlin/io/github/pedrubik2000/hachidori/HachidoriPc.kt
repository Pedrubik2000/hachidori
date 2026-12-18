package io.github.pedrubik2000.hachidori

import org.cef.CefApp
import org.cef.browser.CefBrowser
import org.json.JSONArray
import org.json.JSONObject
import java.awt.Component
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

private const val POPUP_URL = "https://$CONTENT_HOST/android/popup.html"
private const val BACKGROUND_URL = HD_BASE + "background.html"
private const val CHAR_BOX = 24
private const val WHEEL_PX = 100.0
private const val LOAD_TRIES = 5
private const val RETRY_MS = 1000
private const val WATCH_MS = 30_000
private const val ANSWER_MS = 3000

class HachidoriPc {
    private var app: CefApp? = null
    private var pump: javax.swing.Timer? = null
    private var hub: PcHub? = null
    private var engine: PcEngineHost? = null
    private var launch: (() -> Unit)? = null
    private val pool = Executors.newCachedThreadPool { Thread(it, "hachidori-bridge").apply { isDaemon = true } }
    private val results = ConcurrentHashMap<String, CopyOnWriteArrayList<String>>()
    private val bg = PcCefPage()
    private val popup = PcCefPage()
    private val settingsPage = PcCefPage()
    @Volatile private var settingsClient: org.cef.CefClient? = null
    @Volatile private var backgroundReady = false
    @Volatile private var backgroundTries = 0
    @Volatile private var popupTries = 0
    private var popupPending = false
    @Volatile private var popupLoaded = false
    @Volatile private var visible = false
    @Volatile private var schemeDark: Boolean? = null
    private var pendingShow: JSONObject? = null
    private var makePopup: (() -> Unit)? = null
    @Volatile private var answers = 0
    private var reloads = 0
    private var flag: File? = null
    private val hook = Thread({ dispose(direct = true) }, "hachidori-shutdown")

    var onPopupShown: (() -> Unit)? = null
    var onPopupHidden: (() -> Unit)? = null
    var onTapOutside: ((x: Double, y: Double) -> Unit)? = null
    var onPopupBounds: ((java.awt.Rectangle) -> Unit)? = null
    var onPopupFrame: ((ByteArray, java.awt.Rectangle) -> Unit)? = null
    var onPopupCursor: ((Int) -> Unit)? = null
    @Volatile private var bounds = java.awt.Rectangle()
    private var holder: java.awt.Panel? = null
    private var viewport = java.awt.Dimension(1000, 700)
    var appAnki: ((JSONObject) -> JSONObject)? = null
        set(value) { field = value; hub?.appAnki = value }
    var ankiSeen: ((request: String, reply: String) -> Unit)? = null
        set(value) { field = value; hub?.ankiSeen = value }
    var removeNotes: ((List<Long>) -> Boolean)? = null
        set(value) { field = value; hub?.removeNotes = value }
    var wordAudio: String? = null
        set(value) { field = value; hub?.wordAudio = value; hub?.syncSettings() }
    var scenePicture: (() -> ByteArray?)? = null
        set(value) { field = value; hub?.scenePicture = value }
    var sceneAudio: (() -> ByteArray?)? = null
        set(value) { field = value; hub?.sceneAudio = value }

    var log: (String) -> Unit = {}

    var enabled: Boolean
        get() = flag?.isFile == true
        set(value) {
            val f = flag ?: return
            if (value) { f.parentFile.mkdirs(); f.writeText("1"); if (app == null) launch?.invoke() } else f.delete()
            if (!value) hidePopup()
        }

    val isShowing: Boolean get() = visible

    fun start(dataDir: File, extensionDir: File, store: PcBackend, jcefDir: File = File(dataDir, "jcef-bundle"), osrPopup: Boolean = true, enable: Boolean? = null, app: String = "pc", imagePopup: Boolean = false) {
        flag = File(dataDir, "hachidori-enabled")
        if (enable == true) { dataDir.mkdirs(); flag!!.writeText("1") }
        launch = { launchNow(dataDir, extensionDir, store, jcefDir, osrPopup, "pc:" + (System.getenv("COMPUTERNAME") ?: "pc") + ":" + app, imagePopup) }
        if (enabled) launch!!.invoke()
    }

    private fun launchNow(dataDir: File, extensionDir: File, store: PcBackend, jcefDir: File, osrPopup: Boolean, by: String, imagePopup: Boolean) {
        val h = PcHub(dataDir, extensionDir, store, ::openUrl, { log(it) }, by)
        hub = h
        engine = PcEngineHost(store) { log(it) }
        h.appAnki = appAnki
        h.ankiSeen = ankiSeen
        h.removeNotes = removeNotes
        h.wordAudio = wordAudio
        h.scenePicture = scenePicture
        h.sceneAudio = sceneAudio
        h.onPopupHidden = ::hideOverlay
        h.onPopupShown = { answers += 1; setVisible(true) }
        h.onPopupGone = { answers += 1; setVisible(false) }
        h.onPopupEscape = { hidePopup() }
        h.onPopupTap = { x, y -> onTapOutside?.invoke(x, y) ?: hidePopup() }
        h.onPopupBounds = { x, y, w, ht ->
            val r = java.awt.Rectangle(x.toInt(), y.toInt(), Math.ceil(w).toInt(), Math.ceil(ht).toInt())
            answers += 1
            bounds = r
            org.cef.browser.CefImages.invalidate(popup.browser)
            if (holder != null) SwingUtilities.invokeLater {
                val c = popup.browser?.uiComponent ?: return@invokeLater
                val s = c.graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0
                c.setLocation(-(r.x / s).toInt(), -(r.y / s).toInt())
            }
            onPopupBounds?.invoke(r)
        }
        val cef = PcCef.app(jcefDir, File(dataDir, "cef-cache"), listOf("--disable-gpu", "--autoplay-policy=no-user-gesture-required"))
        app = cef
        pump?.stop()
        pump = PcPump.start()
        val bgServer = PcServer(extensionDir, h.bridge(bg, BACKGROUND_TAB, true), engine, ::result, log)
        val popupServer = PcServer(extensionDir, h.bridge(popup, POPUP_TAB, false), null, ::result, log)
        val bgClient = PcCef.client(cef, pool, bgServer, log, ::openUrl, { if (it.startsWith(BACKGROUND_URL)) retryBackground("did not load") }, { SwingUtilities.invokeLater(::backgroundDied) }) { _, url -> if (url == BACKGROUND_URL) backgroundLoaded() }
        val popupClient = PcCef.client(cef, pool, popupServer, log, ::openUrl, { if (it.startsWith(POPUP_URL)) retryPopup() }, { SwingUtilities.invokeLater(::popupDied) }) { _, url -> if (url == POPUP_URL) popupLoadedNow() }
        settingsClient = PcCef.client(cef, pool, PcServer(extensionDir, h.bridge(settingsPage, SETTINGS_TAB, true), engine, ::result, log), log, ::openUrl) { _, _ -> }
        makePopup = {
            popup.browser = if (imagePopup) org.cef.browser.CefImages.create(popupClient, "about:blank", true, ::frame).also { b ->
                b.createImmediately()
                org.cef.browser.CefImages.cursor(b) { onPopupCursor?.invoke(it) }
                org.cef.browser.CefImages.resize(b, viewport.width, viewport.height)
            } else popupClient.createBrowser("about:blank", osrPopup, osrPopup).also { it.createImmediately() }
            if (!osrPopup && !imagePopup) holder = java.awt.Panel(null).apply {
                add(popup.browser!!.uiComponent.apply { setBounds(0, 0, viewport.width, viewport.height) })
            }
        }
        val create: () -> Unit = {
            bg.browser = bgClient.createBrowser(BACKGROUND_URL, true, false).also { it.createImmediately() }
            makePopup?.invoke()
        }
        if (SwingUtilities.isEventDispatchThread()) create() else SwingUtilities.invokeAndWait(create)
        later(WATCH_MS, ::watchBackground)
        Runtime.getRuntime().addShutdownHook(hook)
        if (osrPopup) resizePopup(viewport.width, viewport.height)
        loadPopupPage()
        h.syncSettings()
    }

    private fun later(ms: Int, run: () -> Unit) = javax.swing.Timer(ms) { run() }.apply { isRepeats = false; start() }

    private fun watchBackground() {
        if (backgroundReady || app == null) return
        retryBackground("still not loaded")
        if (backgroundTries < LOAD_TRIES) later(WATCH_MS, ::watchBackground)
    }

    private fun retryBackground(why: String) {
        if (backgroundReady || app == null || backgroundTries >= LOAD_TRIES) return
        backgroundTries += 1
        log("background $why, loading it again ($backgroundTries)")
        later(RETRY_MS) { if (!backgroundReady && app != null) bg.browser?.loadURL(BACKGROUND_URL) }
    }

    private fun retryPopup() {
        if (popupLoaded || app == null || popupTries >= LOAD_TRIES) return
        popupTries += 1
        log("popup did not load, loading it again ($popupTries)")
        later(RETRY_MS) { if (!popupLoaded && app != null) popup.browser?.loadURL(POPUP_URL) }
    }

    private fun backgroundDied() {
        if (app == null) return
        log("background page process ended: loading it again")
        backgroundReady = false
        backgroundTries = 0
        later(RETRY_MS) { if (app != null) bg.browser?.loadURL(BACKGROUND_URL) }
        later(WATCH_MS, ::watchBackground)
    }

    private fun backgroundLoaded() {
        backgroundReady = true
        hub?.backgroundUp()
        if (popupPending) popup.browser?.loadURL(POPUP_URL)
        popupPending = false
    }

    private fun popupLoadedNow() {
        val manifest = JSONObject(checkNotNull(hub).manifest)
        val entry = manifest.getJSONArray("content_scripts").getJSONObject(0)
        popup.eval(
            "(()=>{if(window.__hdInjected)return;window.__hdInjected=1;for(const f of ${entry.getJSONArray("css")}){const l=document.createElement('link');l.rel='stylesheet';l.href='$HD_BASE'+f;document.head.appendChild(l)}" +
                "for(const f of ${entry.getJSONArray("js")}){const s=document.createElement('script');s.src='$HD_BASE'+f;s.async=false;document.head.appendChild(s)}})()",
        )
        popupLoaded = true
        pendingShow?.let { send(it) }
        pendingShow = null
    }

    private fun frame(buffer: java.nio.ByteBuffer, width: Int, height: Int) {
        val sink = onPopupFrame ?: return
        cropBgra(buffer, width, height, bounds)?.let { (bytes, r) -> sink(bytes, r) }
    }

    fun popupMouse(e: java.awt.event.MouseEvent) = org.cef.browser.CefImages.mouse(popup.browser, e)
    fun popupWheel(e: java.awt.event.MouseWheelEvent) {
        val client = popup.browser?.takeIf { org.cef.browser.CefImages.owns(it) }?.devToolsClient ?: return
        val delta = e.preciseWheelRotation * WHEEL_PX
        val sideways = e.modifiersEx and java.awt.event.InputEvent.SHIFT_DOWN_MASK != 0
        val params = JSONObject().put("type", "mouseWheel").put("x", e.x).put("y", e.y)
            .put("deltaX", if (sideways) delta else 0.0).put("deltaY", if (sideways) 0.0 else delta)
        client.executeDevToolsMethod("Input.dispatchMouseEvent", params.toString()).whenComplete { _, err -> if (err != null) log("popup wheel: $err") }
    }
    fun popupKey(e: java.awt.event.KeyEvent) = org.cef.browser.CefImages.key(popup.browser, e)
    fun popupForward(e: java.awt.event.InputEvent, x: Int, y: Int) {
        val src = popupEventSource() ?: return
        when (e) {
            is java.awt.event.MouseWheelEvent -> popupWheel(java.awt.event.MouseWheelEvent(src, e.id, e.`when`, e.modifiersEx, x, y, 0, 0, e.clickCount, false, e.scrollType, e.scrollAmount, e.wheelRotation, e.preciseWheelRotation))
            is java.awt.event.MouseEvent -> popupMouse(java.awt.event.MouseEvent(src, e.id, e.`when`, e.modifiersEx, x, y, e.clickCount, false, e.button))
            is java.awt.event.KeyEvent -> popupKey(e)
        }
    }
    fun popupEventSource(): Component? = popup.browser?.takeIf { org.cef.browser.CefImages.owns(it) }?.uiComponent

    fun resizePopup(width: Int, height: Int) {
        val browser = popup.browser ?: return
        if (org.cef.browser.CefImages.owns(browser)) return org.cef.browser.CefImages.resize(browser, width, height)
        val osr = Class.forName("org.cef.browser.CefBrowserOsr")
        if (!osr.isInstance(browser)) return
        osr.getDeclaredField("browser_rect_").apply { isAccessible = true }.set(browser, java.awt.Rectangle(0, 0, width, height))
        Class.forName("org.cef.browser.CefBrowser_N").getDeclaredMethod("wasResized", Int::class.java, Int::class.java)
            .apply { isAccessible = true }.invoke(browser, width, height)
    }

    fun loadPopupPage() {
        if (backgroundReady) popup.browser?.loadURL(POPUP_URL) else popupPending = true
    }

    private fun openUrl(url: String) {
        if (url.startsWith("http://") || url.startsWith("https://")) runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI(url)) }
    }

    fun popupComponent(): Component? = holder ?: popup.browser?.takeIf { !org.cef.browser.CefImages.owns(it) }?.uiComponent

    fun settingsComponent(): Component? {
        settingsPage.browser?.let { return it.uiComponent }
        val client = settingsClient ?: return null
        val create = { if (settingsPage.browser == null) settingsPage.browser = client.createBrowser(HD_BASE + "settings.html", false, false).also { it.createImmediately() } }
        if (SwingUtilities.isEventDispatchThread()) create() else SwingUtilities.invokeAndWait(create)
        return settingsPage.browser?.uiComponent
    }

    fun closeSettings() {
        val b = settingsPage.browser ?: return
        settingsPage.browser = null
        b.close(true)
        hub?.dropView(settingsPage)
    }

    fun setViewport(width: Int, height: Int) {
        viewport = java.awt.Dimension(width, height)
        if (holder == null) resizePopup(width, height)
        else SwingUtilities.invokeLater { popup.browser?.uiComponent?.setSize(width, height) }
    }

    private fun setVisible(on: Boolean) {
        val was = visible
        visible = on
        if (!on) bounds = java.awt.Rectangle()
        popupComponent()?.let { c -> SwingUtilities.invokeLater { c.isVisible = on } }
        if (on && !was) onPopupShown?.invoke()
        if (!on && was) onPopupHidden?.invoke()
    }

    fun showPopup(sentence: String, offset: Int, x: Int, y: Int, dark: Boolean): Boolean {
        val why = when {
            !enabled -> "Hachidori is off"
            app == null -> "Hachidori has not started"
            sentence.isEmpty() -> "the line is empty"
            offset !in sentence.indices -> "offset $offset is outside the line (${sentence.length})"
            else -> null
        }
        if (why != null) { log("popup not shown: $why"); return false }
        if (popup.browser == null) {
            log("popup not shown yet: no popup page, making a new one")
            remakePopup()
            if (popup.browser == null) { log("popup not shown: the popup page could not be made"); return false }
        }
        val request = JSONObject().put("sentence", sentence).put("offset", offset).put("dark", dark).put("square", holder != null)
            .put("rect", JSONObject().put("left", x).put("top", y).put("width", CHAR_BOX).put("height", CHAR_BOX))
        if (popupLoaded) send(request) else { log("popup page not loaded yet: shown when it loads"); pendingShow = request.also { loadPopupPage() } }
        return true
    }

    private fun remakePopup() {
        val make = makePopup ?: return
        runCatching {
            if (SwingUtilities.isEventDispatchThread()) make() else SwingUtilities.invokeAndWait(make)
            if (holder == null) resizePopup(viewport.width, viewport.height)
        }.onFailure { log("popup page: $it") }
        popupLoaded = false
        schemeDark = null
        loadPopupPage()
    }

    private fun popupDied() {
        log("popup page process ended: loading it again")
        setVisible(false)
        reloadPopup()
    }

    private fun reloadPopup() {
        popupLoaded = false
        schemeDark = null
        if (popup.browser == null) remakePopup() else loadPopupPage()
    }

    private fun watchAnswer(request: JSONObject, before: Int) = later(ANSWER_MS) {
        if (answers != before) { reloads = 0; return@later }
        if (!visible || !popupLoaded || pendingShow != null) return@later
        if (reloads >= LOAD_TRIES) return@later log("popup page did not answer in ${ANSWER_MS / 1000} s, gave up after $reloads reloads")
        reloads += 1
        log("popup page did not answer in ${ANSWER_MS / 1000} s, loading it again ($reloads)")
        pendingShow = request
        reloadPopup()
    }

    private fun send(request: JSONObject) {
        watchAnswer(request, answers)
        setVisible(true)
        val show = { popup.eval("if(window.hdShowPopup)hdShowPopup($request);else HachidoriNative.popupGone()") }
        val dark = request.getBoolean("dark")
        val client = popup.browser?.devToolsClient
        if (dark == schemeDark || client == null) return show()
        schemeDark = dark
        val features = JSONObject().put("features", JSONArray().put(JSONObject().put("name", "prefers-color-scheme").put("value", if (dark) "dark" else "light")))
        client.executeDevToolsMethod("Emulation.setEmulatedMedia", features.toString()).whenComplete { _, e ->
            if (e != null) { schemeDark = null; log("color scheme: $e") }
            show()
        }
    }

    fun hidePopup() {
        pendingShow = null
        hideOverlay()
    }

    private fun hideOverlay() {
        if (!visible) return
        setVisible(false)
        popup.eval("window.hdHidePopup&&hdHidePopup()")
    }

    private fun result(token: String, body: String) {
        results[token.substringBefore('/')]?.add(body)
    }

    fun evaluateInPopupFrames(expression: String, timeoutMs: Long = 5000): List<String> {
        val browser: CefBrowser = popup.browser ?: return emptyList()
        val token = UUID.randomUUID().toString()
        val out = CopyOnWriteArrayList<String>().also { results[token] = it }
        val script = "(async()=>{let v;try{v=String(await ($expression))}catch(e){v='ERR '+e}" +
            "const x=new XMLHttpRequest();x.open('POST','/__hd/R/$token',false);x.send(location.href+'\\n'+v)})()"
        val ids = browser.frameIdentifiers.toList()
        log("eval frames=${ids.map { browser.getFrameByIdentifier(it)?.url }}")
        ids.forEach { browser.getFrameByIdentifier(it)?.executeJavaScript(script, HD_BASE, 0) }
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (out.size < ids.size && System.nanoTime() < end) Thread.sleep(50)
        results.remove(token)
        return out.toList()
    }

    fun flush() { hub?.flush() }

    fun dictionariesChanged() { hub?.dictionariesChanged() }

    fun syncSettings() { hub?.syncSettings() }

    fun presetAnki(deck: String, model: String, fields: Map<String, String>, tags: List<String> = listOf("hachidori"), refresh: Boolean = false): Boolean = hub?.presetAnki(ankiTemplate(deck, model, fields, tags), refresh) ?: false

    fun ankiDeck(): String? = hub?.ankiDeck()

    fun dispose() = dispose(direct = false)

    private fun dispose(direct: Boolean) {
        val cef = synchronized(this) { app.also { app = null } } ?: return
        runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        hidePopup()
        hub?.shutdown()
        engine?.closeAll()
        val close: () -> Unit = {
            settingsClient = null
            settingsPage.browser?.close(true)
            popup.browser?.close(true)
            bg.browser?.close(true)
            cef.dispose()
            pump?.stop()
        }
        if (direct || SwingUtilities.isEventDispatchThread()) close() else {
            SwingUtilities.invokeLater(close)
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (!PcCef.terminated && System.nanoTime() < end) Thread.sleep(100)
        }
        pool.shutdownNow()
    }
}

internal fun cropBgra(buffer: java.nio.ByteBuffer, width: Int, height: Int, want: java.awt.Rectangle): Pair<ByteArray, java.awt.Rectangle>? {
    val r = want.intersection(java.awt.Rectangle(0, 0, width, height))
    if (r.isEmpty) return null
    val out = ByteArray(r.width * r.height * 4)
    val src = buffer.duplicate()
    for (y in 0 until r.height) {
        src.position(((r.y + y) * width + r.x) * 4)
        src.get(out, y * r.width * 4, r.width * 4)
    }
    return out to r
}
