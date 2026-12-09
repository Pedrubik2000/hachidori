package io.github.pedrubik2000.hachidori

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

class ExtensionInstaller(context: Context) {
    private val app = context.applicationContext
    private val root = File(app.filesDir, "hachidori-ext")
    private val pointer = File(root, "current")

    fun current(): File? = runCatching { File(root, pointer.readText().trim()).takeIf { File(it, "manifest.json").isFile } }.getOrNull()

    fun version(): String? = current()?.name

    fun installFromUrl(url: String, sha256: String): String {
        require(url.startsWith("https://")) { "only https downloads" }
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        if (connection.responseCode != 200) throw IOException("download answered ${connection.responseCode}")
        return connection.inputStream.use { install(it, sha256) }
    }

    fun installFromAsset(asset: String, sha256: String): String = app.assets.open(asset).use { install(it, sha256) }

    fun install(input: InputStream, sha256: String): String {
        root.mkdirs()
        val archive = File.createTempFile("ext", ".zip", app.cacheDir)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestInputStream(input, digest).use { stream -> archive.outputStream().use { stream.copyTo(it) } }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(sha256.trim(), ignoreCase = true)) throw IOException("checksum mismatch: $actual")
            val staging = File(root, "staging").apply { deleteRecursively(); mkdirs() }
            unzip(archive, staging)
            val version = JSONObject(File(staging, "manifest.json").readText()).getString("version")
            require(Regex("[0-9A-Za-z._+-]{1,40}").matches(version)) { "odd extension version" }
            val target = File(root, version)
            target.deleteRecursively()
            if (!staging.renameTo(target)) throw IOException("could not move the extension into place")
            pointer.writeText(version)
            root.listFiles()?.filter { it.isDirectory && it.name != version }?.forEach { it.deleteRecursively() }
            return version
        } finally {
            archive.delete()
            File(root, "staging").deleteRecursively()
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
