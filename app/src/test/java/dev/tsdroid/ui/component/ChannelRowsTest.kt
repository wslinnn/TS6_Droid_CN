package dev.tsdroid.ui.component

import dev.tslib.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelRowsTest {

    private fun channel(
        id: Long,
        parent: Long,
        name: String,
        order: Long = 0L,
    ) = Channel(
        id, parent, name, "", "", order,
        true, false, false, false,
        0, 0, -1, -1, 0, 0L, 0L,
        false,
    )

    @Test
    fun `an empty list has no rows`() {
        assertTrue(channelRows(emptyList(), emptySet()).isEmpty())
    }

    @Test
    fun `children follow their parent, indented one level deeper`() {
        val rows = channelRows(
            listOf(
                channel(1, 0, "root"),
                channel(2, 1, "child"),
                channel(3, 2, "grandchild"),
                channel(4, 0, "other root", order = 1),
            ),
            collapsed = emptySet(),
        )

        assertEquals(listOf("root", "child", "grandchild", "other root"), rows.map { it.channel.name })
        assertEquals(listOf(0, 1, 2, 0), rows.map { it.depth })
        assertEquals(listOf(true, true, false, false), rows.map { it.expandable })
    }

    @Test
    fun `siblings follow the order chain rather than the list order`() {
        val rows = channelRows(
            listOf(
                // `order` is the predecessor's id: first → second (after first) → third (after second)
                channel(30, 0, "third", order = 20),
                channel(10, 0, "first", order = 0),
                channel(20, 0, "second", order = 10),
            ),
            collapsed = emptySet(),
        )

        assertEquals(listOf("first", "second", "third"), rows.map { it.channel.name })
    }

    @Test
    fun `a collapsed parent keeps its row and hides its whole subtree`() {
        val channels = listOf(
            channel(1, 0, "root"),
            channel(2, 1, "child"),
            channel(3, 2, "grandchild"),
            channel(5, 1, "sibling of child", order = 2),
        )

        val rows = channelRows(channels, collapsed = setOf(1L))

        assertEquals(listOf("root"), rows.map { it.channel.name })
        assertEquals(listOf(true), rows.map { it.expandable })
    }

    @Test
    fun `collapsing deeper only hides that subtree`() {
        val channels = listOf(
            channel(1, 0, "root"),
            channel(2, 1, "child", order = 0),
            channel(3, 2, "grandchild"),
            channel(4, 1, "child two", order = 2),
        )

        val rows = channelRows(channels, collapsed = setOf(2L))

        assertEquals(listOf("root", "child", "child two"), rows.map { it.channel.name })
        assertEquals(listOf(0, 1, 1), rows.map { it.depth })
    }

    @Test
    fun `a child whose parent is missing still shows, as a root`() {
        // The roster can arrive before the parent does; hiding the orphan would hide the channel entirely
        val rows = channelRows(listOf(channel(2, 99, "orphan")), emptySet())
        assertEquals(listOf("orphan"), rows.map { it.channel.name })
        assertEquals(0, rows[0].depth)
    }
}
