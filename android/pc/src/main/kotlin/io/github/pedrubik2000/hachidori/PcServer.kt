package io.github.pedrubik2000.hachidori

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.net.URI

internal class PcResponse(val status: Int, val mime: String, val body: ByteArray, val headers: Map<String, String> = emptyMap())

private const val PRELUDE = """(() => {
  if (globalThis.HachidoriNative) return;
  const call = (o, m, a) => {
    const x = new XMLHttpRequest();
    x.open("POST", "/__hd/" + o + "/" + m, false);
    x.send(JSON.stringify(a));
    if (x.status !== 200) throw new Error(x.responseText || "bridge " + x.status);
    return x.responseText === "" ? undefined : JSON.parse(x.responseText);
  };
  const make = o => new Proxy({}, { get: (_, m) => typeof m === "string" && m !== "then" ? (...a) => call(o, m, a) : undefined });
  globalThis.HachidoriNative = make("N");
  globalThis.HachidoriEngine = make("E");
  const report = text => { try { call("N", "jsLog", [location.pathname.split("/").pop() + " " + text]); } catch {} };
  for (const level of ["warn", "error"]) {
    const original = console[level].bind(console);
    console[level] = (...a) => { original(...a); report(level + " " + a.map(String).join(" ")); };
  }
  addEventListener("error", e => report("uncaught " + e.message + " @" + (e.filename || "").split("/").pop() + ":" + e.lineno));
  addEventListener("unhandledrejection", e => report("rejected " + (e.reason && e.reason.stack || e.reason)));
})();
"""

private val TYPES = mapOf(
    "html" to "text/html", "js" to "text/javascript", "mjs" to "text/javascript", "css" to "text/css", "json" to "application/json",
    "wasm" to "application/wasm", "svg" to "image/svg+xml", "png" to "image/png", "woff2" to "font/woff2",
)

internal class PcServer(
    private val ext: File,
    private val bridge: PcBridge,
    private val engine: PcEngineHost?,
    private val onResult: (String, String) -> Unit,
    private val log: (String) -> Unit,
) {
    fun answer(url: String, method: String, body: ByteArray, origin: String? = null): PcResponse {
        val uri = URI(url)
        val path = uri.path.orEmpty()
        if (path.startsWith("/__hd/") && !ours(uri.host) || path.startsWith("/__hd/") && !origin.isNullOrEmpty() && !ours(runCatching { URI(origin).host }.getOrNull())) {
            log("bridge refused origin=$origin host=${uri.host}")
            return PcResponse(403, "text/plain", ByteArray(0))
        }
        return when {
            path == "/__hd/native.js" -> PcResponse(200, "text/javascript", PRELUDE.toByteArray())
            path.startsWith("/__hd/R/") -> PcResponse(200, "text/plain", ByteArray(0)).also { onResult(path.removePrefix("/__hd/R/"), String(body, Charsets.UTF_8)) }
            path.startsWith("/__hd/") && method == "POST" -> rpc(path.removePrefix("/__hd/"), body)
            else -> asset(uri.host == HD_HOST, path.trimStart('/'))
        }
    }

    private fun rpc(path: String, body: ByteArray): PcResponse {
        val (obj, name) = path.split('/').let { it.getOrElse(0) { "" } to it.getOrElse(1) { "" } }
        val target: Any = when (obj) {
            "N" -> bridge
            "E" -> engine ?: return PcResponse(403, "text/plain", "no engine here".toByteArray())
            else -> return PcResponse(404, "text/plain", ByteArray(0))
        }
        return try {
            val text = invoke(target, name, JSONArray(String(body, Charsets.UTF_8))) ?: return PcResponse(404, "text/plain", "no method $name".toByteArray())
            PcResponse(200, "application/json; charset=utf-8", text.toByteArray(Charsets.UTF_8))
        } catch (e: InvocationTargetException) {
            fail(name, e.targetException)
        } catch (e: Exception) {
            fail(name, e)
        }
    }

    private fun fail(name: String, e: Throwable): PcResponse {
        log("rpc $name failed: $e")
        return PcResponse(500, "text/plain; charset=utf-8", (e.message ?: e.toString()).toByteArray())
    }

    private fun invoke(target: Any, name: String, args: JSONArray): String? {
        val m = target.javaClass.declaredMethods.firstOrNull { Modifier.isPublic(it.modifiers) && !it.isSynthetic && it.name == name && it.parameterCount == args.length() } ?: return null
        val values = Array<Any>(args.length()) { i ->
            when (m.parameterTypes[i]) {
                Int::class.javaPrimitiveType -> args.getInt(i)
                Boolean::class.javaPrimitiveType -> args.getBoolean(i)
                Double::class.javaPrimitiveType -> args.getDouble(i)
                else -> args.get(i).toString()
            }
        }
        return when (val v = m.invoke(target, *values)) {
            null, Unit -> "null"
            is String -> JSONObject.quote(v)
            else -> v.toString()
        }
    }

    private fun asset(extension: Boolean, raw: String): PcResponse {
        val file = File(ext, raw)
        if ((!extension && !raw.startsWith("android/")) || !file.isFile || !file.canonicalPath.startsWith(ext.canonicalPath + File.separator)) {
            log("404 $raw")
            return PcResponse(404, "text/plain", ByteArray(0))
        }
        val type = TYPES[file.extension] ?: "application/octet-stream"
        var bytes = file.readBytes()
        if (file.extension == "html") bytes = withPrelude(String(bytes, Charsets.UTF_8)).toByteArray(Charsets.UTF_8)
        val headers = if (extension) mapOf("Access-Control-Allow-Origin" to "https://$CONTENT_HOST", "Vary" to "Origin") else emptyMap()
        return PcResponse(200, if (type.startsWith("text") || type.endsWith("json")) "$type; charset=utf-8" else type, bytes, headers)
    }

    private fun withPrelude(html: String): String {
        val tag = "<script src=\"/__hd/native.js\"></script>"
        val head = Regex("<head[^>]*>", RegexOption.IGNORE_CASE).find(html)
        return if (head != null) html.replaceRange(head.range.last + 1, head.range.last + 1, tag) else tag + html
    }
}
