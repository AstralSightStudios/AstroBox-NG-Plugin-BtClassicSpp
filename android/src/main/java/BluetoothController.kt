package com.astralsight.astrobox.plugin.btclassic_spp

import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class BluetoothController(
    private val platform: BluetoothPlatform,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    sppConfig: SppTransportConfig = SppTransportConfig(),
    gattConfig: GattTransportConfig = GattTransportConfig(),
    private val logger: BluetoothLogger = NoopBluetoothLogger,
) {
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    val permissionBroker = PermissionBroker(platform = platform, logger = logger)
    val scanCoordinator = ScanCoordinator(platform = platform, logger = logger)

    private val sppTransport = SppTransport(
        platform = platform,
        config = sppConfig,
        ioDispatcher = ioDispatcher,
        logger = logger,
    )
    private val gattTransport = GattTransport(
        platform = platform,
        scanCoordinator = scanCoordinator,
        config = gattConfig,
        ioDispatcher = ioDispatcher,
        logger = logger,
    )

    private val sessions = ConcurrentHashMap<String, DeviceSession>()
    private val destroyed = AtomicBoolean(false)

    val isDestroyed: Boolean
        get() = destroyed.get()

    fun activeSessionCount(): Int = sessions.size

    fun sessionState(address: String): SessionState? {
        val key = normalizeBluetoothAddress(address)
        return sessions[key]?.state()
    }

    suspend fun startScan() {
        ensureNotDestroyed()
        permissionBroker.ensurePermissions(forScan = true)
        ensureNotDestroyed()
        scanCoordinator.startClassicScan()
    }

    fun stopScan() {
        permissionBroker.cancelActive("Classic Bluetooth scan stopped")
        scanCoordinator.stopClassicScan()
    }

    fun getScannedDevices(): List<BluetoothDeviceInfo> {
        ensureNotDestroyed()
        return scanCoordinator.getScannedDevices()
    }

    suspend fun startBleScan() {
        ensureNotDestroyed()
        permissionBroker.ensurePermissions(forScan = true)
        ensureNotDestroyed()
        scanCoordinator.startBleScan()
    }

    fun stopBleScan() {
        permissionBroker.cancelActive("BLE scan stopped")
        scanCoordinator.stopBleScan()
    }

    fun getBleScannedDevices(): List<BluetoothDeviceInfo> {
        ensureNotDestroyed()
        return scanCoordinator.getBleScannedDevices()
    }

    suspend fun connectSpp(
        address: String,
        removeBond: Boolean = false,
        fallbackChannels: List<Int> = emptyList(),
    ) {
        ensureNotDestroyed()
        permissionBroker.ensurePermissions(forScan = false)
        ensureNotDestroyed()
        val canCancelDiscovery = platform.sdkInt < Build.VERSION_CODES.S ||
            permissionBroker.hasPermissions(forScan = true)
        val session = getOrCreateSession(address)
        session.connectSpp(
            rawAddress = address,
            removeBond = removeBond,
            fallbackChannels = fallbackChannels,
            canCancelDiscovery = canCancelDiscovery,
        )
    }

    suspend fun connectBle(address: String) {
        ensureNotDestroyed()
        val needsScanPermission = scanCoordinator.needsScanToResolveBle(address)
        permissionBroker.ensurePermissions(forScan = needsScanPermission)
        ensureNotDestroyed()
        val canCancelDiscovery = platform.sdkInt < Build.VERSION_CODES.S ||
            permissionBroker.hasPermissions(forScan = true)
        val session = getOrCreateSession(address)
        session.connectBle(
            rawAddress = address,
            canCancelDiscovery = canCancelDiscovery,
        )
    }

    suspend fun disconnect(address: String) {
        val key = normalizeBluetoothAddress(address)
        if (key.isEmpty()) return
        val session = sessions[key] ?: return
        session.disconnect()
        evictIfIdle(key)
    }

    suspend fun disconnectBle(address: String) {
        disconnect(address)
    }

    fun onConnected(address: String, callback: () -> Unit) {
        ensureNotDestroyed()
        getOrCreateSession(address).setOnConnectedListener(callback)
    }

    fun setDataListener(address: String, listener: DataListener) {
        ensureNotDestroyed()
        getOrCreateSession(address).setDataListener(listener)
    }

    fun startSubscription(address: String) {
        ensureNotDestroyed()
        val key = normalizeBluetoothAddress(address)
        val session = sessions[key]
            ?: throw BluetoothException(
                BluetoothErrorCode.DISCONNECTED,
                "SPP device $address is not connected",
            )
        session.startSppSubscription()
    }

    suspend fun startBleSubscription(address: String) {
        ensureNotDestroyed()
        val key = normalizeBluetoothAddress(address)
        val session = sessions[key]
            ?: throw BluetoothException(
                BluetoothErrorCode.DISCONNECTED,
                "BLE device $address is not connected",
            )
        session.startBleSubscription()
    }

    suspend fun sendSpp(address: String, data: ByteArray) {
        ensureNotDestroyed()
        val key = normalizeBluetoothAddress(address)
        val session = sessions[key]
            ?: throw BluetoothException(
                BluetoothErrorCode.DISCONNECTED,
                "SPP device $address is not connected",
            )
        session.sendSpp(data)
    }

    suspend fun sendBle(address: String, data: ByteArray) {
        ensureNotDestroyed()
        val key = normalizeBluetoothAddress(address)
        val session = sessions[key]
            ?: throw BluetoothException(
                BluetoothErrorCode.DISCONNECTED,
                "BLE device $address is not connected",
            )
        session.sendBle(data)
    }

    fun getConnectedDeviceInfo(address: String): BluetoothDeviceInfo? {
        ensureNotDestroyed()
        val key = normalizeBluetoothAddress(address)
        return sessions[key]?.getConnectedDeviceInfo()
    }

    fun getMaxSendLen(address: String): Int? {
        ensureNotDestroyed()
        val key = normalizeBluetoothAddress(address)
        return sessions[key]?.getMaxSendLen()
    }

    fun getBleMaxSendLen(address: String): Int? {
        ensureNotDestroyed()
        val key = normalizeBluetoothAddress(address)
        return sessions[key]?.getBleMaxSendLen()
    }

    fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        permissionBroker.cancelActive("Bluetooth plugin destroyed")
        scanCoordinator.destroy()
        val snapshot = sessions.values.toList()
        sessions.clear()
        for (session in snapshot) {
            runCatching { session.forceCloseImmediate() }
        }
        scope.cancel(CancellationException("Bluetooth plugin destroyed"))
    }

    private fun getOrCreateSession(address: String): DeviceSession {
        val key = normalizeBluetoothAddress(address)
        if (key.isEmpty()) {
            throw BluetoothException(BluetoothErrorCode.INVALID_ADDRESS, "Invalid Bluetooth address: $address")
        }
        return sessions.computeIfAbsent(key) {
            DeviceSession(
                normalizedAddress = it,
                sppTransport = sppTransport,
                gattTransport = gattTransport,
                logger = logger,
            )
        }
    }

    private fun evictIfIdle(key: String) {
        sessions.computeIfPresent(key) { _, session ->
            if (session.canEvict()) null else session
        }
    }

    private fun ensureNotDestroyed() {
        if (destroyed.get()) {
            throw BluetoothException(
                BluetoothErrorCode.PLUGIN_DESTROYED,
                "Bluetooth plugin has been destroyed",
            )
        }
    }
}
