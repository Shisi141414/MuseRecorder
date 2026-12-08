package com.neuroskill.muserecorder

import com.neuroskill.muserecorder.ble.ReconnectPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectPolicyTest {

    @Test
    fun `retries come quickly at first, then slow down and cap at 15 s`() {
        assertEquals(1000L, ReconnectPolicy.backoffMs(1))
        assertEquals(2000L, ReconnectPolicy.backoffMs(2))
        assertEquals(3000L, ReconnectPolicy.backoffMs(3))
        assertEquals(5000L, ReconnectPolicy.backoffMs(4))
        assertEquals(8000L, ReconnectPolicy.backoffMs(5))
        assertEquals(12000L, ReconnectPolicy.backoffMs(6))
        assertEquals(15000L, ReconnectPolicy.backoffMs(7))
        assertEquals(15000L, ReconnectPolicy.backoffMs(50))
        // 越界下标不能崩
        assertEquals(1000L, ReconnectPolicy.backoffMs(0))
    }

    @Test
    fun `backoff never decreases`() {
        var prev = 0L
        for (retry in 1..40) {
            val v = ReconnectPolicy.backoffMs(retry)
            assertTrue(v >= prev)
            prev = v
        }
    }

    @Test
    fun `the first five minutes are an active search, after that it waits passively`() {
        // 头环断开约 5 分钟后会自动关机：这段时间内必须积极重连
        assertFalse(ReconnectPolicy.isPassive(0))
        assertFalse(ReconnectPolicy.isPassive(4 * 60 * 1000L))
        assertFalse(ReconnectPolicy.isPassive(ReconnectPolicy.ACTIVE_WINDOW_MS - 1))
        assertTrue(ReconnectPolicy.isPassive(ReconnectPolicy.ACTIVE_WINDOW_MS))
        assertTrue(ReconnectPolicy.isPassive(ReconnectPolicy.ACTIVE_WINDOW_MS + 1))
        assertEquals(5 * 60 * 1000L, ReconnectPolicy.ACTIVE_WINDOW_MS)
    }

    @Test
    fun `passive wake-ups are more frequent while recording`() {
        assertEquals(30_000L, ReconnectPolicy.rearmMs(recording = true))
        assertEquals(90_000L, ReconnectPolicy.rearmMs(recording = false))
    }

    @Test
    fun `a direct connect waits longer when the headband was just seen`() {
        assertTrue(ReconnectPolicy.connectWaitMs(seen = true) > ReconnectPolicy.connectWaitMs(seen = false))
        assertEquals(20_000L, ReconnectPolicy.connectWaitMs(seen = true))
        assertEquals(12_000L, ReconnectPolicy.connectWaitMs(seen = false))
    }

    @Test
    fun `the probe is short and the stuck hint needs three misses`() {
        assertEquals(3000L, ReconnectPolicy.PROBE_MS)
        assertEquals(3, ReconnectPolicy.STUCK_AFTER)
    }
}
