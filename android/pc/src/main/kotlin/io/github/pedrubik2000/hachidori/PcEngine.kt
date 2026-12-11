package io.github.pedrubik2000.hachidori

object NativeEngine {
    fun load(dll: java.io.File) = System.load(dll.absolutePath)

    external fun setRoot(root: ByteArray)
    external fun call(fn: String, args: Array<ByteArray>): String
    external fun media(): ByteArray
}
