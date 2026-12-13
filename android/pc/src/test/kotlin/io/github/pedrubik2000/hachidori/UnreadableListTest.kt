package io.github.pedrubik2000.hachidori

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class UnreadableListTest {
    @Test fun anUnreadableListIsNeverOverwrittenNorSyncedAsEmpty() {
        val dir = Files.createTempDirectory("hdbad").toFile()
        val list = File(dir, LIST_FILE).apply { writeText("[{\"folder\":\"a\",\"title\":\"a\"},") }
        val store = DictionaryStore(dir)
        val stored = JSONObject("""{"schemaVersion":1,"revision":4,"dictionaries":[{"path":"/dicts/a","id":"x"}]}""")
        assertSame(stored, store.state(stored))
        assertNull(store.apply(JSONObject("""{"dictionaries":[]}""")))
        assertFalse(store.clearVisible())
        assertFalse(store.add(JSONObject().put("folder", "b").put("title", "b")))
        assertFalse(store.edit { it.clear(); true })
        assertFailsWith<java.io.IOException> { store.entries() }
        assertEquals("[{\"folder\":\"a\",\"title\":\"a\"},", list.readText())
    }

    @Test fun aListLockedByAnotherProgramIsNotAnEmptyStore() {
        val dir = Files.createTempDirectory("hdlock").toFile()
        val list = File(dir, LIST_FILE).apply { writeText("[{\"folder\":\"a\",\"title\":\"a\"}]") }
        val store = DictionaryStore(dir)
        val lock = java.nio.channels.FileChannel.open(list.toPath(), java.nio.file.StandardOpenOption.WRITE).lock()
        val locked = runCatching { list.readBytes() }.isFailure
        try {
            if (locked) assertFalse(store.edit { it.clear(); true }) else println("skipped: this OS reads a locked file")
        } finally { lock.release(); lock.channel().close() }
        assertTrue(list.readText().contains("\"a\""))
    }

    @Test fun aMissingListIsAnEmptyStore() {
        val store = DictionaryStore(Files.createTempDirectory("hdnew").toFile())
        assertTrue(store.add(JSONObject().put("folder", "b").put("title", "b")))
        assertEquals(1, store.entries().size)
    }
}
