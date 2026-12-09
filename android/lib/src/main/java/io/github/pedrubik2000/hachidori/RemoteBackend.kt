package io.github.pedrubik2000.hachidori

import android.content.ContentProviderClient
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private const val CALL_SECONDS = 10L
private const val IMPORT_SECONDS = 600L

class RemoteBackend(private val context: Context, private val authority: String) : DictionaryBackend {
    private val base = Uri.parse("content://$authority")
    private val pool = Executors.newCachedThreadPool { Thread(it, "hachidori-remote").apply { isDaemon = true } }
    private var client: ContentProviderClient? = null

    @Synchronized private fun connection(): ContentProviderClient =
        client ?: context.contentResolver.acquireUnstableContentProviderClient(base)?.also { client = it } ?: throw IOException("store provider $authority not found")

    @Synchronized private fun reset() {
        client?.let { runCatching { it.close() } }
        client = null
    }

    private fun ask(method: String, arg: String, extras: Bundle = Bundle(), seconds: Long = CALL_SECONDS): Bundle {
        repeat(2) {
            val c = connection()
            try {
                val answer = pool.submit(Callable { c.call(method, arg, extras) }).get(seconds, TimeUnit.SECONDS)
                return answer ?: throw IOException("store provider $authority gave no answer")
            } catch (e: ExecutionException) {
                if (e.cause !is DeadObjectException) throw IOException("store provider $authority failed: ${e.cause}", e.cause)
                reset()
            } catch (e: TimeoutException) {
                reset()
                throw IOException("store provider $authority did not answer in $seconds s")
            }
        }
        throw IOException("store provider $authority is not answering")
    }

    private fun result(b: Bundle): String {
        b.getString("r")?.let { return it }
        val name = b.getString("file") ?: throw IOException("store provider gave an empty answer")
        val uri = base.buildUpon().appendPath("result").appendQueryParameter("name", name).build()
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("result file missing")
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes(), Charsets.ISO_8859_1) }
    }

    override fun call(fn: String, args: String): String =
        result(ask("call", fn, Bundle().apply { putString("a", args) }, if (fn == "hdw_import") IMPORT_SECONDS else CALL_SECONDS))

    override fun fs(op: String, a: String, b: String, c: String): String =
        result(ask("fs", op, Bundle().apply { putString("a", a); putString("b", b); putString("c", c) }))

    override fun openStream(path: String, write: Boolean): ParcelFileDescriptor {
        val uri = base.buildUpon().appendPath("stream").appendQueryParameter("path", path).build()
        return context.contentResolver.openFileDescriptor(uri, if (write) "rwt" else "r") ?: throw IOException("EIO")
    }

    override fun state(stored: JSONObject?): JSONObject? = ask("state", stored?.toString().orEmpty()).getString("r").orEmpty().takeIf { it.isNotEmpty() }?.let(::JSONObject)

    override fun apply(state: JSONObject): JSONObject? = ask("apply", state.toString()).getString("r").orEmpty().takeIf { it.isNotEmpty() }?.let(::JSONObject)

    override fun clearVisible(): Boolean = ask("clear", "").getBoolean("ok")
}
