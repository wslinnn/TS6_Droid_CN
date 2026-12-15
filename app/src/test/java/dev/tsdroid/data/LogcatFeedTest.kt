package dev.tsdroid.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LogcatFeedTest {

    private val ownPid = 1234

    private fun header(time: String, pid: Int, level: Char, tag: String, message: String): String =
        "12-15 $time  $pid  5678 $level ${tag.padEnd(8)}: $message"

    @Test
    fun `an entry of our process is parsed into time, level, tag and message`() {
        val entries = LogcatFeed.parse(
            listOf("12-15 09:49:00.123  1234  5678 I TsConnService: Foreground Service Created"),
            ownPid,
        )

        assertEquals(1, entries.size)
        val entry = entries[0]
        assertEquals("12-15 09:49:00.123", entry.timestamp)
        assertEquals('I', entry.level)
        assertEquals("TsConnService", entry.tag)
        assertEquals("Foreground Service Created", entry.message)
    }

    @Test
    fun `a padded tag comes back without its padding`() {
        val entries = LogcatFeed.parse(listOf(header("09:49:00.123", ownPid, 'W', "AppLog", "short tag")), ownPid)
        assertEquals("AppLog", entries[0].tag)

        val native = LogcatFeed.parse(listOf("12-15 09:49:00.123  1234  5678 D tslib_jni: native line"), ownPid)
        assertEquals("tslib_jni", native[0].tag)
        assertEquals("native line", native[0].message)
    }

    @Test
    fun `entries of other processes are dropped`() {
        val entries = LogcatFeed.parse(
            listOf(
                header("09:49:00.000", 9999, 'I', "Other", "not ours"),
                header("09:49:00.123", ownPid, 'I', "Ours", "ours"),
                header("09:49:00.200", 4321, 'E', "Crash", "also not ours"),
            ),
            ownPid,
        )

        assertEquals(listOf("ours"), entries.map { it.message })
    }

    @Test
    fun `continuation lines stay with the entry before them`() {
        val entries = LogcatFeed.parse(
            listOf(
                header("09:49:00.123", 9999, 'I', "Other", "first"),
                "\tat com.example.Other(Other.kt:1)",
                header("09:49:01.000", ownPid, 'W', "TsConnService", "boom"),
                "\tat dev.tsdroid.Service(Service.kt:2)",
                "\tat dev.tsdroid.Main(Main.kt:3)",
                header("09:49:02.000", ownPid, 'I', "Next", "after"),
            ),
            ownPid,
        )

        assertEquals(2, entries.size)
        assertEquals(
            "boom\n\tat dev.tsdroid.Service(Service.kt:2)\n\tat dev.tsdroid.Main(Main.kt:3)",
            entries[0].message,
        )
        assertEquals("after", entries[1].message)
    }

    @Test
    fun `banners and blank lines do not attach to a message`() {
        val entries = LogcatFeed.parse(
            listOf(
                "--------- beginning of main",
                header("09:49:00.123", ownPid, 'I', "First", "one"),
                "",
                "--------- beginning of system",
                header("09:49:01.000", ownPid, 'I', "Second", "two"),
            ),
            ownPid,
        )

        assertEquals(listOf("one", "two"), entries.map { it.message })
    }

    @Test
    fun `a trailing newline in a message is dropped`() {
        val entries = LogcatFeed.parse(
            listOf(header("09:49:00.123", ownPid, 'W', "Tag", "msg"), "\tat stack(1)"),
            ownPid,
        )
        assertEquals("msg\n\tat stack(1)", entries[0].message)
    }

    @Test
    fun `a header without the separator keeps its tag and has no message`() {
        val entries = LogcatFeed.parse(
            listOf("12-15 09:49:00.123  1234  5678 I stray-tag-without-colon"),
            ownPid,
        )

        assertEquals(1, entries.size)
        assertEquals("stray-tag-without-colon", entries[0].tag)
        assertEquals("", entries[0].message)
    }

    @Test
    fun `the rendered line has the shape the ring buffer writes`() {
        val entry = LogcatEntry("12-15 09:49:00.123", 'W', "AppLog", "first\nsecond")
        val rendered = LogcatFeed.render(entry)

        assertEquals("12-15 09:49:00.123 W/AppLog: first\nsecond", rendered)
        // The body is what the ring buffer would have written after its timestamp
        assertEquals("W/AppLog: first\nsecond", LogcatFeed.bodyOf(rendered))
    }

    @Test
    fun `a logcat entry the ring already holds is not shown twice`() {
        val ring = listOf("12-15 09:49:00.123 I/TsConnService: created")
        val logcat = listOf(
            LogcatEntry("12-15 09:49:00.122", 'I', "TsConnService", "created"),
            LogcatEntry("12-15 09:49:00.123", 'D', "tslib_jni", "native line"),
        )

        assertEquals(
            listOf(
                "12-15 09:49:00.123 I/TsConnService: created",
                "12-15 09:49:00.123 D/tslib_jni: native line",
            ),
            LogcatFeed.merge(ring, logcat),
        )
    }

    @Test
    fun `a message repeated as often as the ring holds it is dropped that many times`() {
        val ring = listOf(
            "12-15 09:49:00.100 I/Tag: same",
            "12-15 09:49:00.200 I/Tag: same",
        )
        val logcat = listOf(
            LogcatEntry("12-15 09:49:00.100", 'I', "Tag", "same"),
            LogcatEntry("12-15 09:49:00.200", 'I', "Tag", "same"),
            LogcatEntry("12-15 09:49:00.300", 'I', "Tag", "same"),
        )

        val merged = LogcatFeed.merge(ring, logcat)

        assertEquals(3, merged.size)
        assertEquals("12-15 09:49:00.300 I/Tag: same", merged.last())
    }

    @Test
    fun `mixed sources come out in time order`() {
        val ring = listOf(
            "12-15 09:49:00.500 I/App: captured second",
            "12-15 09:49:02.000 I/App: captured fourth",
        )
        val logcat = listOf(
            LogcatEntry("12-15 09:49:00.100", 'D', "tslib_jni", "native first"),
            LogcatEntry("12-15 09:49:01.000", 'D', "tslib_jni", "native third"),
        )

        assertEquals(
            listOf(
                "12-15 09:49:00.100 D/tslib_jni: native first",
                "12-15 09:49:00.500 I/App: captured second",
                "12-15 09:49:01.000 D/tslib_jni: native third",
                "12-15 09:49:02.000 I/App: captured fourth",
            ),
            LogcatFeed.merge(ring, logcat),
        )
    }

    @Test
    fun `a stack trace the ring captured is not duplicated from logcat`() {
        val body = "W/TsConnService: boom\n\tat dev.tsdroid.Service(Service.kt:2)"
        val ring = listOf("12-15 09:49:00.123 $body")
        val logcat = listOf(LogcatEntry("12-15 09:49:00.123", 'W', "TsConnService", "boom\n\tat dev.tsdroid.Service(Service.kt:2)"))

        assertEquals(ring, LogcatFeed.merge(ring, logcat))
    }

    @Test
    fun `an empty logcat leaves the ring as it is`() {
        val ring = listOf("12-15 09:49:00.500 I/App: only line")
        val merged = LogcatFeed.merge(ring, emptyList())
        assertEquals(ring, merged)
        assertTrue(merged.isNotEmpty())
    }
}
