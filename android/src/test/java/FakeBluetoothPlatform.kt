package com.astralsight.astrobox.plugin.btclassic_spp

import android.bluetooth.BluetoothDevice.BOND_BONDED
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class FakeTransportSocket(
    private val connectAction: (FakeTransportSocket) -> Unit = {},
    private val writeAction: (ByteArray, FakeTransportSocket) -> Unit = { _, _ -> },
) : TransportSocket {
    val connectCalls = AtomicInteger(0)
    val closeCalls = AtomicInteger(0)
    val writtenChunks = CopyOnWriteArrayList<ByteArray>()
    private val connected = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val rxQueue = LinkedBlockingQueue<ByteArray>()
    val connectClosedLatch = CountDownLatch(1)

    override val isConnected: Boolean
        get() = connected.get() && !closed.get()

    val isClosed: Boolean
        get() = closed.get()

    fun pushIncoming(data: ByteArray) {
        rxQueue.put(data.copyOf())
    }

    fun pushEof() {
        rxQueue.put(ByteArray(0))
    }

    override fun connect() {
        connectCalls.incrementAndGet()
        if (closed.get()) throw IOException("Socket closed before connect")
        connectAction(this)
        if (closed.get()) throw IOException("Socket closed during connect")
        connected.set(true)
    }

    override val inputStream: InputStream = object : InputStream() {
        override fun read(): Int {
            val single = ByteArray(1)
            val n = read(single, 0, 1)
            return if (n <= 0) -1 else single[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed.get()) throw IOException("InputStream closed")
            val chunk = try {
                rxQueue.take()
            } catch (ie: InterruptedException) {
                throw IOException("Read interrupted", ie)
            }
            if (closed.get()) throw IOException("InputStream closed")
            if (chunk.isEmpty()) return -1
            val count = minOf(len, chunk.size)
            System.arraycopy(chunk, 0, b, off, count)
            return count
        }

        override fun close() {
            this@FakeTransportSocket.close()
        }
    }

    override val outputStream: OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed.get() || !connected.get()) {
                throw IOException("OutputStream closed")
            }
            val copy = b.copyOfRange(off, off + len)
            writeAction(copy, this@FakeTransportSocket)
            if (closed.get()) {
                throw IOException("Socket closed during write")
            }
            writtenChunks.add(copy)
        }

        override fun close() {
            this@FakeTransportSocket.close()
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            connected.set(false)
            closeCalls.incrementAndGet()
            connectClosedLatch.countDown()
            rxQueue.offer(ByteArray(0))
        }
    }
}

internal class FakeGattClient(
    private val listener: (GattCallbackEvent) -> Unit,
    var servicesList: List<GattServiceRef> = emptyList(),
    var onRequestMtu: (FakeGattClient, Int) -> Boolean = { client, mtu ->
        client.emit(GattCallbackEvent.MtuChanged(client, mtu, GattConnection.GATT_SUCCESS))
        true
    },
    var onDiscoverServices: (FakeGattClient) -> Boolean = { client ->
        client.emit(GattCallbackEvent.ServicesDiscovered(client, GattConnection.GATT_SUCCESS))
        true
    },
    var onSetNotification: (UUID, Boolean) -> Boolean = { _, _ -> true },
    var onWriteDescriptor: (FakeGattClient, UUID, UUID, ByteArray) -> Boolean = { client, _, descUuid, _ ->
        client.emit(GattCallbackEvent.DescriptorWrite(client, descUuid, GattConnection.GATT_SUCCESS))
        true
    },
    var onReadCharacteristic: (FakeGattClient, UUID) -> Boolean = { client, charUuid ->
        client.emit(GattCallbackEvent.CharacteristicRead(client, charUuid, byteArrayOf(1), GattConnection.GATT_SUCCESS))
        true
    },
    var onWriteNoResponse: (FakeGattClient, UUID, ByteArray) -> Boolean = { _, _, _ -> true },
) : GattClient {
    val disconnectCalls = AtomicInteger(0)
    val closeCalls = AtomicInteger(0)
    val writtenPayloads = CopyOnWriteArrayList<Pair<UUID, ByteArray>>()
    val readCharacteristicCalls = CopyOnWriteArrayList<UUID>()

    fun emit(event: GattCallbackEvent) {
        listener(event)
    }

    override fun requestMtu(mtu: Int): Boolean = onRequestMtu(this, mtu)

    override fun discoverServices(): Boolean = onDiscoverServices(this)

    override fun services(): List<GattServiceRef> = servicesList

    override fun setCharacteristicNotification(characteristicUuid: UUID, enable: Boolean): Boolean =
        onSetNotification(characteristicUuid, enable)

    override fun writeDescriptor(
        characteristicUuid: UUID,
        descriptorUuid: UUID,
        value: ByteArray,
    ): Boolean = onWriteDescriptor(this, characteristicUuid, descriptorUuid, value)

    override fun readCharacteristic(characteristicUuid: UUID): Boolean {
        readCharacteristicCalls.add(characteristicUuid)
        return onReadCharacteristic(this, characteristicUuid)
    }

    override fun writeCharacteristicNoResponse(characteristicUuid: UUID, data: ByteArray): Boolean {
        val ok = onWriteNoResponse(this, characteristicUuid, data)
        if (ok) {
            writtenPayloads.add(characteristicUuid to data.copyOf())
        }
        return ok
    }

    override fun disconnect() {
        disconnectCalls.incrementAndGet()
    }

    override fun close() {
        closeCalls.incrementAndGet()
    }
}

internal class FakeRemoteDevice(
    override val address: String,
    override val name: String? = "FakeWatch",
    var currentBondState: Int = BOND_BONDED,
) : RemoteBluetoothDevice {
    var sdpFetchResult: Boolean = true
    var uuidsProvider: () -> List<UUID> = { emptyList() }
    var onRemoveBond: () -> Boolean = { true }
    var onCreateBond: () -> Boolean = { true }

    val socketAttempts = CopyOnWriteArrayList<String>()
    val createdSockets = CopyOnWriteArrayList<FakeTransportSocket>()
    val gattClients = CopyOnWriteArrayList<FakeGattClient>()

    var insecureSdpSocketFactory: (UUID) -> FakeTransportSocket = { FakeTransportSocket() }
    var secureSdpSocketFactory: (UUID) -> FakeTransportSocket = { FakeTransportSocket() }
    var insecureChannelSocketFactory: (Int) -> FakeTransportSocket = { FakeTransportSocket() }
    var secureChannelSocketFactory: (Int) -> FakeTransportSocket = { FakeTransportSocket() }
    var gattFactory: ((GattCallbackEvent) -> Unit) -> FakeGattClient? = { listener ->
        FakeGattClient(listener).also { client ->
            client.emit(GattCallbackEvent.ConnectionStateChanged(client, GattConnection.GATT_SUCCESS, true))
        }
    }

    override val bondState: Int
        get() = currentBondState

    override fun createBond(): Boolean = onCreateBond()

    override fun removeBond(): Boolean = onRemoveBond()

    override fun fetchUuidsWithSdp(): Boolean = sdpFetchResult

    override fun cachedUuids(): List<UUID> = uuidsProvider()

    override fun createInsecureRfcommSocketToServiceRecord(uuid: UUID): TransportSocket {
        socketAttempts.add("sdp:insecure:$uuid")
        return insecureSdpSocketFactory(uuid).also(createdSockets::add)
    }

    override fun createRfcommSocketToServiceRecord(uuid: UUID): TransportSocket {
        socketAttempts.add("sdp:secure:$uuid")
        return secureSdpSocketFactory(uuid).also(createdSockets::add)
    }

    override fun createInsecureRfcommSocket(channel: Int): TransportSocket {
        socketAttempts.add("ch:insecure:$channel")
        return insecureChannelSocketFactory(channel).also(createdSockets::add)
    }

    override fun createRfcommSocket(channel: Int): TransportSocket {
        socketAttempts.add("ch:secure:$channel")
        return secureChannelSocketFactory(channel).also(createdSockets::add)
    }

    override fun connectGatt(listener: (GattCallbackEvent) -> Unit): GattClient? {
        return gattFactory(listener)?.also(gattClients::add)
    }
}

internal class FakeBluetoothPlatform(
    override var sdkInt: Int = 34,
) : BluetoothPlatform {
    var adapterAvailable: Boolean = true
    var adapterEnabled: Boolean = true
    var discovering: Boolean = false
    val cancelDiscoveryCalls = AtomicInteger(0)

    val grantedPermissions = HashSet<String>()
    val rationalePermissions = HashSet<String>()
    var permissionRequestHandler: (Array<String>, (Map<String, Boolean>) -> Unit) -> Unit = { perms, cb ->
        perms.forEach { grantedPermissions.add(it) }
        cb(perms.associateWith { true })
    }
    val permissionRequestCount = AtomicInteger(0)

    val devices = HashMap<String, FakeRemoteDevice>()
    val classicScanStartCalls = AtomicInteger(0)
    val classicScanStopCalls = AtomicInteger(0)
    val bleScanStartCalls = AtomicInteger(0)
    val bleScanStopCalls = AtomicInteger(0)

    var failClassicStart: Throwable? = null
    var failBleStart: Throwable? = null

    @Volatile
    var classicDeviceCallback: ((RemoteBluetoothDevice) -> Unit)? = null
    @Volatile
    var bleResultCallback: ((BleScanAdvertisement) -> Unit)? = null
    @Volatile
    var bleFailedCallback: ((Int) -> Unit)? = null

    fun grantAll(vararg permissions: String) {
        grantedPermissions.addAll(permissions)
    }

    fun registerDevice(device: FakeRemoteDevice): FakeRemoteDevice {
        devices[normalizeBluetoothAddress(device.address)] = device
        return device
    }

    override fun isAdapterAvailable(): Boolean = adapterAvailable

    override fun isAdapterEnabled(): Boolean = adapterEnabled

    override fun isDiscovering(): Boolean = discovering

    override fun cancelDiscovery() {
        discovering = false
        cancelDiscoveryCalls.incrementAndGet()
    }

    override fun getRemoteDevice(address: String): RemoteBluetoothDevice {
        val key = normalizeBluetoothAddress(address)
        if (!isValidMacAddress(key)) {
            throw IllegalArgumentException("Invalid MAC: $address")
        }
        return devices.getOrPut(key) { FakeRemoteDevice(key) }
    }

    override fun startClassicDiscovery(onDeviceFound: (RemoteBluetoothDevice) -> Unit): ClassicScanHandle {
        classicScanStartCalls.incrementAndGet()
        failClassicStart?.let { throw it }
        discovering = true
        classicDeviceCallback = onDeviceFound
        return object : ClassicScanHandle {
            private val stopped = AtomicBoolean(false)
            override fun stop() {
                if (stopped.compareAndSet(false, true)) {
                    discovering = false
                    classicDeviceCallback = null
                    classicScanStopCalls.incrementAndGet()
                }
            }
        }
    }

    override fun startBleScan(
        onResult: (BleScanAdvertisement) -> Unit,
        onFailed: (Int) -> Unit,
    ): BleScanHandle {
        bleScanStartCalls.incrementAndGet()
        failBleStart?.let { throw it }
        bleResultCallback = onResult
        bleFailedCallback = onFailed
        return object : BleScanHandle {
            private val stopped = AtomicBoolean(false)
            override fun stop() {
                if (stopped.compareAndSet(false, true)) {
                    if (bleResultCallback === onResult) bleResultCallback = null
                    if (bleFailedCallback === onFailed) bleFailedCallback = null
                    bleScanStopCalls.incrementAndGet()
                }
            }
        }
    }

    override fun hasPermission(permission: String): Boolean = permission in grantedPermissions

    override fun shouldShowRequestPermissionRationale(permission: String): Boolean =
        permission in rationalePermissions

    override fun requestPermissions(
        permissions: Array<String>,
        callback: (Map<String, Boolean>) -> Unit,
    ) {
        permissionRequestCount.incrementAndGet()
        permissionRequestHandler(permissions, callback)
    }
}

internal object TestBleServices {
    val XIAOMI_SERVICE_UUID: UUID = UUID.fromString("0000fe95-0000-1000-8000-00805f9b34fb")
    val XIAOMI_PROBE_UUID: UUID = UUID.fromString("00000050-0000-1000-8000-00805f9b34fb")
    val XIAOMI_RECV_UUID: UUID = UUID.fromString("0000005e-0000-1000-8000-00805f9b34fb")
    val XIAOMI_SENT_UUID: UUID = UUID.fromString("0000005f-0000-1000-8000-00805f9b34fb")
    val OTHER_NOTIFY_UUID: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")

    val VIVO_SERVICE_UUID: UUID = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e1011")
    val VIVO_SENT_UUID: UUID = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e0011")
    val VIVO_RECV_UUID: UUID = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e0012")

    fun xiaomiServices(): List<GattServiceRef> = listOf(
        GattServiceRef(
            uuid = XIAOMI_SERVICE_UUID,
            characteristics = listOf(
                GattCharacteristicRef(XIAOMI_PROBE_UUID),
                GattCharacteristicRef(
                    XIAOMI_RECV_UUID,
                    listOf(GattDescriptorRef(BluetoothConstants.CLIENT_CHARACTERISTIC_CONFIG_UUID)),
                ),
                GattCharacteristicRef(XIAOMI_SENT_UUID),
            ),
        ),
    )

    fun vivoServices(): List<GattServiceRef> = listOf(
        GattServiceRef(
            uuid = VIVO_SERVICE_UUID,
            characteristics = listOf(
                GattCharacteristicRef(
                    VIVO_RECV_UUID,
                    listOf(GattDescriptorRef(BluetoothConstants.CLIENT_CHARACTERISTIC_CONFIG_UUID)),
                ),
                GattCharacteristicRef(VIVO_SENT_UUID),
            ),
        ),
    )
}
