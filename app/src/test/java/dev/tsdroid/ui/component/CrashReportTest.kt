package dev.tsdroid.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashReportTest {

    private val copyLimit = 32 * 1024
    private val gap = "\n\n[…]\n\n"

    @Test
    fun `small reports are kept verbatim, boundary included`() {
        for (text in listOf("thread=main\n异常", "a".repeat(copyLimit))) {
            val report = readCrashReport(text.reader())
            assertFalse(report.shortened)
            assertEquals(text, report.text)
        }
    }

    @Test
    fun `one char over the limit is shortened to head and tail`() {
        val report = readCrashReport(("a".repeat(copyLimit) + "b").reader())
        assertTrue(report.shortened)
        assertTrue(report.text.startsWith("a"))
        assertTrue(report.text.endsWith("b"))
        assertTrue(report.text.length <= copyLimit)
        assertEquals(1, report.text.count { it == 'b' })
    }

    @Test
    fun `long report keeps the exception header and the last cause within the limit`() {
        val header = "thread=main\nStackOverflowError\n"
        val cause = "Caused by: original"
        val report = readCrashReport((header + "重复调用\n".repeat(520_000) + cause).reader())
        assertTrue(report.shortened)
        assertTrue(report.text.startsWith(header))
        assertTrue(report.text.endsWith(cause))
        assertTrue(report.text.length <= copyLimit)
        assertTrue(report.text.contains("[…]"))
    }

    @Test
    fun `truncation never splits a surrogate pair`() {
        val report = readCrashReport(("a" + "😀".repeat(25_000) + "b").reader())
        // 整串能按 UTF-8 往返，说明没有留下半个代理对
        assertEquals(report.text, report.text.toByteArray().decodeToString())
    }

    @Test
    fun `cut points on both sides of a split pair drop the halves`() {
        // 开头恰好停在代理对的高位，结尾恰好从低位开始
        val head = copyLimit / 2
        val tail = copyLimit - head - gap.length
        val text = "a".repeat(head - 1) + "😀" + "c".repeat(5_000) + "😀" + "d".repeat(tail - 1)
        val report = readCrashReport(text.reader())
        assertTrue(report.shortened)
        assertEquals("a".repeat(head - 1) + gap + "d".repeat(tail - 1), report.text)
    }

    @Test
    fun `clipboard refusal is reported and does not replace the text`() {
        val report = readCrashReport("original".reader())
        assertFalse(report.copyTo { throw RuntimeException("TransactionTooLargeException") })
        assertTrue(report.copyTo { assertEquals("original", it) })
    }

    @Test
    fun `a text within the limit is copied as it is`() {
        val lines = (1..500).joinToString("\n") { "12-15 10:00:00.000 I/Tag: line $it" }
        assertTrue(lines.length < copyLimit)

        assertEquals(lines, truncateForClipboard(lines))
        assertEquals("", truncateForClipboard(""))
    }

    @Test
    fun `a text over the limit keeps its first and its last lines`() {
        val first = "I/App: first line"
        val last = "E/App: last line"
        val text = first + "\n" + "D/App: noise\n".repeat(20_000) + last

        val copied = truncateForClipboard(text)

        assertTrue(copied.length <= copyLimit)
        assertTrue(copied.startsWith(first))
        assertTrue(copied.endsWith(last))
        assertTrue(copied.contains("[…]"))
    }
}
