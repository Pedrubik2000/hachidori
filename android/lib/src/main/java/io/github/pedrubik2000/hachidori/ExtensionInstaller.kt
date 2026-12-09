package io.github.pedrubik2000.hachidori

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

private val VERSION = Regex("[0-9][0-9A-Za-z._+-]{0,39}")
private val RESERVED = setOf("current", "staging")
private const val MAX_REDIRECTS = 5

class ExtensionInstaller(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.filesDir, "hachidori-ext")
    private val pointer = AtomicFile(File(root, "current"))

    fun current(): File? = runCatching { File(root, String(pointer.readFully()).trim()).takeIf { File(it, "manifest.json").isFile } }.getOrNull()

    fun version(): String? = current()?.name

    internal fun cleanup() {
        val keep = current()?.name
        root.listFiles()?.filter { it.isDirectory && it.name != keep }?.forEach {
            Log.i("Hachidori", "removing old extension folder ${it.name}")
            it.deleteRecursively()
        }
    }

    fun installFromUrl(url: String, sha256: String): String {
        var target = URL(url)
        repeat(MAX_REDIRECTS + 1) {
            require(target.protocol == "https") { "only https downloads: $target" }
            val connection = target.openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            when (val code = connection.responseCode) {
                200 -> return connection.inputStream.use { install(it, sha256) }
                301, 302, 303, 307, 308 -> {
                    val next = connection.getHeaderField("Location") ?: throw IOException("redirect without a location")
                    connection.disconnect()
                    target = URL(target, next)
                }
                else -> throw IOException("download answered $code")
            }
        }
        throw IOException("too many redirects")
    }

    fun installFromAsset(asset: String, sha256: String): String = app.assets.open(asset).use { install(it, sha256) }

    fun install(input: InputStream, sha256: String): String {
        root.mkdirs()
        val archive = File.createTempFile("ext", ".zip", app.cacheDir)
        val staging = File(root, "staging-${System.nanoTime()}")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestInputStream(input, digest).use { stream -> archive.outputStream().use { stream.copyTo(it) } }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(sha256.trim(), ignoreCase = true)) throw IOException("checksum mismatch: $actual")
            staging.mkdirs()
            unzip(archive, staging)
            val version = JSONObject(File(staging, "manifest.json").readText()).getString("version")
            require(VERSION.matches(version) && version !in RESERVED) { "odd extension version" }
            val name = "$version-${actual.take(8)}"
            val target = File(root, name)
            if (!File(target, "manifest.json").isFile) {
                target.deleteRecursively()
                if (!staging.renameTo(target)) throw IOException("could not move the extension into place")
            }
            val out = pointer.startWrite()
            try {
                out.write(name.toByteArray())
                pointer.finishWrite(out)
            } catch (e: IOException) {
                pointer.failWrite(out)
                throw e
            }
            return name
        } finally {
            archive.delete()
            staging.deleteRecursively()
        }
    }

    private fun unzip(zip: File, into: File) {
        val base = into.canonicalPath + File.separator
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val entry = z.nextEntry ?: break
                val out = File(into, entry.name)
                if (!out.canonicalPath.startsWith(base)) throw IOException("unsafe path in the extension zip")
                if (entry.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { z.copyTo(it) }
                }
            }
        }
        if (!File(into, "manifest.json").isFile) throw IOException("the zip has no manifest.json")
    }
}
