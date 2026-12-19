package com.simplereader.app.parser

import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LargeTxtInputTest {
    @Test
    fun gb18030AndMixedNewlinesArePreservedAcrossBuffers() {
        val source = "第一章 开始\r\n" + "正文继续。\r\n下一段。\r".repeat(22_000) + "末尾。"
        val bytes = source.toByteArray(Charset.forName("GB18030"))
        val loaded = TxtParser.readLargeText(ByteArrayInputStream(bytes), null)
        assertEquals("GB18030", loaded.charsetName)
        assertEquals(source.replace("\r\n", "\n").replace('\r', '\n'), loaded.text)
    }

    @Test
    fun bomAndSplitCrLfStayOneLogicalNewline() {
        val source = "\uFEFF" + "a".repeat(32_766) + "\r\nb\r\r中文"
        val loaded = TxtParser.readLargeText(source.byteInputStream(Charsets.UTF_16LE), "UTF-8")
        assertTrue(loaded.hadBom)
        assertEquals("a".repeat(32_766) + "\nb\n\n中文", loaded.text)
    }
}
