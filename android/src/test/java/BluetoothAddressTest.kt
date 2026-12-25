package com.astralsight.astrobox.plugin.btclassic_spp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class BluetoothAddressTest {
    @Test
    fun normalizesMacAddressesAndPreservesFullUuids() {
        assertEquals("AA:BB:CC:DD:EE:FF", normalizeBluetoothAddress("aa-bb-cc-dd-ee-ff"))
        assertEquals("AA:BB:CC:DD:EE:FF", normalizeBluetoothAddress("  aabbccddeeff "))
        assertEquals("AA:BB:CC:DD:EE:FF", normalizeBluetoothAddress("bt://1122-aa:bb:cc:dd:ee:ff"))
        assertEquals("", normalizeBluetoothAddress("   "))

        val uuid = "12345678-1234-1234-1234-aabbccddeeff"
        assertEquals(uuid.uppercase(), normalizeBluetoothAddress(uuid))
    }

    @Test
    fun validatesStandardMacAddresses() {
        assertTrue(isValidMacAddress("AA:BB:CC:DD:EE:FF"))
        assertTrue(isValidMacAddress("aa-bb-cc-dd-ee-ff"))
        assertFalse(isValidMacAddress("00:00:00:00:00:00"))
        assertFalse(isValidMacAddress("12345678-1234-1234-1234-aabbccddeeff"))
        assertFalse(isValidMacAddress("virtual-watch-1"))
        assertFalse(isValidMacAddress(""))
    }

    @Test
    fun sanitizesAndDeduplicatesFallbackChannels() {
        assertEquals(listOf(5, 1), sanitizeFallbackChannels(emptyList()))
        assertEquals(listOf(5, 1), sanitizeFallbackChannels(listOf(0, -1, 31, 99)))
        assertEquals(listOf(7, 3, 5), sanitizeFallbackChannels(listOf(7, 0, 3, 7, 5, 31)))
    }

    @Test
    fun ordersSppCandidatesInsecureBeforeSecureForSdpAndFallback() {
        val sppUuid = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
        val candidates = buildSppCandidates(sppUuid, listOf(5, 1, 5, 0))

        assertEquals(6, candidates.size)
        assertEquals(SppConnectCandidate.SdpUuid(sppUuid, RfcommSecurity.INSECURE, 6_000L), candidates[0])
        assertEquals(SppConnectCandidate.SdpUuid(sppUuid, RfcommSecurity.SECURE, 6_000L), candidates[1])
        assertEquals(SppConnectCandidate.FallbackChannel(5, RfcommSecurity.INSECURE, 8_000L), candidates[2])
        assertEquals(SppConnectCandidate.FallbackChannel(5, RfcommSecurity.SECURE, 8_000L), candidates[3])
        assertEquals(SppConnectCandidate.FallbackChannel(1, RfcommSecurity.INSECURE, 6_000L), candidates[4])
        assertEquals(SppConnectCandidate.FallbackChannel(1, RfcommSecurity.SECURE, 6_000L), candidates[5])
    }

    @Test
    fun parsesVivoManufacturerDataAndRejectsMalformedPayloads() {
        val payload = byteArrayOf(
            0x00, 0x03, 0x11, 0x00, 0x34, 0x12,
            0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(), 0xD4.toByte(), 0xE5.toByte(), 0xF6.toByte(),
        )
        val info = parseVivoManufacturerData(payload)
        assertNotNull(info)
        assertEquals(3, info!!.protocolVersion)
        assertEquals(0x0011, info.mask)
        assertEquals(0x1234, info.productId)
        assertEquals("A1:B2:C3:D4:E5:F6", info.mac)

        assertNull(parseVivoManufacturerData(null))
        assertNull(parseVivoManufacturerData(byteArrayOf(0, 1, 2)))
        assertNull(parseVivoManufacturerData(byteArrayOf(1, 0, 0, 0, 0, 0, 1, 2, 3, 4, 5, 6)))
        assertNull(parseVivoManufacturerData(ByteArray(12)))
    }

    @Test
    fun extractsXiaomiAndVivoCharacteristics() {
        val xiaomi = extractBleCharacteristics(TestBleServices.xiaomiServices())
        assertNotNull(xiaomi)
        assertEquals(TestBleServices.XIAOMI_RECV_UUID, xiaomi!!.notify.uuid)
        assertEquals(TestBleServices.XIAOMI_SENT_UUID, xiaomi.write.uuid)
        assertEquals(TestBleServices.XIAOMI_PROBE_UUID, xiaomi.probe?.uuid)

        val vivo = extractBleCharacteristics(TestBleServices.vivoServices())
        assertNotNull(vivo)
        assertEquals(TestBleServices.VIVO_RECV_UUID, vivo!!.notify.uuid)
        assertEquals(TestBleServices.VIVO_SENT_UUID, vivo.write.uuid)
        assertNull(vivo.probe)

        assertNull(extractBleCharacteristics(emptyList()))
    }
}
