package dev.tsdroid.data

import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors

/**
 * The file store under the chat history: a read lands behind the writes
 * queued before it, and a file is always replaced whole.
 */
class OrderedFileStoreTest {

    private lateinit var dir: File
    private lateinit var dispatcher: ExecutorCoroutineDispatcher
    private val executor = Executors.newSingleThreadExecutor()
    private val logs = ArrayList<String>()

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("ts6-store").toFile()
        dispatcher = executor.asCoroutineDispatcher()
    }

    @After
    fun tearDown() {
        dispatcher.close()
        dir.deleteRecursively()
    }

    private fun store() = OrderedFileStore(dir, dispatcher) { message, error -> logs.add("$message (${error?.javaClass?.simpleName})") }

    @Test
    fun `a read sees the write handed over before it`() = runBlocking {
        val store = store()
        store.write("a.json") { "first" }

        assertEquals("first", store.read("a.json"))
    }

    @Test
    fun `the last of several writes is what is stored`() = runBlocking {
        val store = store()
        store.write("a.json") { "first" }
        store.write("a.json") { "second" }
        store.write("a.json") { "third" }

        assertEquals("third", store.read("a.json"))
    }

    @Test
    fun `a file is replaced whole and nothing is left next to it`() = runBlocking {
        val store = store()
        store.write("a.json") { "first" }
        store.write("a.json") { "second" }
        store.flushBlocking()

        assertEquals(listOf("a.json"), dir.list()!!.toList())
        assertEquals("second", File(dir, "a.json").readText())
    }

    @Test
    fun `a write also creates the folder it belongs to`() = runBlocking {
        val nested = File(dir, "messages")
        val store = OrderedFileStore(nested, dispatcher) { _, _ -> }

        store.write("a.json") { "in a new folder" }

        assertEquals("in a new folder", store.read("a.json"))
    }

    @Test
    fun `nothing stored yet reads as nothing`() = runBlocking {
        assertNull(store().read("missing.json"))
    }

    @Test
    fun `a write that cannot land keeps what was there and leaves no half file`() = runBlocking {
        val store = store()
        store.write("kept.json") { "first" }
        // The place of the file is taken by a folder: the move cannot replace it
        File(dir, "taken.json").mkdirs()

        store.write("taken.json") { "content" }
        store.flushBlocking()

        assertEquals(1, logs.size)
        assertTrue(logs.single().startsWith("Failed to store taken.json"))
        assertEquals(setOf("kept.json", "taken.json"), dir.list()!!.toSet())
        assertEquals("first", store.read("kept.json"))
    }

    @Test
    fun `a write whose content cannot be built fails alone`() = runBlocking {
        val store = store()

        store.write("bad.json") { throw IllegalStateException("cannot serialize") }
        store.write("good.json") { "kept" }

        assertEquals("kept", store.read("good.json"))
        assertNull(store.read("bad.json"))
        assertEquals(listOf("Failed to store bad.json (IllegalStateException)"), logs)
    }
}
