package io.github.pedrubik2000.hachidori

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer

internal object PcPump {
    private interface User32 : Library {
        fun PeekMessageW(msg: Pointer, hwnd: Pointer?, min: Int, max: Int, remove: Int): Boolean
        fun TranslateMessage(msg: Pointer): Boolean
        fun DispatchMessageW(msg: Pointer): Long
    }

    private const val EVERY_MS = 33
    private const val MAX = 200
    private const val PM_REMOVE = 1

    private val windows = System.getProperty("os.name").orEmpty().startsWith("Windows")
    private val user by lazy { Native.load("user32", User32::class.java) }
    private val msg by lazy { Memory(64) }

    fun start(): javax.swing.Timer? = if (!windows) null else javax.swing.Timer(EVERY_MS) { drain() }.apply { start() }

    private fun drain() {
        repeat(MAX) {
            if (!user.PeekMessageW(msg, null, 0, 0, PM_REMOVE)) return
            user.TranslateMessage(msg)
            user.DispatchMessageW(msg)
        }
    }
}
