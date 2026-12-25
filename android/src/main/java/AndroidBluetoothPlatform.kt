package com.astralsight.astrobox.plugin.btclassic_spp

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import app.tauri.plugin.PluginManager
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class AndroidBluetoothPlatform(
    activity: Activity,
    private val logger: BluetoothLogger = AndroidBluetoothLogger,
    private val permissionRequester: (Array<String>, (Map<String, Boolean>) -> Unit) -> Unit = { perms, cb ->
        PluginManager.requestPermissions(perms) { result -> cb(result) }
    },
) : BluetoothPlatform {
    private val appContext: Context = activity.applicationContext
    private val activityRef = WeakReference(activity)
    private val mainHandler = Handler(Looper.getMainLooper())

    override val sdkInt: Int
        get() = Build.VERSION.SDK_INT

    private fun adapter(): BluetoothAdapter? {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter
    }

    override fun isAdapterAvailable(): Boolean = adapter() != null

    override fun isAdapterEnabled(): Boolean = adapter()?.isEnabled == true

    @SuppressLint("MissingPermission")
    override fun isDiscovering(): Boolean = runCatching { adapter()?.isDiscovering == true }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    override fun cancelDiscovery() {
        runCatching { adapter()?.cancelDiscovery() }
    }

    override fun getRemoteDevice(address: String): RemoteBluetoothDevice {
        val bt = adapter() ?: throw BluetoothException(
            BluetoothErrorCode.ADAPTER_UNAVAILABLE,
            "Bluetooth adapter is unavailable",
        )
        return AndroidRemoteBluetoothDevice(bt.getRemoteDevice(address), appContext, logger)
    }

    @SuppressLint("MissingPermission")
    override fun startClassicDiscovery(
        onDeviceFound: (RemoteBluetoothDevice) -> Unit,
    ): ClassicScanHandle {
        val bt = adapter() ?: throw BluetoothException(
            BluetoothErrorCode.ADAPTER_UNAVAILABLE,
            "Bluetooth adapter is unavailable",
        )
        val registered = AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != BluetoothDevice.ACTION_FOUND) return
                val device = extractBluetoothDevice(intent) ?: return
                onDeviceFound(AndroidRemoteBluetoothDevice(device, appContext, logger))
            }
        }

        val filter = IntentFilter(BluetoothDevice.ACTION_FOUND)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(receiver, filter)
            }
            registered.set(true)
        } catch (error: Throwable) {
            throw BluetoothException(
                BluetoothErrorCode.SCAN_START_FAILED,
                error.message ?: "Failed to register classic Bluetooth scan receiver",
                error,
            )
        }

        val started = try {
            bt.startDiscovery()
        } catch (error: Throwable) {
            unregisterQuietly(receiver, registered)
            throw BluetoothException(
                BluetoothErrorCode.SCAN_START_FAILED,
                error.message ?: "Failed to start classic Bluetooth discovery",
                error,
            )
        }

        if (!started) {
            unregisterQuietly(receiver, registered)
            throw BluetoothException(
                BluetoothErrorCode.SCAN_START_FAILED,
                "BluetoothAdapter.startDiscovery() returned false",
            )
        }

        return object : ClassicScanHandle {
            private val stopped = AtomicBoolean(false)

            override fun stop() {
                if (!stopped.compareAndSet(false, true)) return
                runCatching { bt.cancelDiscovery() }
                unregisterQuietly(receiver, registered)
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun startBleScan(
        onResult: (BleScanAdvertisement) -> Unit,
        onFailed: (Int) -> Unit,
    ): BleScanHandle {
        val bt = adapter() ?: throw BluetoothException(
            BluetoothErrorCode.ADAPTER_UNAVAILABLE,
            "Bluetooth adapter is unavailable",
        )
        val scanner: BluetoothLeScanner = bt.bluetoothLeScanner ?: throw BluetoothException(
            BluetoothErrorCode.SCAN_START_FAILED,
            "BluetoothLeScanner is unavailable",
        )

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                dispatchResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                for (result in results) {
                    dispatchResult(result)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                onFailed(errorCode)
            }

            private fun dispatchResult(result: ScanResult) {
                val device = result.device ?: return
                val record = result.scanRecord
                val manufacturerMap = HashMap<Int, ByteArray>()
                val sparse = record?.manufacturerSpecificData
                if (sparse != null) {
                    for (i in 0 until sparse.size()) {
                        val key = sparse.keyAt(i)
                        val bytes = sparse.valueAt(i)
                        if (bytes != null) {
                            manufacturerMap[key] = bytes
                        }
                    }
                }
                onResult(
                    BleScanAdvertisement(
                        device = AndroidRemoteBluetoothDevice(device, appContext, logger),
                        advertisedName = record?.deviceName,
                        manufacturerData = manufacturerMap,
                    ),
                )
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            scanner.startScan(emptyList<ScanFilter>(), settings, callback)
        } catch (error: Throwable) {
            throw BluetoothException(
                BluetoothErrorCode.SCAN_START_FAILED,
                error.message ?: "BluetoothLeScanner.startScan() failed",
                error,
            )
        }

        return object : BleScanHandle {
            private val stopped = AtomicBoolean(false)

            override fun stop() {
                if (!stopped.compareAndSet(false, true)) return
                runCatching { scanner.stopScan(callback) }
            }
        }
    }

    override fun hasPermission(permission: String): Boolean {
        val ctx = activityRef.get() ?: appContext
        return ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED
    }

    override fun shouldShowRequestPermissionRationale(permission: String): Boolean {
        val activity = activityRef.get() ?: return false
        return ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
    }

    override fun requestPermissions(
        permissions: Array<String>,
        callback: (Map<String, Boolean>) -> Unit,
    ) {
        val activity = activityRef.get()
            ?: throw BluetoothException(
                BluetoothErrorCode.PLUGIN_DESTROYED,
                "Activity is no longer available to request Bluetooth permissions",
            )
        val launch = {
            permissionRequester(permissions, callback)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            launch()
        } else {
            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) {
                    callback(permissions.associateWith { false })
                } else {
                    runCatching { launch() }.onFailure { err ->
                        logger.e(TAG, "Failed to request permissions on main thread", err)
                        callback(permissions.associateWith { false })
                    }
                }
            }
        }
    }

    private fun extractBluetoothDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    private fun unregisterQuietly(receiver: BroadcastReceiver, registered: AtomicBoolean) {
        if (!registered.compareAndSet(true, false)) return
        runCatching { appContext.unregisterReceiver(receiver) }
    }

    companion object {
        private const val TAG = "AndroidBluetoothPlatform"
    }
}

private class AndroidTransportSocket(
    private val socket: BluetoothSocket,
) : TransportSocket {
    override val isConnected: Boolean
        get() = socket.isConnected

    @SuppressLint("MissingPermission")
    override fun connect() {
        socket.connect()
    }

    override val inputStream: InputStream
        get() = socket.inputStream

    override val outputStream: OutputStream
        get() = socket.outputStream

    override fun close() {
        socket.close()
    }
}

private class AndroidRemoteBluetoothDevice(
    private val device: BluetoothDevice,
    private val appContext: Context,
    private val logger: BluetoothLogger,
) : RemoteBluetoothDevice {
    override val address: String
        get() = device.address

    @get:SuppressLint("MissingPermission")
    override val name: String?
        get() = runCatching { device.name }.getOrNull()

    @get:SuppressLint("MissingPermission")
    override val bondState: Int
        get() = device.bondState

    @SuppressLint("MissingPermission")
    override fun createBond(): Boolean = device.createBond()

    @SuppressLint("MissingPermission")
    override fun removeBond(): Boolean = try {
        device.javaClass.getMethod("removeBond").invoke(device) == true
    } catch (error: Throwable) {
        logger.w(TAG, "removeBond unavailable, keeping current bond", error)
        false
    }

    @SuppressLint("MissingPermission")
    override fun fetchUuidsWithSdp(): Boolean = device.fetchUuidsWithSdp()

    @SuppressLint("MissingPermission")
    override fun cachedUuids(): List<UUID> =
        device.uuids?.map { it.uuid }.orEmpty()

    @SuppressLint("MissingPermission")
    override fun createInsecureRfcommSocketToServiceRecord(uuid: UUID): TransportSocket =
        AndroidTransportSocket(device.createInsecureRfcommSocketToServiceRecord(uuid))

    @SuppressLint("MissingPermission")
    override fun createRfcommSocketToServiceRecord(uuid: UUID): TransportSocket =
        AndroidTransportSocket(device.createRfcommSocketToServiceRecord(uuid))

    override fun createInsecureRfcommSocket(channel: Int): TransportSocket {
        val method = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
        val sock = method.invoke(device, channel) as BluetoothSocket
        return AndroidTransportSocket(sock)
    }

    override fun createRfcommSocket(channel: Int): TransportSocket {
        val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
        val sock = method.invoke(device, channel) as BluetoothSocket
        return AndroidTransportSocket(sock)
    }

    @SuppressLint("MissingPermission")
    override fun connectGatt(listener: (GattCallbackEvent) -> Unit): GattClient? {
        var wrapper: AndroidGattClient? = null
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                val client = wrapper ?: return
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    listener(GattCallbackEvent.ConnectionStateChanged(client, status, connected = true))
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    listener(GattCallbackEvent.ConnectionStateChanged(client, status, connected = false))
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                val client = wrapper ?: return
                listener(GattCallbackEvent.MtuChanged(client, mtu, status))
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val client = wrapper ?: return
                listener(GattCallbackEvent.ServicesDiscovered(client, status))
            }

            override fun onDescriptorWrite(
                gatt: BluetoothGatt,
                descriptor: BluetoothGattDescriptor,
                status: Int,
            ) {
                val client = wrapper ?: return
                listener(GattCallbackEvent.DescriptorWrite(client, descriptor.uuid, status))
            }

            @Deprecated("Deprecated in Android API 33")
            @Suppress("DEPRECATION")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                val client = wrapper ?: return
                val value = characteristic.value ?: ByteArray(0)
                listener(GattCallbackEvent.CharacteristicRead(client, characteristic.uuid, value, status))
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int,
            ) {
                val client = wrapper ?: return
                listener(GattCallbackEvent.CharacteristicRead(client, characteristic.uuid, value, status))
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int,
            ) {
                val client = wrapper ?: return
                listener(GattCallbackEvent.CharacteristicWrite(client, characteristic.uuid, status))
            }

            @Deprecated("Deprecated in Android API 33")
            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
            ) {
                val client = wrapper ?: return
                val value = characteristic.value ?: return
                listener(GattCallbackEvent.CharacteristicChanged(client, characteristic.uuid, value))
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
            ) {
                val client = wrapper ?: return
                listener(GattCallbackEvent.CharacteristicChanged(client, characteristic.uuid, value))
            }
        }

        val gatt = device.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: return null
        val client = AndroidGattClient(gatt)
        wrapper = client
        return client
    }

    companion object {
        private const val TAG = "AndroidRemoteDevice"
    }
}

private class AndroidGattClient(
    private val gatt: BluetoothGatt,
) : GattClient {
    @SuppressLint("MissingPermission")
    override fun requestMtu(mtu: Int): Boolean = gatt.requestMtu(mtu)

    @SuppressLint("MissingPermission")
    override fun discoverServices(): Boolean = gatt.discoverServices()

    override fun services(): List<GattServiceRef> {
        return gatt.services.orEmpty().map { service ->
            GattServiceRef(
                uuid = service.uuid,
                characteristics = service.characteristics.orEmpty().map { chara ->
                    GattCharacteristicRef(
                        uuid = chara.uuid,
                        descriptors = chara.descriptors.orEmpty().map { desc ->
                            GattDescriptorRef(desc.uuid)
                        },
                    )
                },
            )
        }
    }

    @SuppressLint("MissingPermission")
    override fun setCharacteristicNotification(characteristicUuid: UUID, enable: Boolean): Boolean {
        val characteristic = findCharacteristic(characteristicUuid) ?: return false
        return gatt.setCharacteristicNotification(characteristic, enable)
    }

    @SuppressLint("MissingPermission")
    override fun writeDescriptor(
        characteristicUuid: UUID,
        descriptorUuid: UUID,
        value: ByteArray,
    ): Boolean {
        val characteristic = findCharacteristic(characteristicUuid) ?: return false
        val descriptor = characteristic.getDescriptor(descriptorUuid) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    @SuppressLint("MissingPermission")
    override fun readCharacteristic(characteristicUuid: UUID): Boolean {
        val characteristic = findCharacteristic(characteristicUuid) ?: return false
        return gatt.readCharacteristic(characteristic)
    }

    @SuppressLint("MissingPermission")
    override fun writeCharacteristicNoResponse(characteristicUuid: UUID, data: ByteArray): Boolean {
        val characteristic = findCharacteristic(characteristicUuid) ?: return false
        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                data,
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.value = data
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    @SuppressLint("MissingPermission")
    override fun disconnect() {
        gatt.disconnect()
    }

    @SuppressLint("MissingPermission")
    override fun close() {
        gatt.close()
    }

    private fun findCharacteristic(uuid: UUID): BluetoothGattCharacteristic? {
        for (service in gatt.services.orEmpty()) {
            for (characteristic in service.characteristics.orEmpty()) {
                if (characteristic.uuid == uuid) {
                    return characteristic
                }
            }
        }
        return null
    }
}
