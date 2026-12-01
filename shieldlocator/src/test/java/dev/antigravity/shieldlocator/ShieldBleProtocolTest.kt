package dev.antigravity.shieldlocator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShieldBleProtocolTest {

    @Test
    fun buildIdentifyPacket_startBeep_hasExpectedFrame() {
        val pkt = ShieldBleProtocol.buildIdentifyPacket(startBeep = true, txId = 1)
        assertEquals(20, pkt.size)
        assertEquals(0x45.toByte(), pkt[0])
        assertEquals(1.toByte(), pkt[1])
        assertEquals(0x00.toByte(), pkt[2])
        for (i in 3 until pkt.size) {
            assertEquals(0x00.toByte(), pkt[i])
        }
    }

    @Test
    fun buildIdentifyPacket_stopBeep_hasExpectedFrame() {
        val pkt = ShieldBleProtocol.buildIdentifyPacket(startBeep = false, txId = 2)
        assertEquals(20, pkt.size)
        assertEquals(0x45.toByte(), pkt[0])
        assertEquals(2.toByte(), pkt[1])
        assertEquals(0x01.toByte(), pkt[2])
        for (i in 3 until pkt.size) {
            assertEquals(0x00.toByte(), pkt[i])
        }
    }

    @Test
    fun matchesShieldRemoteName_detectsShieldAccessories() {
        assertTrue(ShieldBleProtocol.matchesShieldRemoteName("NVIDIA SHIELD Remote"))
        assertTrue(ShieldBleProtocol.matchesShieldRemoteName("SHIELD"))
        assertTrue(ShieldBleProtocol.matchesShieldRemoteName("NVIDIA Controller v02.00"))
        assertFalse(ShieldBleProtocol.matchesShieldRemoteName("Chromecast Remote"))
        assertFalse(ShieldBleProtocol.matchesShieldRemoteName(null))
    }
}
