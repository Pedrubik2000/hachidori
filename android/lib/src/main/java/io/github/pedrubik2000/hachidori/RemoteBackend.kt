package io.github.pedrubik2000.hachidori

import android.content.ContentProviderClient
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import java.io.FileInputStream
import java.io.IOException

class RemoteBackend(private val context: Context, private val authority: String) : DictionaryBackend {
    private val base = Uri.parse("content://$authority")
    private var client: ContentProviderClient? = null

    @Synchronized private fun ask(method: String, arg: String, extras: Bundle = Bundle()): Bundle {
        repeat(2) {
            val c = client ?: context.contentResolver.acquireContentProviderClient(base)?.also { client = it } ?: throw IOException("store provider $authority not found")
            try {
                return c.call(method, arg, extras) ?: throw IOException("store provider $authority gave no answer")
            } catch (e: android.os.RemoteException) {
                client = null
                runCatching { c.close() }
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

    override fun call(fn: String, args: String): String = result(ask("call", fn, Bundle().apply { putString("a", args) }))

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
