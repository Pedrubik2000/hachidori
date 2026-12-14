package io.github.pedrubik2000.hachidori

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object PcHost {
    fun extension(vararg dirs: String?): File? = dirs.filterNotNull().map(::File).firstOrNull { File(it, "manifest.json").isFile }

    fun matchLength(engine: PcBackend, text: String): Int? {
        if (text.isEmpty()) return null
        val reply = runCatching { JSONObject(engine.call("hdw_lookup", JSONArray(listOf(text, "1", "16", "{\"language\":\"ja\"}")).toString())) }.getOrNull()
        return reply?.optJSONArray("results")?.optJSONObject(0)?.optString("matched")?.length?.takeIf { it > 0 }
    }
}

class PcSettingsWindow(private val pc: HachidoriPc, private val title: () -> String) {
    private var frame: javax.swing.JFrame? = null

    fun open() = javax.swing.SwingUtilities.invokeLater {
        frame?.let { it.state = java.awt.Frame.NORMAL; it.toFront(); return@invokeLater }
        val c = pc.settingsComponent() ?: return@invokeLater
        frame = javax.swing.JFrame(title()).apply {
            contentPane.add(c)
            setSize(1000, 759)
            setLocationRelativeTo(null)
            defaultCloseOperation = javax.swing.WindowConstants.DISPOSE_ON_CLOSE
            addWindowListener(object : java.awt.event.WindowAdapter() {
                override fun windowClosed(e: java.awt.event.WindowEvent?) { frame = null; pc.closeSettings() }
            })
            isVisible = true
            javax.swing.Timer(1000) { if (width == 1000 && height == 759) setSize(1000, 760) }.apply { isRepeats = false; start() }
        }
    }

    fun close() = javax.swing.SwingUtilities.invokeLater { frame?.dispose() }
}
