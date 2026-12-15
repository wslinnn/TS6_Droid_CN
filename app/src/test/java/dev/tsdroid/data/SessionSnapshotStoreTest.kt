package dev.tsdroid.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SessionSnapshotStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val initial = SessionSnapshot("server", "name", "secret", 3L, 100L)
    private val warnings = ArrayList<String>()

    /** A new instance each time, as a new process or another component would build one. */
    private fun store() = SessionSnapshotStore(folder.root) { message, _ -> warnings.add(message) }

    private fun files() = folder.root.listFiles()!!.map { it.name }.toSet()

    @Test
    fun `nothing is stored until a session says so`() {
        assertFalse(store().exists())
        assertNull(store().load())
    }

    @Test
    fun `a channel change is on disk for the next process`() {
        assertTrue(store().save(initial))
        val moved = initial.copy(channelId = 7L)
        assertTrue(store().save(moved))

        assertEquals(moved, store().load())
        // Only the snapshot is left behind, not the file it was written through
        assertEquals(setOf("session_snapshot.txt"), files())
    }

    @Test
    fun `a write that a disconnect overtakes does not bring the session back`() {
        val store = store()
        assertTrue(store.save(initial))
        var checks = 0

        // The disconnect lands while the replacement is being written
        assertFalse(store.save(initial.copy(channelId = 9L)) { ++checks == 1 })

        assertEquals(initial, store.load())
        assertEquals(setOf("session_snapshot.txt"), files())
    }

    @Test
    fun `a write that was refused from the start touches nothing`() {
        assertFalse(store().save(initial) { false })

        assertNull(store().load())
        assertTrue(files().isEmpty())
    }

    @Test
    fun `clearing removes the snapshot and a leftover temporary file`() {
        val store = store()
        assertTrue(store.save(initial))
        File(folder.root, "session_snapshot.txt.tmp").writeText("half of something")

        store.clear()

        assertFalse(store.exists())
        assertNull(store.load())
        assertTrue(files().isEmpty())
    }

    @Test
    fun `a half-written snapshot is not restored and is dropped`() {
        File(folder.root, "session_snapshot.txt").writeText("version=1\naddress=server\nnick")

        assertNull(store().load())
        assertFalse(store().exists())
        assertEquals(1, warnings.size)
    }
}
