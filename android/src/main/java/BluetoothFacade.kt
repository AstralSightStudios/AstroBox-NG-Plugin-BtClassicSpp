package com.astralsight.astrobox.plugin.btclassic_spp

import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

data class BluetoothDeviceInfo(
    val name: String?,
    val address: String,
)

interface TransportSocket {
    val isConnected: Boolean
    fun connect()
    val inputStream: InputStream
    val outputStream: OutputStream
    fun close()
}

data class GattDescriptorRef(
    val uuid: UUID,
)

data class GattCharacteristicRef(
    val uuid: UUID,
    val descriptors: List<GattDescriptorRef> = emptyList(),
)

data class GattServiceRef(
    val uuid: UUID,
    val characteristics: List<GattCharacteristicRef> = emptyList(),
)

sealed class GattCallbackEvent {
    abstract val gatt: GattClient

    data class ConnectionStateChanged(
        override val gatt: GattClient,
        val status: Int,
        val connected: Boolean,
    ) : GattCallbackEvent()

    data class MtuChanged(
        override val gatt: GattClient,
        val mtu: Int,
        val status: Int,
    ) : GattCallbackEvent()

    data class ServicesDiscovered(
        override val gatt: GattClient,
        val status: Int,
    ) : GattCallbackEvent()

    data class DescriptorWrite(
        override val gatt: GattClient,
        val descriptorUuid: UUID,
        val status: Int,
    ) : GattCallbackEvent()

    data class CharacteristicRead(
        override val gatt: GattClient,
        val characteristicUuid: UUID,
        val value: ByteArray,
        val status: Int,
    ) : GattCallbackEvent()

    data class CharacteristicWrite(
        override val gatt: GattClient,
        val characteristicUuid: UUID,
        val status: Int,
    ) : GattCallbackEvent()

    data class CharacteristicChanged(
        override val gatt: GattClient,
        val characteristicUuid: UUID,
        val value: ByteArray,
    ) : GattCallbackEvent()
}

interface GattClient {
    fun requestMtu(mtu: Int): Boolean
    fun discoverServices(): Boolean
    fun services(): List<GattServiceRef>
    fun setCharacteristicNotification(characteristicUuid: UUID, enable: Boolean): Boolean
    fun writeDescriptor(characteristicUuid: UUID, descriptorUuid: UUID, value: ByteArray): Boolean
    fun readCharacteristic(characteristicUuid: UUID): Boolean
    fun writeCharacteristicNoResponse(characteristicUuid: UUID, data: ByteArray): Boolean
    fun disconnect()
    fun close()
}

interface RemoteBluetoothDevice {
    val address: String
    val name: String?
    val bondState: Int
    fun createBond(): Boolean
    fun removeBond(): Boolean
    fun fetchUuidsWithSdp(): Boolean
    fun cachedUuids(): List<UUID>
    fun createInsecureRfcommSocketToServiceRecord(uuid: UUID): TransportSocket
    fun createRfcommSocketToServiceRecord(uuid: UUID): TransportSocket
    fun createInsecureRfcommSocket(channel: Int): TransportSocket
    fun createRfcommSocket(channel: Int): TransportSocket
    fun connectGatt(listener: (GattCallbackEvent) -> Unit): GattClient?
}

data class BleScanAdvertisement(
    val device: RemoteBluetoothDevice,
    val advertisedName: String?,
    val manufacturerData: Map<Int, ByteArray> = emptyMap(),
)

interface ClassicScanHandle {
    fun stop()
}

interface BleScanHandle {
    fun stop()
}

interface DataListener {
    fun onDataReceived(data: ByteArray)
    fun onError(error: Throwable)
}

interface BluetoothPlatform {
    val sdkInt: Int
    fun isAdapterAvailable(): Boolean
    fun isAdapterEnabled(): Boolean
    fun isDiscovering(): Boolean
    fun cancelDiscovery()
    fun getRemoteDevice(address: String): RemoteBluetoothDevice
    fun startClassicDiscovery(onDeviceFound: (RemoteBluetoothDevice) -> Unit): ClassicScanHandle
    fun startBleScan(
        onResult: (BleScanAdvertisement) -> Unit,
        onFailed: (Int) -> Unit,
    ): BleScanHandle
    fun hasPermission(permission: String): Boolean
    fun shouldShowRequestPermissionRationale(permission: String): Boolean
    fun requestPermissions(
        permissions: Array<String>,
        callback: (Map<String, Boolean>) -> Unit,
    )
}
