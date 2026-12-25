package com.astralsight.astrobox.plugin.btclassic_spp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed class ScanState {
    object Idle : ScanState()
    object Scanning : ScanState()
    data class Failed(
        val errorCode: BluetoothErrorCode,
        val message: String,
    ) : ScanState()
}

class ScanCoordinator(
    private val platform: BluetoothPlatform,
    private val logger: BluetoothLogger = NoopBluetoothLogger,
    private val bleCacheMaxEntries: Int = 256,
) {
    private data class PendingBleResolver(
        val normalizedTarget: String,
        val deferred: CompletableDeferred<RemoteBluetoothDevice>,
    )

    private val destroyed = AtomicBoolean(false)

    private val classicLock = Any()
    private var classicHandle: ClassicScanHandle? = null
    private var classicState: ScanState = ScanState.Idle
    private val classicDevices = LinkedHashMap<String, BluetoothDeviceInfo>()

    private val bleLock = Any()
    private val bleScanGeneration = AtomicLong(0L)
    private var bleHandle: BleScanHandle? = null
    private var bleState: ScanState = ScanState.Idle
    private val bleDevices = LinkedHashMap<String, BluetoothDeviceInfo>()
    private val bleDeviceCache = LinkedHashMap<String, RemoteBluetoothDevice>()
    private val bleAliasAddresses = HashSet<String>()
    private val activeResolvers = CopyOnWriteArrayList<PendingBleResolver>()

    fun classicScanState(): ScanState = synchronized(classicLock) { classicState }

    fun bleScanState(): ScanState = synchronized(bleLock) { bleState }

    fun startClassicScan() {
        ensureOperational()
        val staleHandle: ClassicScanHandle?
        synchronized(classicLock) {
            if (classicHandle != null && classicState == ScanState.Scanning) {
                return
            }
            staleHandle = classicHandle
            classicHandle = null
            classicDevices.clear()
            classicState = ScanState.Idle
        }
        staleHandle?.let { runCatching { it.stop() } }

        val startedHandle = try {
            if (platform.isDiscovering()) {
                runCatching { platform.cancelDiscovery() }
            }
            platform.startClassicDiscovery { device ->
                recordClassicDevice(device)
            }
        } catch (error: Throwable) {
            val btErr = (error as? BluetoothException) ?: BluetoothException(
                BluetoothErrorCode.SCAN_START_FAILED,
                error.message ?: "Unable to start classic Bluetooth discovery",
                error,
            )
            synchronized(classicLock) {
                classicState = ScanState.Failed(btErr.errorCode, btErr.message)
            }
            throw btErr
        }

        if (destroyed.get()) {
            runCatching { startedHandle.stop() }
            throw BluetoothException(BluetoothErrorCode.PLUGIN_DESTROYED, "Bluetooth plugin has been destroyed")
        }

        synchronized(classicLock) {
            classicHandle = startedHandle
            classicState = ScanState.Scanning
        }
    }

    fun stopClassicScan() {
        val handle = synchronized(classicLock) {
            val current = classicHandle
            classicHandle = null
            classicState = ScanState.Idle
            current
        }
        handle?.let { runCatching { it.stop() } }
    }

    fun getScannedDevices(): List<BluetoothDeviceInfo> {
        synchronized(classicLock) {
            val state = classicState
            if (state is ScanState.Failed && classicDevices.isEmpty()) {
                throw BluetoothException(state.errorCode, state.message)
            }
            return classicDevices.values.toList()
        }
    }

    fun startBleScan() {
        ensureOperational()
        val staleHandle: BleScanHandle?
        val generation: Long
        synchronized(bleLock) {
            if (bleHandle != null && bleState == ScanState.Scanning) {
                return
            }
            staleHandle = bleHandle
            bleHandle = null
            bleDevices.clear()
            bleState = ScanState.Idle
            generation = bleScanGeneration.incrementAndGet()
        }
        staleHandle?.let { runCatching { it.stop() } }

        val startedHandle = try {
            platform.startBleScan(
                onResult = { adv -> recordBleAdvertisement(adv) },
                onFailed = { errorCode -> handleBleScanFailed(generation, errorCode) },
            )
        } catch (error: Throwable) {
            val btErr = (error as? BluetoothException) ?: BluetoothException(
                BluetoothErrorCode.SCAN_START_FAILED,
                error.message ?: "Unable to start BLE scan",
                error,
            )
            synchronized(bleLock) {
                if (bleScanGeneration.get() == generation) {
                    bleState = ScanState.Failed(btErr.errorCode, btErr.message)
                }
            }
            throw btErr
        }

        if (destroyed.get()) {
            runCatching { startedHandle.stop() }
            throw BluetoothException(BluetoothErrorCode.PLUGIN_DESTROYED, "Bluetooth plugin has been destroyed")
        }

        var stopImmediately = false
        synchronized(bleLock) {
            if (bleScanGeneration.get() != generation || bleState is ScanState.Failed) {
                stopImmediately = true
            } else {
                bleHandle = startedHandle
                bleState = ScanState.Scanning
            }
        }
        if (stopImmediately) {
            runCatching { startedHandle.stop() }
        }
    }

    fun stopBleScan() {
        val handle = synchronized(bleLock) {
            bleScanGeneration.incrementAndGet()
            val current = bleHandle
            bleHandle = null
            bleState = ScanState.Idle
            current
        }
        handle?.let { runCatching { it.stop() } }
    }

    fun getBleScannedDevices(): List<BluetoothDeviceInfo> {
        synchronized(bleLock) {
            val state = bleState
            if (state is ScanState.Failed && bleDevices.isEmpty()) {
                throw BluetoothException(state.errorCode, state.message)
            }
            return bleDevices.values.toList()
        }
    }

    fun cachedBleDevice(address: String): RemoteBluetoothDevice? {
        val key = normalizeBluetoothAddress(address)
        if (key.isEmpty()) return null
        return synchronized(bleLock) { bleDeviceCache[key] }
    }

    fun needsScanToResolveBle(address: String): Boolean {
        val key = normalizeBluetoothAddress(address)
        if (key.isEmpty()) return false
        return synchronized(bleLock) {
            if (bleDeviceCache.containsKey(key)) {
                false
            } else {
                !isValidMacAddress(address) || key in bleAliasAddresses
            }
        }
    }

    suspend fun resolveBleDevice(
        address: String,
        timeoutMs: Long = DEFAULT_BLE_RESOLVE_TIMEOUT_MS,
    ): RemoteBluetoothDevice {
        ensureOperational()
        val key = normalizeBluetoothAddress(address)
        if (key.isEmpty()) {
            throw BluetoothException(BluetoothErrorCode.INVALID_ADDRESS, "Empty Bluetooth address")
        }

        synchronized(bleLock) {
            bleDeviceCache[key]?.let { return it }
            if (isValidMacAddress(address) && key !in bleAliasAddresses) {
                // Known MAC addresses connect directly without forcing a 12-second scan.
                return platform.getRemoteDevice(key)
            }
        }

        // Virtual addresses or previously observed manufacturer-mapped addresses require a short scan.
        val resolver = PendingBleResolver(
            normalizedTarget = key,
            deferred = CompletableDeferred(),
        )
        activeResolvers.add(resolver)
        var tempHandle: BleScanHandle? = null
        try {
            // Re-check cache after registering the resolver to avoid missing a concurrent scan callback.
            synchronized(bleLock) {
                bleDeviceCache[key]?.let { return it }
            }

            val needDedicatedScan = synchronized(bleLock) {
                bleHandle == null || bleState != ScanState.Scanning
            }
            if (needDedicatedScan) {
                tempHandle = platform.startBleScan(
                    onResult = { adv -> recordBleAdvertisement(adv) },
                    onFailed = { errorCode ->
                        resolver.deferred.completeExceptionally(
                            BluetoothException(
                                BluetoothErrorCode.SCAN_FAILED,
                                "BLE resolve scan failed with code=$errorCode",
                            ),
                        )
                    },
                )
            }

            val resolved = withTimeoutOrNull(timeoutMs) {
                resolver.deferred.await()
            }
            if (resolved != null) {
                return resolved
            }
            throw BluetoothException(
                BluetoothErrorCode.DEVICE_NOT_FOUND,
                "BLE device $address not found within ${timeoutMs}ms",
            )
        } finally {
            activeResolvers.remove(resolver)
            tempHandle?.let { runCatching { it.stop() } }
        }
    }

    fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return

        val oldClassic = synchronized(classicLock) {
            val h = classicHandle
            classicHandle = null
            classicState = ScanState.Idle
            classicDevices.clear()
            h
        }
        oldClassic?.let { runCatching { it.stop() } }

        val oldBle = synchronized(bleLock) {
            bleScanGeneration.incrementAndGet()
            val h = bleHandle
            bleHandle = null
            bleState = ScanState.Idle
            bleDevices.clear()
            bleDeviceCache.clear()
            bleAliasAddresses.clear()
            h
        }
        oldBle?.let { runCatching { it.stop() } }

        val destroyedErr = BluetoothException(
            BluetoothErrorCode.PLUGIN_DESTROYED,
            "Bluetooth plugin has been destroyed",
        )
        for (resolver in activeResolvers) {
            resolver.deferred.completeExceptionally(destroyedErr)
        }
        activeResolvers.clear()
    }

    private fun ensureOperational() {
        if (destroyed.get()) {
            throw BluetoothException(
                BluetoothErrorCode.PLUGIN_DESTROYED,
                "Bluetooth plugin has been destroyed",
            )
        }
        if (!platform.isAdapterAvailable()) {
            throw BluetoothException(
                BluetoothErrorCode.ADAPTER_UNAVAILABLE,
                "Bluetooth adapter is unavailable",
            )
        }
        if (!platform.isAdapterEnabled()) {
            throw BluetoothException(
                BluetoothErrorCode.BLUETOOTH_DISABLED,
                "Bluetooth adapter is disabled",
            )
        }
    }

    private fun recordClassicDevice(device: RemoteBluetoothDevice) {
        if (destroyed.get()) return
        val rawAddress = device.address
        val key = normalizeBluetoothAddress(rawAddress)
        if (key.isEmpty()) return
        val info = BluetoothDeviceInfo(name = device.name, address = rawAddress)
        synchronized(classicLock) {
            if (classicState != ScanState.Scanning) return
            val existing = classicDevices[key]
            if (existing == null || (existing.name.isNullOrEmpty() && !info.name.isNullOrEmpty())) {
                classicDevices[key] = info
            }
        }
    }

    private fun recordBleAdvertisement(adv: BleScanAdvertisement) {
        if (destroyed.get()) return
        val device = adv.device
        val vivoInfo = parseVivoManufacturerData(
            adv.manufacturerData[BluetoothConstants.VIVO_MANUFACTURER_ID],
        )
        val name = adv.advertisedName?.takeIf { it.isNotEmpty() }
            ?: runCatching { device.name }.getOrNull().orEmpty()

        val rawKey = normalizeBluetoothAddress(device.address)
        val emitAddress = when {
            vivoInfo != null -> {
                logger.d(
                    TAG,
                    "Vivo BLE adv raw=${device.address} mac=${vivoInfo.mac} product=${vivoInfo.productId} mask=${vivoInfo.mask} protocol=${vivoInfo.protocolVersion}",
                )
                vivoInfo.mac
            }
            isVivoWatchName(name) -> device.address
            else -> null
        }

        val emitKey = emitAddress?.let { normalizeBluetoothAddress(it) }.orEmpty()

        synchronized(bleLock) {
            if (rawKey.isNotEmpty()) {
                putBleCacheLocked(rawKey, device)
            }
            if (emitKey.isNotEmpty()) {
                putBleCacheLocked(emitKey, device)
                if (vivoInfo != null && emitKey != rawKey) {
                    bleAliasAddresses.add(emitKey)
                }
                if (bleState == ScanState.Scanning) {
                    val existing = bleDevices[emitKey]
                    val displayName = name.ifEmpty { null }
                    if (existing == null || (existing.name.isNullOrEmpty() && !displayName.isNullOrEmpty())) {
                        bleDevices[emitKey] = BluetoothDeviceInfo(
                            name = displayName,
                            address = emitAddress!!,
                        )
                    }
                }
            }
        }

        for (resolver in activeResolvers) {
            if (resolver.normalizedTarget == rawKey ||
                (emitKey.isNotEmpty() && resolver.normalizedTarget == emitKey)
            ) {
                resolver.deferred.complete(device)
            }
        }
    }

    private fun putBleCacheLocked(key: String, device: RemoteBluetoothDevice) {
        bleDeviceCache.remove(key)
        bleDeviceCache[key] = device
        while (bleDeviceCache.size > bleCacheMaxEntries) {
            val eldestKey = bleDeviceCache.entries.firstOrNull()?.key ?: break
            bleDeviceCache.remove(eldestKey)
        }
    }

    private fun handleBleScanFailed(generation: Long, errorCode: Int) {
        logger.w(TAG, "BLE scan failed with Android ScanCallback errorCode=$errorCode")
        val handle = synchronized(bleLock) {
            if (bleScanGeneration.get() != generation) return
            val current = bleHandle
            bleHandle = null
            bleState = ScanState.Failed(
                BluetoothErrorCode.SCAN_FAILED,
                "BLE scan failed with code=$errorCode",
            )
            current
        }
        handle?.let { runCatching { it.stop() } }
    }

    companion object {
        private const val TAG = "ScanCoordinator"
        const val DEFAULT_BLE_RESOLVE_TIMEOUT_MS = 10_000L
    }
}
