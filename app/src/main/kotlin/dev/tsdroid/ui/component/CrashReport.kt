package dev.tsdroid.ui.component

import java.io.Reader

// 剪贴板内容经 Binder 事务传输，上限约 1MB 且要与事务自身的元数据共用，
// 多兆字节的堆栈必须先截断再复制。
private const val COPY_LIMIT = 32 * 1024
private const val GAP = "\n\n[…]\n\n"

/** 一份崩溃报告：[shortened] 为真表示 [text] 只保留了原文的首尾。 */
internal data class CrashReport(val text: String, val shortened: Boolean) {
    /** 写入失败返回 false 而不向上抛：剪贴板拒绝内容不该让浮层再崩一次。 */
    fun copyTo(write: (String) -> Unit): Boolean = try {
        write(text)
        true
    } catch (_: Exception) {
        // ClipboardManager 可能把 TransactionTooLargeException 包在 RuntimeException 里
        false
    }
}

/**
 * 任意一段要进剪贴板的文本：超过上限时保留首尾、中间省略，不超长则原样返回。
 * 与崩溃报告同一条上限、同一套截断，日志页的整份日志同样经 Binder 事务传输。
 */
internal fun truncateForClipboard(text: String): String = readCrashReport(text.reader()).text

/**
 * 读取整份崩溃报告，超过上限时保留开头与结尾、中间以省略号相接。
 * 开头是异常头，结尾通常是最后一个 Caused by（根因所在），两处都要留。
 */
internal fun readCrashReport(reader: Reader): CrashReport {
    val head = COPY_LIMIT / 2
    val tail = COPY_LIMIT - head - GAP.length
    val buffer = CharArray(4096)
    val text = StringBuilder()
    var shortened = false
    while (true) {
        val count = reader.read(buffer)
        if (count < 0) break
        text.append(buffer, 0, count)
        if (text.length > COPY_LIMIT) {
            shortened = true
            text.delete(head, text.length - tail)
        }
    }
    if (!shortened) return CrashReport(text.toString(), false)
    // 截断点落在代理对中间时，把留下的半个字符一并换成省略号
    val start = if (text[head - 1].isHighSurrogate()) head - 1 else head
    val end = if (text[head].isLowSurrogate()) head + 1 else head
    return CrashReport(text.replace(start, end, GAP).toString(), true)
}
