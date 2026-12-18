package io.github.pedrubik2000.hachidori

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class SettingsSignalTest {
    private fun deck(name: String, t: Long) = JSONObject().put("hd.p.ja.anki", JSONObject().put("v", name).put("t", t).put("by", "pc"))

    @Test fun theFileTellsOnlyWhenItWroteSomethingNewer() {
        var told = 0
        val file = SettingsFile(File(Files.createTempDirectory("hdsignal").toFile(), "s.json")) { told++ }
        file.merge(deck("Kiku", 5L))
        assertEquals(1, told)
        file.merge(deck("Kiku", 5L))
        file.merge(deck("Old", 2L))
        file.merge(JSONObject())
        assertEquals(1, told)
        file.merge(deck("Japanese Mined", 6L))
        assertEquals(2, told)
    }

    @Test fun aListenerThatReadsTheFileBackDoesNotStartALoop() {
        var told = 0
        lateinit var file: SettingsFile
        file = SettingsFile(File(Files.createTempDirectory("hdsignal").toFile(), "s.json")) {
            told++
            val seen = file.merge(JSONObject())
            file.merge(JSONObject().put("hd.p.ja.anki", seen.getJSONObject("hd.p.ja.anki")))
        }
        file.merge(deck("Kiku", 5L))
        assertEquals(1, told)
        assertEquals("Kiku", file.all().getJSONObject("hd.p.ja.anki").getString("v"))
    }

    @Test fun everyListenerHearsTheSignalEvenWhenOneFails() {
        var heard = 0
        SettingsSignal.listen { error("gone") }
        SettingsSignal.listen { heard++ }
        SettingsSignal.fire()
        assertEquals(1, heard)
    }
}
