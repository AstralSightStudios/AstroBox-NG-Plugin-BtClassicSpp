package com.astralsight.astrobox.plugin.btclassic_spp

import java.util.Locale
import java.util.UUID

object BluetoothConstants {
    const val SPP_UUID_PREFIX = "00001101"
    const val BLE_UUID_KEYWORD_XIAOMI_PRIMARY_SERVICE = "fe95"
    const val BLE_UUID_KEYWORD_XIAOMI_SERVICE = "0050"
    const val BLE_UUID_KEYWORD_XIAOMI_SENT = "005f"
    const val BLE_UUID_KEYWORD_XIAOMI_RECV = "005e"
    const val BLE_UUID_VIVO_SERVICE = "0000276008c211e190730e8ac72e1011"
    const val BLE_UUID_VIVO_SENT = "0000276008c211e190730e8ac72e0011"
    const val BLE_UUID_VIVO_RECV = "0000276008c211e190730e8ac72e0012"
    const val VIVO_MANUFACTURER_ID = 2103
    const val BLE_DEFAULT_MTU = 23
    const val BLE_REQUESTED_MTU = 247
    const val SPP_STREAM_WRITE_HINT = 4 * 1024
    const val SPP_READ_BUFFER_SIZE = 8 * 1024

    val CLIENT_CHARACTERISTIC_CONFIG_UUID: UUID =
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    val ENABLE_NOTIFICATION_VALUE: ByteArray = byteArrayOf(0x01, 0x00)
    val DEFAULT_SPP_FALLBACK_CHANNELS: List<Int> = listOf(5, 1)
}

data class VivoAdvertisementInfo(
    val protocolVersion: Int,
    val mask: Int,
    val productId: Int,
    val mac: String,
)

data class BleCharacteristicMatch(
    val notify: GattCharacteristicRef,
    val write: GattCharacteristicRef,
    val probe: GattCharacteristicRef?,
)

private val STANDARD_MAC_REGEX = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
private val STANDARD_UUID_REGEX =
    Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

internal fun normalizeBluetoothAddress(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    if (STANDARD_UUID_REGEX.matches(trimmed)) {
        return trimmed.uppercase(Locale.US)
    }
    val hex = trimmed.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
    if (hex.length >= 12) {
        return hex.takeLast(12)
            .chunked(2)
            .joinToString(":") { it.uppercase(Locale.US) }
    }
    return trimmed.uppercase(Locale.US)
}

internal fun isValidMacAddress(address: String): Boolean {
    val trimmed = address.trim()
    if (trimmed.isEmpty() || STANDARD_UUID_REGEX.matches(trimmed)) return false
    val normalized = normalizeBluetoothAddress(trimmed)
    return STANDARD_MAC_REGEX.matches(normalized) && normalized != "00:00:00:00:00:00"
}

internal fun sanitizeFallbackChannels(channels: List<Int>): List<Int> {
    val valid = channels.filter { it in 1..30 }.distinct()
    return valid.ifEmpty { BluetoothConstants.DEFAULT_SPP_FALLBACK_CHANNELS }
}

internal fun uuidCompact(uuid: UUID): String =
    uuid.toString().replace("-", "").lowercase(Locale.US)

internal fun uuidContains(uuid: UUID, keyword: String): Boolean =
    uuidCompact(uuid).contains(keyword.lowercase(Locale.US))

internal fun uuidCompactEq(uuid: UUID, expected: String): Boolean =
    uuidCompact(uuid) == expected.lowercase(Locale.US)

internal fun isVivoWatchName(name: String?): Boolean {
    val normalized = name?.trim()?.lowercase(Locale.US) ?: return false
    return normalized.startsWith("vivo watch") || normalized.startsWith("iqoo watch")
}

internal fun parseVivoManufacturerData(data: ByteArray?): VivoAdvertisementInfo? {
    if (data == null || data.size < 12 || data[0].toInt() != 0) return null
    val protocolVersion = data[1].toInt() and 0xff
    val mask = (data[2].toInt() and 0xff) or ((data[3].toInt() and 0xff) shl 8)
    val productId = (data[4].toInt() and 0xff) or ((data[5].toInt() and 0xff) shl 8)
    val macBytes = data.copyOfRange(6, 12)
    if (macBytes.all { it.toInt() == 0 }) return null
    val mac = macBytes.joinToString(":") { "%02X".format(Locale.US, it.toInt() and 0xff) }
    return VivoAdvertisementInfo(
        protocolVersion = protocolVersion,
        mask = mask,
        productId = productId,
        mac = mac,
    )
}

internal fun extractBleCharacteristics(services: List<GattServiceRef>): BleCharacteristicMatch? {
    var recv: GattCharacteristicRef? = null
    var sent: GattCharacteristicRef? = null
    var serviceProbe: GattCharacteristicRef? = null

    for (service in services) {
        val serviceUuid = service.uuid
        val isXiaomi = uuidContains(serviceUuid, BluetoothConstants.BLE_UUID_KEYWORD_XIAOMI_PRIMARY_SERVICE)
        val isVivo = uuidCompactEq(serviceUuid, BluetoothConstants.BLE_UUID_VIVO_SERVICE)
        if (!isXiaomi && !isVivo) continue

        for (characteristic in service.characteristics) {
            val characteristicUuid = characteristic.uuid
            when {
                isXiaomi && uuidContains(characteristicUuid, BluetoothConstants.BLE_UUID_KEYWORD_XIAOMI_RECV) ->
                    recv = characteristic
                isXiaomi && uuidContains(characteristicUuid, BluetoothConstants.BLE_UUID_KEYWORD_XIAOMI_SENT) ->
                    sent = characteristic
                isXiaomi && uuidContains(characteristicUuid, BluetoothConstants.BLE_UUID_KEYWORD_XIAOMI_SERVICE) ->
                    serviceProbe = characteristic
                isVivo && uuidCompactEq(characteristicUuid, BluetoothConstants.BLE_UUID_VIVO_RECV) ->
                    recv = characteristic
                isVivo && uuidCompactEq(characteristicUuid, BluetoothConstants.BLE_UUID_VIVO_SENT) ->
                    sent = characteristic
            }
        }
    }

    return if (recv != null && sent != null) {
        BleCharacteristicMatch(notify = recv, write = sent, probe = serviceProbe)
    } else {
        null
    }
}
