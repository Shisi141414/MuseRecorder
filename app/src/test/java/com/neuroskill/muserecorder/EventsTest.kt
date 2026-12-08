package com.neuroskill.muserecorder

import com.neuroskill.muserecorder.core.EventRecord
import com.neuroskill.muserecorder.core.EventTracker
import com.neuroskill.muserecorder.core.parseCsvLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EventsTest {

    @Test
    fun `select arms only, start begins, end keeps the event selected`() {
        var clock = 1000L
        val closed = ArrayList<EventRecord>()
        val t = EventTracker(clock = { clock }, onClosed = { closed.add(it) })
        assertNull(t.active.value)

        t.select("闭眼静息")       // 仅已选，不开启
        assertEquals("闭眼静息", t.selectedName.value)
        assertEquals("闭眼静息", t.currentName)
        assertNull(t.active.value)

        clock = 2000
        t.start()                  // 点「开始」才开启
        assertEquals("闭眼静息" to 2000L, t.active.value)
        assertEquals("闭眼静息", t.selectedName.value)

        clock = 61000
        t.select("心算任务")       // 没在记录时换选：自动结束上一个，新的只是已选
        assertEquals(1, closed.size)
        assertEquals("闭眼静息", closed[0].name)
        assertEquals(2000L, closed[0].startMs)
        assertEquals(61000L, closed[0].endMs)
        assertEquals("心算任务", t.selectedName.value)
        assertNull(t.active.value)

        clock = 70000
        t.start()
        clock = 90000
        t.closeCurrent()           // 结束 → 保持已选，不用回列表重选
        assertEquals(2, closed.size)
        assertEquals(90000L, closed[1].endMs)
        assertNull(t.active.value)
        assertEquals("心算任务", t.selectedName.value)
        assertEquals("心算任务", t.currentName)

        clock = 95000
        t.start()                  // 再点「开始」：是新的一段，不是接着旧的
        assertEquals("心算任务" to 95000L, t.active.value)
        assertEquals(2000L, closed[0].startMs)   // 已落盘的记录不受影响
    }

    @Test
    fun `while recording, the selected event starts at once and switching ends the previous one`() {
        var clock = 0L
        var recording = false
        val closed = ArrayList<EventRecord>()
        val t = EventTracker(clock = { clock }, onClosed = { closed.add(it) }, isRecording = { recording })

        t.select("闭眼静息")       // 还没记录：只是已选
        assertNull(t.active.value)

        recording = true          // 脑电记录开始：已选的事件自动开始
        t.start()
        assertEquals("闭眼静息" to 0L, t.active.value)
        assertEquals("闭眼静息", t.selectedName.value)

        clock = 30000
        t.select("心算任务")       // 记录中换事件：上一个结束，新的立刻开始
        assertEquals(1, closed.size)
        assertEquals("闭眼静息", closed[0].name)
        assertEquals(30000L, closed[0].endMs)
        assertEquals("心算任务" to 30000L, t.active.value)

        clock = 40000
        t.select("心算任务")       // 点的就是当前事件：不重新计时
        assertEquals("心算任务" to 30000L, t.active.value)
        assertEquals(1, closed.size)

        clock = 45000
        t.closeCurrent()          // 脑电记录停止：事件结束并保持已选
        recording = false
        assertEquals(2, closed.size)
        assertEquals(15000L, closed[1].endMs - closed[1].startMs)
        assertNull(t.active.value)
        assertEquals("心算任务", t.selectedName.value)

        clock = 50000
        t.select("阅读")           // 记录已经停了：只是已选
        assertNull(t.active.value)
        assertEquals("阅读", t.selectedName.value)
    }

    @Test
    fun `start without a selected event does nothing`() {
        var recording = false
        val closed = ArrayList<EventRecord>()
        val t = EventTracker(clock = { 0L }, onClosed = { closed.add(it) }, isRecording = { recording })

        recording = true
        t.start()                  // 没选事件就开始脑电记录：事件面板不动
        assertNull(t.active.value)
        assertNull(t.selectedName.value)
        assertTrue(closed.isEmpty())
    }

    @Test
    fun `note attaches to ongoing event only`() {
        var clock = 10L
        val closed = ArrayList<EventRecord>()
        val t = EventTracker(clock = { clock }, onClosed = { closed.add(it) })
        t.setNote("ignored")         // 无进行中事件 → 忽略
        assertEquals("", t.activeNote.value)
        t.select("任务A")
        t.start()
        t.setNote("第 3 组, 含逗号")
        clock = 6010
        t.closeCurrent()
        assertEquals("第 3 组, 含逗号", closed[0].note)
        assertEquals("", t.activeNote.value)   // 备注不带到下一段
        t.start()
        assertEquals("", t.activeNote.value)
    }

    @Test
    fun `csv parse handles quotes and commas`() {
        val cols = parseCsvLine("\"闭眼,静息\",2026-11-21 10:02:14.320,2026-11-21 10:07:31.105,316.8,\"备注含\"\"引号\"\",逗号\"")
        assertEquals(5, cols.size)
        assertEquals("闭眼,静息", cols[0])
        assertEquals("2026-11-21 10:02:14.320", cols[1])
        assertEquals("备注含\"引号\",逗号", cols[4])
    }
}
