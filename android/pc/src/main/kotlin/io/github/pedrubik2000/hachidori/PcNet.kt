package io.github.pedrubik2000.hachidori

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val LINK_ORIGIN = "hoshi://hoshidicts"

internal class PcNet(private val hub: PcHub) {
    private class Sock(val ctx: Int, val ws: WebSocket)

    private val socks = HashMap<Int, Sock>()
    private val posts = HashMap<Int, Pair<Int, () -> Unit>>()
    private var nextWs = 0
    private var nextPost = 0
    private val http by lazy { OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build() }
    private val local by lazy { http.newBuilder().readTimeout(2, TimeUnit.MINUTES).build() }
    private val ankiWorker by lazy { Executors.newSingleThreadExecutor { Thread(it, "hachidori-anki").apply { isDaemon = true } } }

    private fun allowedHost(host: String): Boolean {
        val h = host.lowercase()
        if (h == "localhost" || h == "::1" || h.endsWith(".ts.net")) return true
        val n = h.split('.').map { it.toIntOrNull() ?: return false }
        if (n.size != 4 || n.any { it !in 0..255 }) return false
        return n[0] == 127 || n[0] == 10 || (n[0] == 172 && n[1] in 16..31) || (n[0] == 192 && n[1] == 168) || (n[0] == 100 && n[1] in 64..127)
    }

    fun drop(id: Int) {
        socks.filterValues { it.ctx == id }.forEach { (w, sock) -> sock.ws.cancel(); socks.remove(w) }
    }

    fun closeAll() {
        socks.values.forEach { it.ws.cancel() }
        socks.clear()
    }

    private fun wsEvent(w: Int, event: String, data: String = "", code: Int = 0) {
        val sock = socks[w] ?: return
        hub.log("ws $w $event code=$code")
        hub.deliver(sock.ctx, JSONObject().put("t", "ws").put("w", w).put("e", event).put("d", data).put("code", code))
        if (event == "close") socks.remove(w)
    }

    fun wsOpen(from: Int, url: String): Int {
        val request = runCatching { okhttp3.Request.Builder().url(url).header("Origin", LINK_ORIGIN).build() }.getOrNull() ?: return -1
        if (!allowedHost(request.url.host)) {
            hub.log("ws refused ${request.url.host}")
            return -1
        }
        val w = ++nextWs
        hub.log("ws $w open ${url.substringBefore('?')}")
        val ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = hub.locked { wsEvent(w, "open") }
            override fun onMessage(webSocket: WebSocket, text: String) = hub.locked { wsEvent(w, "message", text) }
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = hub.locked { wsEvent(w, "message", bytes.utf8()) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                runCatching { webSocket.close(code, null) }.onFailure { webSocket.close(1000, null) }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = hub.locked { wsEvent(w, "close", reason, code) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = hub.locked {
                wsEvent(w, "error")
                wsEvent(w, "close", "", 1006)
            }
        })
        socks[w] = Sock(from, ws)
        return w
    }

    fun wsSend(from: Int, w: Int, text: String) {
        val sock = socks[w]
        if (sock?.ctx == from) sock.ws.send(text)
    }

    fun wsClose(from: Int, w: Int, code: Int, reason: String) {
        val sock = socks[w]
        if (sock?.ctx == from) sock.ws.close(if (code == 1000 || code in 3000..4999) code else 1000, reason.take(100))
    }

    private fun answer(from: Int, h: Int, status: Int, data: String? = null) =
        hub.deliver(from, JSONObject().put("t", "http").put("h", h).put("s", status).apply { if (data != null) put("d", data) })

    fun httpPost(from: Int, url: String, body: String): Int {
        val target = url.toHttpUrlOrNull()
        if (target == null || target.scheme != "http" || target.host !in setOf("127.0.0.1", "localhost")) return -1
        val h = ++nextPost
        hub.appAnki?.takeIf { target.port == 8765 }?.let { hook ->
            posts[h] = from to {}
            ankiWorker.execute {
                if (hub.locked { posts.remove(h) } == null) return@execute
                val reply = runCatching { hook(JSONObject(body)) }.getOrElse { JSONObject().put("result", JSONObject.NULL).put("error", it.message ?: it.toString()) }
                hub.locked { answer(from, h, 200, reply.toString()) }
            }
            return h
        }
        val call = local.newCall(okhttp3.Request.Builder().url(target).post(body.toRequestBody("application/json".toMediaType())).build())
        posts[h] = from to { call.cancel() }
        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) = hub.locked { posts.remove(h); answer(from, h, 0) }
            override fun onResponse(call: okhttp3.Call, response: Response) {
                val text = response.use { r -> runCatching { r.body?.string() }.getOrNull()?.let { r.code to it } }
                if (target.port == 8765 && text != null) hub.ankiSeen?.let { seen -> runCatching { seen(body, text.second) } }
                hub.locked { posts.remove(h); answer(from, h, text?.first ?: 0, text?.second ?: "") }
            }
        })
        return h
    }

    fun httpAbort(from: Int, h: Int) {
        if (posts[h]?.first == from) posts.remove(h)?.second?.invoke()
    }
}
