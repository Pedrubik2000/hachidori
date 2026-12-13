package io.github.pedrubik2000.hachidori

import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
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
        assertTrue(store.entries().isEmpty())
        assertEquals("[{\"folder\":\"a\",\"title\":\"a\"},", list.readText())
    }

    @Test fun aMissingListIsAnEmptyStore() {
        val store = DictionaryStore(Files.createTempDirectory("hdnew").toFile())
        assertTrue(store.add(JSONObject().put("folder", "b").put("title", "b")))
        assertEquals(1, store.entries().size)
    }
}
