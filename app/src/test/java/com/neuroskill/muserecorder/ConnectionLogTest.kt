package com.neuroskill.muserecorder

import com.neuroskill.muserecorder.ble.LogKind
import com.neuroskill.muserecorder.core.ConnectionLog
import com.neuroskill.muserecorder.core.MuseHub
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ConnectionLogTest {

    @Before
    fun reset() {
        ConnectionLog.clear()
    }

    @After
    fun cleanUp() {
        ConnectionLog.clear()
    }

    private fun line(i: Int, kind: LogKind = LogKind.INFO) =
        MuseHub.LogLine(String.format("%02d:%02d:%02d", i / 3600, (i % 3600) / 60, i % 60), "line $i", kind)

    @Test
    fun `keeps only the newest lines`() {
        for (i in 0 until ConnectionLog.MAX_LINES + 50) ConnectionLog.add(line(i))
        val lines = ConnectionLog.snapshot()
        assertEquals(ConnectionLog.MAX_LINES, lines.size)
        assertEquals("line 50", lines.first().text)                                     // 最旧的被挤掉
        assertEquals("line ${ConnectionLog.MAX_LINES + 49}", lines.last().text)          // 最新的留着
    }

    @Test
    fun `older lines from the previous run come first, new ones keep their order`() {
        ConnectionLog.add(line(10))
        val merged = ConnectionLog.prepend(listOf(line(1), line(2)))
        assertEquals(listOf("line 1", "line 2", "line 10"), merged.map { it.text })
    }

    @Test
    fun `file text survives a round trip`() {
        val lines = listOf(
            line(1, LogKind.OK), line(2, LogKind.WARN), line(3, LogKind.ERROR), line(4, LogKind.INFO),
        )
        val text = ConnectionLog.serialize(lines)
        assertEquals(lines, ConnectionLog.parse(text))
    }

    @Test
    fun `line breaks inside a message cannot corrupt the file`() {
        val text = ConnectionLog.serialize(listOf(MuseHub.LogLine("10:00:00", "a\nb\r\nc", LogKind.ERROR)))
        val parsed = ConnectionLog.parse(text)
        assertEquals(1, parsed.size)
        assertEquals("a b  c", parsed[0].text)
    }

    @Test
    fun `damaged or foreign lines are skipped instead of crashing the restore`() {
        val text = "10:00:00\tOK\tgood one\n\nno tabs here\n10:00:01\tWHATEVER\tunknown kind\n10:00:02\tERROR\tok\n"
        val parsed = ConnectionLog.parse(text)
        assertEquals(3, parsed.size)
        assertEquals("good one", parsed[0].text)
        assertEquals(LogKind.INFO, parsed[1].kind)
        assertEquals("ok", parsed[2].text)
        assertTrue(ConnectionLog.parse("").isEmpty())
    }
}
