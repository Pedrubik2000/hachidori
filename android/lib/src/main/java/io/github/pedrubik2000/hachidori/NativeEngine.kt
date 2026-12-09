package io.github.pedrubik2000.hachidori

object NativeEngine {
    init { System.loadLibrary("hachidori_native") }

    external fun setRoot(root: ByteArray)
    external fun call(fn: String, args: Array<ByteArray>): String
    external fun media(): ByteArray
}
