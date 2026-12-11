package android.util

object Log {
    @JvmStatic fun w(tag: String, msg: String): Int { System.err.println("$tag: $msg"); return 0 }
}
