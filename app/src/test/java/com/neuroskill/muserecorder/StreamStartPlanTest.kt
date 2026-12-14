package com.neuroskill.muserecorder

import com.neuroskill.muserecorder.ble.Protocol
import com.neuroskill.muserecorder.ble.StreamStartPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamStartPlanTest {

    @Test
    fun handshakeRespectsProtocolAndLightOff() {
        assertEquals(listOf("v6", "s"), StreamStartPlan.handshake(Protocol.ATHENA, lightOff = false).map { it.cmd })
        assertEquals(listOf("L0", "v6", "s"), StreamStartPlan.handshake(Protocol.ATHENA, lightOff = true).map { it.cmd })
        assertEquals(listOf("v1", "s"), StreamStartPlan.handshake(Protocol.LEGACY, lightOff = false).map { it.cmd })
        assertEquals(listOf("L0", "v1", "s"), StreamStartPlan.handshake(Protocol.LEGACY, lightOff = true).map { it.cmd })
    }

    @Test
    fun athenaStandardIncludesStatusAfterPresetAndNeverSendsKeepAlive() {
        val list = StreamStartPlan.strategies(Protocol.ATHENA, "p1041", lowLatency = true)
        assertEquals(4, list.size)

        val std = list[0]
        assertEquals(StreamStartPlan.ID_STANDARD, std.id)
        assertEquals(listOf("h", "p1041", "s", "dc001", "dc001", "L1", "s"), std.steps.map { it.cmd })
        assertTrue(std.steps.last().openData)
        assertEquals(1, std.steps.count { it.openData })

        val noLl = StreamStartPlan.strategies(Protocol.ATHENA, "p1041", lowLatency = false)[0]
        assertEquals(listOf("h", "p1041", "s", "dc001", "dc001", "s"), noLl.steps.map { it.cmd })

        // Athena 上不发送仅用于 legacy 的 k
        for (s in list) {
            assertFalse(s.steps.any { it.cmd == "k" })
            assertFalse(s.resumeSteps.any { it.cmd == "k" })
            assertEquals(1, s.steps.count { it.openData })
            assertTrue(s.resumeSteps.isNotEmpty())
        }
    }

    @Test
    fun athenaFallbacksCoverTwoStagePrimeAltPresetAndBasic() {
        val list = StreamStartPlan.strategies(Protocol.ATHENA, "p1041", lowLatency = true)
        val prime = list[1]
        assertEquals(StreamStartPlan.ID_PRIME_PRESET, prime.id)
        assertEquals(
            listOf("h", "p21", "s", "dc001", "L1", "h", "p1041", "s", "dc001", "L1"),
            prime.steps.map { it.cmd },
        )
        assertEquals("dc001", prime.steps.first { it.openData }.cmd)
        assertEquals(8, prime.steps.indexOfFirst { it.openData })
        assertEquals(listOf("dc001", "L1"), prime.resumeSteps.map { it.cmd })

        val alt = list[2]
        assertEquals(StreamStartPlan.ID_PRIME_ALT, alt.id)
        assertEquals("p1035", alt.preset)
        assertTrue(alt.steps.any { it.cmd == "p1035" })

        val altWhenP1035 = StreamStartPlan.strategies(Protocol.ATHENA, "p1035", lowLatency = true)[2]
        assertEquals("p1034", altWhenP1035.preset)

        val basic = list[3]
        assertEquals(StreamStartPlan.ID_BASIC_P21, basic.id)
        assertEquals(listOf("h", "p21", "s", "dc001", "dc001"), basic.steps.map { it.cmd })
        assertFalse(basic.steps.any { it.cmd == "L1" })
    }

    @Test
    fun legacyStrategiesCoverMuseSPresetsV2DirectAndDc001() {
        val list = StreamStartPlan.strategies(Protocol.LEGACY, "p51", lowLatency = true)
        assertEquals(5, list.size)
        assertEquals(listOf("h", "p51", "s", "d"), list[0].steps.map { it.cmd })
        assertEquals(listOf("h", "v2", "p50", "s", "d", "k"), list[1].steps.map { it.cmd })
        assertEquals(listOf("h", "p61", "s", "d"), list[2].steps.map { it.cmd })
        assertEquals(listOf("p21", "d", "k"), list[3].steps.map { it.cmd })
        assertEquals(listOf("h", "p51", "s", "dc001", "L1", "dc001", "L1"), list[4].steps.map { it.cmd })
        assertEquals(listOf(false, false, false, false, true, true, true), list[4].steps.map { it.onlyIfNoData })
        for (s in list) {
            assertEquals(1, s.steps.count { it.openData })
            assertTrue(s.resumeSteps.isNotEmpty())
        }

        val forP50 = StreamStartPlan.strategies(Protocol.LEGACY, "p50", lowLatency = true)
        assertEquals("p51", forP50[1].preset)
        val forP61 = StreamStartPlan.strategies(Protocol.LEGACY, "p61", lowLatency = true)
        assertEquals("p60", forP61[2].preset)
    }

    @Test
    fun legacyMuseSFirmware2xPrefersDc001() {
        assertTrue(StreamStartPlan.shouldPreferLegacyDc001(isLegacyMuseS = true, firmware = "2.3.8"))
        assertTrue(StreamStartPlan.shouldPreferLegacyDc001(isLegacyMuseS = true, firmware = "3.0.1"))
        assertFalse(StreamStartPlan.shouldPreferLegacyDc001(isLegacyMuseS = true, firmware = "1.0.1"))
        assertFalse(StreamStartPlan.shouldPreferLegacyDc001(isLegacyMuseS = true, firmware = "0000"))
        assertFalse(StreamStartPlan.shouldPreferLegacyDc001(isLegacyMuseS = true, firmware = null))
        assertFalse(StreamStartPlan.shouldPreferLegacyDc001(isLegacyMuseS = false, firmware = "2.3.8"))
    }

    @Test
    fun orderedMovesPreferredFirstAndKeepsAllFallbacks() {
        val base = StreamStartPlan.strategies(Protocol.ATHENA, "p1041", lowLatency = true)
        assertEquals(base.map { it.id }, StreamStartPlan.ordered(base, null).map { it.id })
        assertEquals(base.map { it.id }, StreamStartPlan.ordered(base, "nonexistent").map { it.id })
        assertEquals(base.map { it.id }, StreamStartPlan.ordered(base, StreamStartPlan.ID_STANDARD).map { it.id })

        val reordered = StreamStartPlan.ordered(base, StreamStartPlan.ID_PRIME_ALT)
        assertEquals(
            listOf(
                StreamStartPlan.ID_PRIME_ALT,
                StreamStartPlan.ID_STANDARD,
                StreamStartPlan.ID_PRIME_PRESET,
                StreamStartPlan.ID_BASIC_P21,
            ),
            reordered.map { it.id },
        )
    }
}
