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

private const val CALL_SECONDS = 60L
private const val LONG_SECONDS = 600L
private val LONG_CALLS = setOf("hdw_import", OWNED, "hdw_add_dict", "hdw_hash_index_paged", "hdw_set_dict_order")
private val LONG_FS = setOf("rename", "read", "put")

class RemoteBackend(private val context: Context, private val authority: String) : DictionaryBackend {
    private val base = Uri.parse("content://$authority")
    private val pool = Executors.newCachedThreadPool { Thread(it, "hachidori-remote").apply { isDaemon = true } }
    private var client: ContentProviderClient? = null
    @Volatile internal var onReconnect: (() -> Unit)? = null

    internal fun observeSettings(changed: () -> Unit) = context.contentResolver.registerContentObserver(
        settingsUri(authority), false,
        object : android.database.ContentObserver(null) { override fun onChange(selfChange: Boolean) = changed() },
    )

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
                onReconnect?.invoke()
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
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { String(it.readBytes(), Charsets.UTF_8) }
    }

    override fun call(fn: String, args: String): String = try {
        result(ask("call", fn, Bundle().apply { putString("a", args) }, if (fn in LONG_CALLS) LONG_SECONDS else CALL_SECONDS))
    } catch (e: IOException) {
        "!native-error:${e.message}"
    }

    override fun fs(op: String, a: String, b: String, c: String): String = try {
        result(ask("fs", op, Bundle().apply { putString("a", a); putString("b", b); putString("c", c) }, if (op in LONG_FS) LONG_SECONDS else CALL_SECONDS))
    } catch (e: IOException) {
        "err:" + if (e.message.orEmpty().contains("did not answer")) "ETIMEDOUT" else "EIO"
    }

    override fun openStream(path: String, write: Boolean): ParcelFileDescriptor {
        val uri = base.buildUpon().appendPath("stream").appendQueryParameter("path", path).build()
        return context.contentResolver.openFileDescriptor(uri, if (write) "rwt" else "r") ?: throw IOException("EIO")
    }

    override fun state(stored: JSONObject?): JSONObject? = try {
        ask("state", stored?.toString().orEmpty()).getString("r").orEmpty().takeIf { it.isNotEmpty() }?.let(::JSONObject)
    } catch (e: IOException) {
        stored
    }

    override fun apply(state: JSONObject): JSONObject? = try {
        ask("apply", state.toString()).getString("r").orEmpty().takeIf { it.isNotEmpty() }?.let(::JSONObject)
    } catch (e: IOException) {
        null
    }

    override fun clearVisible(): Boolean = try {
        ask("clear", "").getBoolean("ok")
    } catch (e: IOException) {
        false
    }
}
