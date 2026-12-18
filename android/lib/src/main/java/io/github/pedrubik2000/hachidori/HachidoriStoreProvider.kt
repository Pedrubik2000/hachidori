package io.github.pedrubik2000.hachidori

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException

private const val INLINE_LIMIT = 200_000

internal fun settingsUri(authority: String): Uri = Uri.parse("content://$authority/settings")

open class HachidoriStoreProvider : ContentProvider() {
    private val store by lazy { createBackend(requireNotNull(context)) }
    private val results by lazy { File(requireNotNull(context).cacheDir, "hdw-results").apply { deleteRecursively(); mkdirs() } }
    private var nextResult = 0L

    protected open fun createBackend(context: Context): DictionaryBackend =
        LocalBackend.get(context, File(context.getExternalFilesDir(null) ?: context.filesDir, "yomitan"))

    private fun answer(text: String): Bundle {
        if (text.length <= INLINE_LIMIT) return Bundle().apply { putString("r", text) }
        val name = "r${synchronized(this) { ++nextResult }}"
        File(results, name).writeBytes(text.toByteArray(Charsets.UTF_8))
        return Bundle().apply { putString("file", name) }
    }

    protected open val allowedCertificates: Set<String> = emptySet()

    private val allowedDigests by lazy {
        allowedCertificates.mapNotNull { entry ->
            val hex = entry.filter { it.isLetterOrDigit() }.lowercase()
            if (hex.length == 64 && hex.all { it in "0123456789abcdef" }) hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            else null.also { android.util.Log.w("hachidori", "allowedCertificates: skipped $entry") }
        }
    }

    private fun requireAllowedCaller() {
        val uid = Binder.getCallingUid()
        val packages = requireNotNull(context).packageManager
        if (uid == Process.myUid() || packages.checkSignatures(uid, Process.myUid()) == PackageManager.SIGNATURE_MATCH) return
        val allowed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && allowedDigests.any {
            packages.hasSigningCertificate(uid, it, PackageManager.CERT_INPUT_SHA256)
        }
        if (!allowed) throw SecurityException("caller is neither signed with the owner's key nor with an allowed certificate")
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        requireAllowedCaller()
        val a = extras?.getString("a").orEmpty()
        val b = extras?.getString("b").orEmpty()
        val c = extras?.getString("c").orEmpty()
        return when (method) {
            "call" -> answer(store.call(arg.orEmpty(), a))
            "fs" -> answer(store.fs(arg.orEmpty(), a, b, c))
            "state" -> Bundle().apply { putString("r", store.state(arg?.takeIf { it.isNotEmpty() }?.let(::JSONObject))?.toString().orEmpty()) }
            "apply" -> Bundle().apply { putString("r", store.apply(JSONObject(arg.orEmpty()))?.toString().orEmpty()) }
            "clear" -> Bundle().apply { putBoolean("ok", store.clearVisible()) }
            else -> Bundle()
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = requireAllowedCaller().let { open(uri, mode) }

    private fun open(uri: Uri, mode: String): ParcelFileDescriptor? = when (uri.pathSegments.firstOrNull()) {
        "stream" -> store.openStream(uri.getQueryParameter("path").orEmpty(), mode != "r")
        "result" -> {
            val file = File(results, uri.getQueryParameter("name").orEmpty()).takeIf { it.parentFile == results && it.isFile } ?: throw FileNotFoundException()
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).also { file.delete() }
        }
        else -> throw FileNotFoundException()
    }

    override fun attachInfo(context: Context, info: android.content.pm.ProviderInfo) {
        super.attachInfo(context, info)
        val uri = settingsUri(info.authority)
        SettingsSignal.listen { context.contentResolver.notifyChange(uri, null) }
    }

    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
