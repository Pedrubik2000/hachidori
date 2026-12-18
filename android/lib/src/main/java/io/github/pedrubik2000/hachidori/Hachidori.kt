package io.github.pedrubik2000.hachidori

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.MutableContextWrapper
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream

private const val CONTENT_HOST = "appassets.androidplatform.net"
private const val TRIM_DELAY_MS = 2000L
private const val TRIM_GAP_MS = 60_000L
private const val RELOAD_GAP_MS = 30_000L

enum class AnkiTarget { APP, ANKICONNECT }

class Hachidori private constructor(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("hachidori", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private var hub: Hub? = null
    private var engine: EngineHost? = null
    private var extensionDir: File? = null
    private var background: WebView? = null
    private var backgroundReady = false
    private var backgroundContext: MutableContextWrapper? = null
    private var popup: WebView? = null
    private var popupPending = false
    private var popupLoaded = false
    private var pendingShow: JSONObject? = null
    private var owner: Activity? = null
    private var lastTrim = 0L

    val extensions = ExtensionInstaller(app).also { it.cleanup() }
    var backend: DictionaryBackend? = null
    var onPopupShown: (() -> Unit)? = null
    var onPopupHidden: (() -> Unit)? = null
    var onTapOutside: ((x: Float, y: Float) -> Unit)? = null

    var appAnki: ((JSONObject) -> JSONObject)? = null
        set(value) { field = value; routeAnki() }

    var wordAudio: String? = null
        set(value) { field = value; hub?.wordAudio = value; hub?.syncSettings() }

    var scenePicture: (() -> ByteArray?)? = null
        set(value) { field = value; hub?.scenePicture = value }

    var sceneAudio: (() -> ByteArray?)? = null
        set(value) { field = value; hub?.sceneAudio = value }

    var removeNotes: ((List<Long>) -> Boolean)? = null
        set(value) { field = value; hub?.removeNotes = value }

    var ankiTarget: AnkiTarget
        get() = if (prefs.getString("ankiTarget", null) == "app") AnkiTarget.APP else AnkiTarget.ANKICONNECT
        set(value) { prefs.edit().putString("ankiTarget", if (value == AnkiTarget.APP) "app" else "ankiconnect").apply(); routeAnki(); if (appAnkiTemplateStaysHere) hub?.syncSettings() }

    var appAnkiTemplateStaysHere = false
        set(value) { field = value; routeAnki() }

    private fun routeAnki() { hub?.let { it.appAnki = appAnki.takeIf { ankiTarget == AnkiTarget.APP }; it.ownAnkiTemplate = appAnkiTemplateStaysHere && ankiTarget == AnkiTarget.APP } }

    fun presetAnki(deck: String, model: String, fields: Map<String, String>, tags: List<String> = listOf("hachidori"), refresh: Boolean = false): Boolean {
        val h = hub() ?: return false
        return h.presetAnki(ankiTemplate(deck, model, fields, tags), refresh)
    }

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) = prefs.edit().putBoolean("enabled", value).apply()

    val isShowing: Boolean get() = popup?.visibility == View.VISIBLE

    private val trim = Runnable {
        lastTrim = System.currentTimeMillis()
        (app as Application).onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
    }

    internal fun scheduleTrim() {
        main.removeCallbacks(trim)
        main.postDelayed(trim, maxOf(TRIM_DELAY_MS, lastTrim + TRIM_GAP_MS - System.currentTimeMillis()))
    }

    private var lastReload = -RELOAD_GAP_MS

    internal fun hub(): Hub? {
        hub?.let { return it }
        val store = backend ?: return null
        val dir = extensions.current() ?: return null
        extensionDir = dir
        engine = EngineHost(store)
        (store as? RemoteBackend)?.onReconnect = {
            main.post {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastReload >= RELOAD_GAP_MS) {
                    lastReload = now
                    background?.reload()
                }
            }
        }
        return Hub(app, dir, store, ::open).also {
            hub = it
            routeAnki()
            it.scenePicture = scenePicture
            it.sceneAudio = sceneAudio
            it.removeNotes = removeNotes
            it.wordAudio = wordAudio
            it.onPopupHidden = ::hideOverlay
            it.onPopupShown = { setPopupVisible(true) }
            it.onPopupGone = { setPopupVisible(false) }
            it.onPopupTap = { x, y -> popup?.let { p -> onTap(p, x.toFloat(), y.toFloat()) } }
            it.syncSettings()
            SettingsSignal.listen(it::syncSettings)
            runCatching { (store as? RemoteBackend)?.observeSettings(it::syncSettings) }.onFailure { e -> android.util.Log.w("Hachidori", "settings signal not heard: $e") }
        }
    }

    private fun onTap(view: View, x: Float, y: Float) {
        val at = IntArray(2)
        view.getLocationOnScreen(at)
        val handler = onTapOutside
        if (handler == null) hidePopup() else handler(at[0] + x, at[1] + y)
    }

    private fun setPopupVisible(visible: Boolean) {
        val view = popup ?: return
        val was = view.visibility == View.VISIBLE
        view.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible && !was) onPopupShown?.invoke()
        if (!visible && was) onPopupHidden?.invoke()
    }

    private fun open(url: String) {
        val scheme = Uri.parse(url).scheme
        if (scheme != "http" && scheme != "https") return
        val intent = if (url.startsWith(HD_BASE)) Intent(app, SettingsActivity::class.java) else Intent(Intent.ACTION_VIEW, Uri.parse(url))
        try {
            app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            Log.w("Hachidori", "no activity for $url")
        }
    }

    fun openSettings(activity: Activity) {
        if (hub() == null) return
        backgroundPage()
        activity.startActivity(Intent(activity, SettingsActivity::class.java))
    }

    private fun backgroundPage(): WebView = background ?: MutableContextWrapper(app).let { wrapper ->
        backgroundContext = wrapper
        newWebView(wrapper, -1, true, null) { _, url ->
            if (url == HD_BASE + "background.html") {
                backgroundReady = true
                if (popupPending) popup?.loadUrl("https://$CONTENT_HOST/android/popup.html")
                popupPending = false
            }
        }.apply { alpha = 0f }.also {
            background = it
            it.loadUrl(HD_BASE + "background.html")
        }
    }

    fun attach(activity: Activity, overlayParent: ViewGroup): Boolean {
        if (!enabled || hub() == null) return false
        if (owner === activity && popup != null) return true
        dropOverlay()
        owner = activity
        val overlay = newWebView(activity, POPUP_TAB, false, null) { v, url ->
            if (v === popup && url.endsWith("/android/popup.html")) {
                injectContentScripts(v)
                popupLoaded = true
                pendingShow?.let { send(v, it) }
                pendingShow = null
            }
        }.apply {
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
        }
        popup = overlay
        overlayParent.addView(overlay, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val page = backgroundPage()
        if (page.parent !== overlayParent) {
            (page.parent as? ViewGroup)?.removeView(page)
            backgroundContext?.baseContext = activity
            overlayParent.addView(page, ViewGroup.LayoutParams(1, 1))
        }
        if (backgroundReady) overlay.loadUrl("https://$CONTENT_HOST/android/popup.html") else popupPending = true
        return true
    }

    private fun dropOverlay() {
        main.removeCallbacks(trim)
        val view = popup ?: return
        hub?.dropView(view)
        (view.parent as? ViewGroup)?.removeView(view)
        view.destroy()
        popup = null
        popupPending = false
        popupLoaded = false
        pendingShow = null
    }

    fun detach(activity: Activity) {
        if (owner !== activity) return
        dropOverlay()
        owner = null
        background?.let { (it.parent as? ViewGroup)?.removeView(it) }
        backgroundContext?.baseContext = app
        hub?.flush()
    }

    fun release() {
        owner = null
        dropOverlay()
        val view = background ?: return
        (view.parent as? ViewGroup)?.removeView(view)
        hub?.dropView(view)
        engine?.closeAll()
        view.destroy()
        background = null
        backgroundReady = false
    }

    fun flush() {
        hub?.flush()
    }

    fun dictionariesChanged() {
        hub?.dictionariesChanged()
    }

    fun showPopup(sentence: String, offset: Int, rectOnScreen: Rect, dark: Boolean): Boolean {
        val view = popup ?: return false
        if (sentence.isEmpty() || offset !in sentence.indices) return false
        val at = IntArray(2)
        view.getLocationOnScreen(at)
        val request = JSONObject().put("sentence", sentence).put("offset", offset).put("dark", dark).put(
            "rect", JSONObject().put("left", rectOnScreen.left - at[0]).put("top", rectOnScreen.top - at[1])
                .put("width", rectOnScreen.width()).put("height", rectOnScreen.height()),
        )
        if (popupLoaded) send(view, request) else pendingShow = request
        return true
    }

    private fun send(view: WebView, request: JSONObject) {
        setPopupVisible(true)
        view.evaluateJavascript("window.hdShowPopup?(hdShowPopup($request),true):false") { if (it != "true" && view === popup) hideOverlay() }
    }

    fun hidePopup() {
        pendingShow = null
        hideOverlay()
    }

    private fun hideOverlay() {
        val view = popup ?: return
        if (view.visibility == View.GONE) return
        scheduleTrim()
        setPopupVisible(false)
        view.evaluateJavascript("window.hdHidePopup&&hdHidePopup()", null)
    }

    internal fun newWebView(
        context: Context,
        tab: Int,
        trusted: Boolean,
        chooser: ((ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams) -> Boolean)? = null,
        onFinished: (WebView, String) -> Unit = { _, _ -> },
    ): WebView {
        val h = checkNotNull(hub)
        val view = WebView(context)
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        view.settings.mediaPlaybackRequiresUserGesture = false
        view.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        view.addJavascriptInterface(h.Bridge(view, tab, trusted), "HachidoriNative")
        if (tab == -1) {
            val host = checkNotNull(engine)
            view.addJavascriptInterface(host, "HachidoriEngine")
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)) {
                WebViewCompat.addWebMessageListener(view, "HachidoriBin", setOf("https://$HD_HOST")) { _, message, _, _, _ -> host.receive(message) }
            }
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest) = asset(r.url)
            override fun onPageFinished(v: WebView, url: String) = onFinished(v, url)
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                if (r.url.host == CONTENT_HOST || r.url.host == HD_HOST) return false
                open(r.url.toString())
                return true
            }
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                Log.i("Hachidori", "js tab=$tab ${m.messageLevel()} ${m.message()} (${m.sourceId().substringAfterLast('/')}:${m.lineNumber()})")
                return true
            }

            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean =
                chooser?.invoke(cb, p) ?: false
        }
        return view
    }

    private fun asset(uri: Uri): WebResourceResponse? {
        val extension = uri.host == HD_HOST
        if (!extension && uri.host != CONTENT_HOST) return null
        val raw = uri.path.orEmpty().trimStart('/')
        val dir = extensionDir
        if (dir == null || (!extension && !raw.startsWith("android/"))) return notFound(raw)
        val file = File(dir, raw)
        if (!file.isFile || !file.canonicalPath.startsWith(dir.canonicalPath + File.separator)) return notFound(raw)
        val type = when (file.extension) {
            "html" -> "text/html"
            "js", "mjs" -> "text/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "wasm" -> "application/wasm"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "woff2" -> "font/woff2"
            else -> "application/octet-stream"
        }
        val headers = if (extension) mapOf("Access-Control-Allow-Origin" to "https://$CONTENT_HOST", "Vary" to "Origin") else emptyMap()
        return WebResourceResponse(type, if (type.startsWith("text") || type.endsWith("json")) "utf-8" else null, 200, "OK", headers, FileInputStream(file))
    }

    private fun notFound(path: String): WebResourceResponse {
        Log.i("Hachidori", "404 $path")
        return WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }

    internal fun injectContentScripts(view: WebView) {
        val entry = JSONObject(checkNotNull(hub).manifest).getJSONArray("content_scripts").getJSONObject(0)
        val js = entry.getJSONArray("js")
        val css = entry.getJSONArray("css")
        view.evaluateJavascript(
            "(()=>{if(window.__hdInjected)return;window.__hdInjected=1;for(const f of $css){const l=document.createElement('link');l.rel='stylesheet';l.href='$HD_BASE'+f;document.head.appendChild(l)}" +
                "for(const f of $js){const s=document.createElement('script');s.src='$HD_BASE'+f;s.async=false;document.head.appendChild(s)}})()", null,
        )
    }

    companion object {
        @Volatile private var instance: Hachidori? = null

        fun get(context: Context): Hachidori =
            instance ?: synchronized(this) { instance ?: Hachidori(context.applicationContext).also { instance = it } }
    }
}
