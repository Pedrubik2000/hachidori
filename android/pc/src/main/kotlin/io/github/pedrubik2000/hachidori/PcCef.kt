package io.github.pedrubik2000.hachidori

import me.friwi.jcefmaven.CefAppBuilder
import me.friwi.jcefmaven.MavenCefAppHandlerAdapter
import org.cef.CefApp
import org.cef.CefClient
import org.cef.CefSettings
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.callback.CefCallback
import org.cef.handler.CefDisplayHandlerAdapter
import org.cef.handler.CefLoadHandler
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceHandler
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.misc.BoolRef
import org.cef.misc.IntRef
import org.cef.misc.StringRef
import org.cef.network.CefPostDataElement
import org.cef.network.CefRequest
import org.cef.network.CefResponse
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.Vector
import java.util.concurrent.Executor

internal class PcCefPage : PcPage {
    @Volatile var browser: CefBrowser? = null

    override fun eval(js: String) {
        browser?.executeJavaScript(js, HD_BASE, 0)
    }
}

internal class PcResource(private val pool: Executor, private val server: PcServer, private val origin: String?) : CefResourceHandler {
    @Volatile private var res = PcResponse(404, "text/plain", ByteArray(0))
    @Volatile private var pos = 0

    private fun bodyOf(req: CefRequest): ByteArray {
        val post = req.postData ?: return ByteArray(0)
        val out = ByteArrayOutputStream()
        val elements = Vector<CefPostDataElement>()
        post.getElements(elements)
        elements.forEach { e -> out.write(ByteArray(e.bytesCount).also { e.getBytes(it.size, it) }) }
        return out.toByteArray()
    }

    override fun processRequest(req: CefRequest, cb: CefCallback): Boolean {
        val url = req.url
        val method = req.method
        val body = bodyOf(req)
        return runCatching {
            pool.execute {
                res = runCatching { server.answer(url, method, body, origin) }.getOrElse { PcResponse(500, "text/plain", (it.message ?: it.toString()).toByteArray()) }
                cb.Continue()
            }
        }.isSuccess
    }

    override fun getResponseHeaders(response: CefResponse, length: IntRef, redirect: StringRef) {
        response.mimeType = res.mime.substringBefore(';')
        response.status = res.status
        response.setHeaderByName("Content-Type", res.mime, true)
        response.setHeaderByName("Cache-Control", "no-store", true)
        res.headers.forEach { (k, v) -> response.setHeaderByName(k, v, true) }
        length.set(res.body.size)
    }

    override fun readResponse(out: ByteArray, n: Int, read: IntRef, cb: CefCallback): Boolean {
        val k = minOf(n, res.body.size - pos)
        if (k <= 0) { read.set(0); return false }
        System.arraycopy(res.body, pos, out, 0, k)
        pos += k
        read.set(k)
        return true
    }

    override fun cancel() {}
}

internal fun ours(host: String?) = host == HD_HOST || host == CONTENT_HOST

internal object PcCef {
    @Volatile var terminated = false

    fun app(installDir: File, cache: File, args: List<String>): CefApp {
        terminated = false
        val b = CefAppBuilder()
        b.setInstallDir(installDir)
        b.cefSettings.windowless_rendering_enabled = true
        b.cefSettings.log_severity = CefSettings.LogSeverity.LOGSEVERITY_ERROR
        b.cefSettings.cache_path = cache.absolutePath
        args.forEach { b.addJcefArgs(it) }
        b.setAppHandler(object : MavenCefAppHandlerAdapter() {
            override fun stateHasChanged(state: CefApp.CefAppState) { if (state == CefApp.CefAppState.TERMINATED) terminated = true }
        })
        return b.build()
    }

    fun client(app: CefApp, pool: Executor, server: PcServer, log: (String) -> Unit, open: (String) -> Unit, failed: (String) -> Unit = {}, gone: () -> Unit = {}, loaded: (CefFrame, String) -> Unit): CefClient {
        val client = app.createClient()
        client.addRequestHandler(object : CefRequestHandlerAdapter() {
            override fun onRenderProcessTerminated(b: CefBrowser?, status: org.cef.handler.CefRequestHandler.TerminationStatus?, code: Int, text: String?) {
                log("page process ended $status $code $text ${b?.url?.take(120)}")
                gone()
            }
            override fun onBeforeBrowse(b: CefBrowser?, f: CefFrame?, r: CefRequest, gesture: Boolean, redirect: Boolean): Boolean {
                val uri = runCatching { URI(r.url) }.getOrNull()
                if (uri?.scheme == "about" || ours(uri?.host) || uri?.scheme == "blob" && ours(runCatching { URI(uri.schemeSpecificPart).host }.getOrNull())) return false
                log("navigation refused ${r.url.take(120)}")
                if (gesture && f?.isMain == true) open(r.url)
                return true
            }
            override fun getResourceRequestHandler(b: CefBrowser?, f: CefFrame?, r: CefRequest, nav: Boolean, dl: Boolean, init: String?, disable: BoolRef?) =
                if (ours(runCatching { URI(r.url).host }.getOrNull())) object : CefResourceRequestHandlerAdapter() {
                    override fun getResourceHandler(b: CefBrowser?, f: CefFrame?, r: CefRequest?): CefResourceHandler = PcResource(pool, server, r?.getHeaderByName("Origin"))
                } else null
        })
        client.addDisplayHandler(object : CefDisplayHandlerAdapter() {
            override fun onConsoleMessage(b: CefBrowser?, level: CefSettings.LogSeverity?, message: String?, source: String?, line: Int): Boolean {
                log("js $level $message (${source?.substringAfterLast('/')}:$line)")
                return true
            }
        })
        client.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadStart(b: CefBrowser?, f: CefFrame?, t: CefRequest.TransitionType?) { if (f != null && f.isMain) log("load start ${f.url.take(120)}") }
            override fun onLoadEnd(b: CefBrowser?, f: CefFrame?, code: Int) { if (f != null && f.isMain) { log("load end $code ${f.url.take(120)}"); loaded(f, f.url) } }
            override fun onLoadError(b: CefBrowser?, f: CefFrame?, code: CefLoadHandler.ErrorCode?, text: String?, url: String?) {
                log("load error $code $text ${url?.take(120)}")
                if (url != null && f?.isMain != false) failed(url)
            }
        })
        return client
    }
}
