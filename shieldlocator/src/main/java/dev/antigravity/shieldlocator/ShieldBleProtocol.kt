package dev.antigravity.shieldlocator

import java.util.Locale

/** Pure JVM protocol helpers for the NVIDIA SHIELD Remote BLE GATT locator protocol. */
object ShieldBleProtocol {
    const val IN_CHAR_UUID = "00002000-b89b-11e5-9912-ba0be0483c18"
    const val OUT_CHAR_UUID = "00002001-b89b-11e5-9912-ba0be0483c18"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"
    const val CMD_IDENTIFY: Byte = 0x45
    const val PACKET_LEN = 20

    /**
     * Builds the 20-byte `Bt_Ops` GATT payload (HID report ID stripped) for `CMD_IDENTIFY` (0x45).
     * `startBeep = true` -> byte[2] = 0x00; `startBeep = false` -> byte[2] = 0x01.
     */
    fun buildIdentifyPacket(startBeep: Boolean, txId: Byte): ByteArray {
        return ByteArray(PACKET_LEN).apply {
            this[0] = CMD_IDENTIFY
            this[1] = txId
            this[2] = if (startBeep) 0x00 else 0x01
        }
    }

    /** Returns true if a bonded Bluetooth device name identifies an NVIDIA SHIELD remote/controller. */
    fun matchesShieldRemoteName(name: String?): Boolean {
        val norm = name?.trim()?.lowercase(Locale.US) ?: return false
        return norm == "shield" ||
            norm.contains("shield remote") ||
            norm.contains("nvidia shield") ||
            norm.contains("nvidia controller")
    }
}
