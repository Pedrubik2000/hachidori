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

    @Test fun anEmptyStateNeverEmptiesAListThatHasDictionaries() {
        val dir = Files.createTempDirectory("hdempty").toFile()
        val before = "[{\"folder\":\"a\",\"title\":\"a\",\"enabled\":true}]"
        val list = File(dir, LIST_FILE).apply { writeText(before) }
        val store = DictionaryStore(dir)
        assertNull(store.apply(JSONObject("""{"schemaVersion":1,"groups":[],"revision":2,"dictionaries":[]}""")))
        assertEquals(before, list.readText())
        list.writeText("[]")
        val empty = JSONObject("""{"dictionaries":[]}""")
        assertSame(empty, store.apply(empty))
    }

    @Test fun aListLockedByAnotherProgramIsNotAnEmptyStore() {
        val dir = Files.createTempDirectory("hdlock").toFile()
        val list = File(dir, LIST_FILE).apply { writeText("[{\"folder\":\"a\",\"title\":\"a\"}]") }
        val store = DictionaryStore(dir)
        val held = runCatching { java.nio.channels.FileChannel.open(list.toPath(), java.nio.file.StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_READ) }.getOrNull()
        if (held == null) { println("skipped: this OS has no NOSHARE_READ"); return }
        held.use {
            assertTrue(runCatching { list.readBytes() }.exceptionOrNull() is java.io.FileNotFoundException)
            assertFalse(store.edit { it.clear(); true })
        }
        assertTrue(list.readText().contains("\"a\""))
    }

    @Test fun aServedStoreIsAliveWhileItsListIsUnreadable() {
        val dll = File(System.getProperty("hachidori.dll").orEmpty())
        if (!dll.isFile) { println("skipped: set HACHIDORI_DLL"); return }
        val dir = File(Files.createTempDirectory("hdping").toFile(), "dicts").apply { mkdirs() }
        File(dir, LIST_FILE).writeText("[")
        val http = PcStore(dir, dll).serve(0)
        try {
            assertTrue(PcRemote(http.address.port).alive())
            assertFalse(PcRemote(1).alive())
        } finally { http.stop(0) }
    }

    @Test fun aMissingListIsAnEmptyStore() {
        val store = DictionaryStore(Files.createTempDirectory("hdnew").toFile())
        assertTrue(store.add(JSONObject().put("folder", "b").put("title", "b")))
        assertEquals(1, store.entries().size)
    }
}
