package com.neuroskill.muserecorder

import com.neuroskill.muserecorder.ble.LinkEnd
import com.neuroskill.muserecorder.ble.LinkStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class LinkStatusTest {

    @Test
    fun `system codes map to who closed the link`() {
        assertEquals(LinkEnd.APP, LinkStatus.classify(0))               // 本 App 发起的断开
        assertEquals(LinkEnd.APP, LinkStatus.classify(LinkStatus.NO_CALLBACK))
        assertEquals(LinkEnd.SIGNAL_LOST, LinkStatus.classify(8))       // 监督超时
        assertEquals(LinkEnd.SIGNAL_LOST, LinkStatus.classify(147))     // 安卓 15+ 的连接超时
        assertEquals(LinkEnd.HEADBAND, LinkStatus.classify(19))         // 头环主动断开
        assertEquals(LinkEnd.PHONE, LinkStatus.classify(22))            // 手机一侧断开
        assertEquals(LinkEnd.FAILED, LinkStatus.classify(62))           // 连接建立失败
        assertEquals(LinkEnd.SYSTEM, LinkStatus.classify(133))
        assertEquals(LinkEnd.SYSTEM, LinkStatus.classify(257))
    }

    @Test
    fun `unknown codes are treated as system errors, never as a clean close`() {
        assertEquals(LinkEnd.SYSTEM, LinkStatus.classify(5))
        assertEquals(LinkEnd.SYSTEM, LinkStatus.classify(34))
        assertEquals(LinkEnd.SYSTEM, LinkStatus.classify(59))
        assertEquals(LinkEnd.SYSTEM, LinkStatus.classify(-1))
    }
}
