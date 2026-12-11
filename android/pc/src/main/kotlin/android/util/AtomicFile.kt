package android.util

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class AtomicFile(private val base: File) {
    private val next = File(base.path + ".new")

    fun readFully(): ByteArray = base.readBytes()

    fun startWrite(): FileOutputStream = FileOutputStream(next)

    fun finishWrite(out: FileOutputStream) {
        out.fd.sync()
        out.close()
        Files.move(next.toPath(), base.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    fun failWrite(out: FileOutputStream) {
        runCatching { out.close() }
        next.delete()
    }
}
