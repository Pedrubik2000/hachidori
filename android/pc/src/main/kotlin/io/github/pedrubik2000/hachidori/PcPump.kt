package io.github.pedrubik2000.hachidori

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer

internal object PcPump {
    private const val EVERY_MS = 33

    private val windows = System.getProperty("os.name").orEmpty().startsWith("Windows")
    private val jna = runCatching { Class.forName("com.sun.jna.Native") }.isSuccess

    fun start(): javax.swing.Timer? = if (!windows || !jna) null else javax.swing.Timer(EVERY_MS, null).apply { addActionListener { if (!Win.drain()) stop() }; start() }
}

private object Win {
    private interface User32 : Library {
        fun PeekMessageW(msg: Pointer, hwnd: Pointer?, min: Int, max: Int, remove: Int): Boolean
        fun TranslateMessage(msg: Pointer): Boolean
        fun DispatchMessageW(msg: Pointer): Long
        fun PostQuitMessage(code: Int)
    }

    private const val MAX = 200
    private const val PM_REMOVE = 1
    private const val WM_QUIT = 0x12

    private val user by lazy { Native.load("user32", User32::class.java) }
    private val msg by lazy { Memory(64) }

    fun drain(): Boolean {
        repeat(MAX) {
            if (!user.PeekMessageW(msg, null, 0, 0, PM_REMOVE)) return true
            if (msg.getInt(Native.POINTER_SIZE.toLong()) == WM_QUIT) { user.PostQuitMessage(msg.getLong(Native.POINTER_SIZE * 2L).toInt()); return false }
            user.TranslateMessage(msg)
            user.DispatchMessageW(msg)
        }
        return true
    }
}
