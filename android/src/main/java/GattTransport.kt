package com.astralsight.astrobox.plugin.btclassic_spp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class GattTransportConfig(
    val connectAttempts: Int = 2,
    val connectTimeoutMs: Long = 15_000L,
    val connectRetryDelayMs: Long = 600L,
    val mtuTimeoutMs: Long = 4_000L,
    val serviceDiscoveryTimeoutMs: Long = 10_000L,
    val cccdTimeoutMs: Long = 5_000L,
    val probeTimeoutMs: Long = 8_000L,
    val writeBusyMaxRetries: Int = 50,
    val writeBusyRetryDelayMs: Long = 10L,
    val writePacingDelayMs: Long = 12L,
    val writeTimeoutMs: Long = 5_000L,
    val maxPendingWrites: Int = 64,
    val resolveTimeoutMs: Long = 10_000L,
)

class GattConnection internal constructor(
    val generation: Long,
    val device: RemoteBluetoothDevice,
    private val gatt: GattClient,
    private val characteristics: BleCharacteristicMatch,
    initialMtu: Int,
    private val config: GattTransportConfig,
    private val ioDispatcher: CoroutineDispatcher,
    private val logger: BluetoothLogger,
    private val onDisconnectError: (Throwable) -> Unit,
) {
    private sealed class PendingOperation {
        abstract val operationId: Long
        abstract val gatt: GattClient
        abstract fun fail(error: Throwable)

        class WriteDescriptor(
            override val operationId: Long,
            override val gatt: GattClient,
            val descriptorUuid: UUID,
            val deferred: CompletableDeferred<Int>,
        ) : PendingOperation() {
            override fun fail(error: Throwable) {
                deferred.completeExceptionally(error)
            }
        }

        class ReadCharacteristic(
            override val operationId: Long,
            override val gatt: GattClient,
            val characteristicUuid: UUID,
            val deferred: CompletableDeferred<Int>,
        ) : PendingOperation() {
            override fun fail(error: Throwable) {
                deferred.completeExceptionally(error)
            }
        }
    }

    private data class WriteRequest(
        val data: ByteArray,
        val result: CompletableDeferred<Unit>,
    )

    private val closed = AtomicBoolean(false)
    private val errorReported = AtomicBoolean(false)
    private val mtu = AtomicInteger(initialMtu)
    private val nextOperationId = AtomicLong(0L)
    private val operationMutex = Mutex()
    private val opLock = Any()
    private var activeOperation: PendingOperation? = null

    @Volatile
    private var dataCallback: ((ByteArray) -> Unit)? = null

    private val connectionScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val writeQueue = Channel<WriteRequest>(capacity = config.maxPendingWrites)

    init {
        connectionScope.launch {
            drainWriteQueue()
        }
    }

    val isOpen: Boolean
        get() = !closed.get()

    val deviceInfo: BluetoothDeviceInfo
        get() = BluetoothDeviceInfo(name = device.name, address = device.address)

    fun maxSendLen(): Int? {
        if (closed.get()) return null
        return (mtu.get() - 3).coerceAtLeast(20)
    }

    fun setDataCallback(callback: ((ByteArray) -> Unit)?) {
        dataCallback = callback
    }

    internal fun handleEvent(event: GattCallbackEvent) {
        if (event.gatt !== gatt) {
            logger.d(TAG, "Ignoring GATT callback for stale client on gen=$generation")
            return
        }
        when (event) {
            is GattCallbackEvent.ConnectionStateChanged -> {
                if (!event.connected) {
                    val disconnectError = BluetoothException(
                        BluetoothErrorCode.DISCONNECTED,
                        "BLE disconnected: status=${event.status}",
                    )
                    closeInternal(manual = false, disconnectError = disconnectError)
                }
            }
            is GattCallbackEvent.MtuChanged -> {
                if (event.status == GATT_SUCCESS) {
                    mtu.set(event.mtu)
                }
            }
            is GattCallbackEvent.ServicesDiscovered -> Unit
            is GattCallbackEvent.DescriptorWrite -> {
                val target = synchronized(opLock) {
                    val op = activeOperation as? PendingOperation.WriteDescriptor
                    if (op != null && op.gatt === event.gatt && op.descriptorUuid == event.descriptorUuid) {
                        activeOperation = null
                        op
                    } else {
                        null
                    }
                }
                target?.deferred?.complete(event.status)
            }
            is GattCallbackEvent.CharacteristicRead -> {
                val target = synchronized(opLock) {
                    val op = activeOperation as? PendingOperation.ReadCharacteristic
                    if (op != null && op.gatt === event.gatt && op.characteristicUuid == event.characteristicUuid) {
                        activeOperation = null
                        op
                    } else {
                        null
                    }
                }
                target?.deferred?.complete(event.status)
            }
            is GattCallbackEvent.CharacteristicWrite -> Unit
            is GattCallbackEvent.CharacteristicChanged -> {
                if (closed.get()) return
                if (event.characteristicUuid != characteristics.notify.uuid) {
                    logger.d(
                        TAG,
                        "Dropping notification from unexpected characteristic=${event.characteristicUuid}",
                    )
                    return
                }
                val bytes = event.value.copyOf()
                runCatching { dataCallback?.invoke(bytes) }.onFailure { err ->
                    logger.w(TAG, "BLE data callback threw on gen=$generation", err)
                }
            }
        }
    }

    suspend fun subscribeNotifications() = withContext(ioDispatcher) {
        operationMutex.withLock {
            ensureOpen()
            val notifyChar = characteristics.notify
            if (!gatt.setCharacteristicNotification(notifyChar.uuid, true)) {
                throw BluetoothException(
                    BluetoothErrorCode.BLE_SUBSCRIBE_FAILED,
                    "setCharacteristicNotification failed for ${notifyChar.uuid}",
                )
            }

            val hasCccd = notifyChar.descriptors.any {
                it.uuid == BluetoothConstants.CLIENT_CHARACTERISTIC_CONFIG_UUID
            }
            if (hasCccd) {
                writeCccdLocked(notifyChar.uuid)
            }

            characteristics.probe?.let { probe ->
                probeSecurityCharacteristicLocked(probe.uuid)
            }
        }
    }

    suspend fun write(data: ByteArray) {
        ensureOpen()
        val maxLen = maxSendLen() ?: throw BluetoothException(
            BluetoothErrorCode.DISCONNECTED,
            "BLE GATT is not connected",
        )
        if (data.size > maxLen) {
            throw BluetoothException(
                BluetoothErrorCode.PACKET_TOO_LONG,
                "BLE packet too long: ${data.size} > $maxLen",
            )
        }

        val request = WriteRequest(
            data = data.copyOf(),
            result = CompletableDeferred(),
        )
        val sendResult = writeQueue.trySend(request)
        if (!sendResult.isSuccess) {
            if (closed.get() || sendResult.isClosed) {
                throw BluetoothException(
                    BluetoothErrorCode.DISCONNECTED,
                    "BLE GATT is disconnected",
                )
            }
            throw BluetoothException(
                BluetoothErrorCode.GATT_BUSY,
                "BLE write queue is full (capacity=${config.maxPendingWrites})",
            )
        }
        request.result.await()
    }

    fun close() {
        closeInternal(manual = true, disconnectError = null)
    }

    private suspend fun writeCccdLocked(notifyUuid: UUID) {
        val opId = nextOperationId.incrementAndGet()
        val deferred = CompletableDeferred<Int>()
        val op = PendingOperation.WriteDescriptor(
            operationId = opId,
            gatt = gatt,
            descriptorUuid = BluetoothConstants.CLIENT_CHARACTERISTIC_CONFIG_UUID,
            deferred = deferred,
        )
        registerOperation(op)
        try {
            val started = gatt.writeDescriptor(
                characteristicUuid = notifyUuid,
                descriptorUuid = BluetoothConstants.CLIENT_CHARACTERISTIC_CONFIG_UUID,
                value = BluetoothConstants.ENABLE_NOTIFICATION_VALUE,
            )
            if (!started) {
                throw BluetoothException(
                    BluetoothErrorCode.GATT_CCCD_FAILED,
                    "BLE CCCD write failed to start",
                )
            }
            val status = withTimeoutOrNull(config.cccdTimeoutMs) {
                deferred.await()
            } ?: throw BluetoothException(
                BluetoothErrorCode.GATT_TIMEOUT,
                "BLE CCCD write timed out after ${config.cccdTimeoutMs}ms",
            )
            if (status != GATT_SUCCESS) {
                throw BluetoothException(
                    BluetoothErrorCode.GATT_CCCD_FAILED,
                    "BLE CCCD write failed with status=$status",
                )
            }
        } finally {
            clearOperationIfSame(opId)
        }
    }

    private suspend fun probeSecurityCharacteristicLocked(probeUuid: UUID) {
        val opId = nextOperationId.incrementAndGet()
        val deferred = CompletableDeferred<Int>()
        val op = PendingOperation.ReadCharacteristic(
            operationId = opId,
            gatt = gatt,
            characteristicUuid = probeUuid,
            deferred = deferred,
        )
        registerOperation(op)
        try {
            val started = runCatching { gatt.readCharacteristic(probeUuid) }.getOrDefault(false)
            if (!started) {
                logger.d(TAG, "BLE service probe read did not start for $probeUuid")
                return
            }
            val status = try {
                withTimeoutOrNull(config.probeTimeoutMs) { deferred.await() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                logger.w(TAG, "BLE service probe read failed: ${err.message}")
                return
            }
            if (status == null) {
                logger.w(TAG, "BLE service probe read timed out after ${config.probeTimeoutMs}ms")
            } else if (status != GATT_SUCCESS) {
                logger.w(TAG, "BLE service probe read returned status=$status")
            }
        } finally {
            clearOperationIfSame(opId)
        }
    }

    private suspend fun drainWriteQueue() {
        for (request in writeQueue) {
            if (request.result.isCancelled) continue
            if (closed.get()) {
                request.result.completeExceptionally(
                    BluetoothException(BluetoothErrorCode.DISCONNECTED, "BLE GATT is disconnected"),
                )
                continue
            }
            try {
                executeSingleWrite(request.data)
                request.result.complete(Unit)
            } catch (ce: CancellationException) {
                request.result.completeExceptionally(
                    BluetoothException(BluetoothErrorCode.DISCONNECTED, "BLE write cancelled"),
                )
                throw ce
            } catch (error: Throwable) {
                request.result.completeExceptionally(error)
            }
        }
    }

    private suspend fun executeSingleWrite(data: ByteArray) {
        operationMutex.withLock {
            ensureOpen()
            val deadlineNs = System.nanoTime() + config.writeTimeoutMs * 1_000_000L
            var attempts = 0
            while (true) {
                ensureOpen()
                val started = gatt.writeCharacteristicNoResponse(characteristics.write.uuid, data)
                if (started) {
                    if (config.writePacingDelayMs > 0L) {
                        delay(config.writePacingDelayMs)
                    }
                    return
                }
                attempts++
                if (attempts > config.writeBusyMaxRetries || System.nanoTime() >= deadlineNs) {
                    throw BluetoothException(
                        BluetoothErrorCode.GATT_BUSY,
                        "BLE write failed to start after $attempts attempt(s)",
                    )
                }
                delay(config.writeBusyRetryDelayMs)
            }
        }
    }

    private fun registerOperation(op: PendingOperation) {
        synchronized(opLock) {
            if (closed.get()) {
                throw BluetoothException(BluetoothErrorCode.DISCONNECTED, "BLE GATT is disconnected")
            }
            activeOperation = op
        }
    }

    private fun clearOperationIfSame(opId: Long) {
        synchronized(opLock) {
            if (activeOperation?.operationId == opId) {
                activeOperation = null
            }
        }
    }

    private fun ensureOpen() {
        if (closed.get()) {
            throw BluetoothException(BluetoothErrorCode.DISCONNECTED, "BLE GATT is disconnected")
        }
    }

    private fun closeInternal(manual: Boolean, disconnectError: Throwable?) {
        if (!closed.compareAndSet(false, true)) return

        val err = disconnectError ?: BluetoothException(
            BluetoothErrorCode.DISCONNECTED,
            "BLE GATT disconnected",
        )

        val inFlight = synchronized(opLock) {
            val current = activeOperation
            activeOperation = null
            current
        }
        inFlight?.fail(err)

        writeQueue.close()
        while (true) {
            val pending = writeQueue.tryReceive().getOrNull() ?: break
            pending.result.completeExceptionally(err)
        }
        connectionScope.cancel()

        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }

        if (!manual && errorReported.compareAndSet(false, true)) {
            runCatching { onDisconnectError(err) }.onFailure { cbErr ->
                logger.w(TAG, "BLE disconnect error callback threw on gen=$generation", cbErr)
            }
        }
    }

    companion object {
        private const val TAG = "GattConnection"
        const val GATT_SUCCESS = 0
    }
}

class GattTransport(
    private val platform: BluetoothPlatform,
    private val scanCoordinator: ScanCoordinator,
    private val config: GattTransportConfig = GattTransportConfig(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val logger: BluetoothLogger = NoopBluetoothLogger,
) {
    private sealed class HandshakeOp {
        abstract val operationId: Long
        abstract val gatt: GattClient
        abstract fun fail(error: Throwable)

        class Connect(
            override val operationId: Long,
            override val gatt: GattClient,
            val deferred: CompletableDeferred<Pair<Boolean, Int>>,
        ) : HandshakeOp() {
            override fun fail(error: Throwable) {
                deferred.completeExceptionally(error)
            }
        }

        class RequestMtu(
            override val operationId: Long,
            override val gatt: GattClient,
            val deferred: CompletableDeferred<Pair<Int, Int>>,
        ) : HandshakeOp() {
            override fun fail(error: Throwable) {
                deferred.completeExceptionally(error)
            }
        }

        class DiscoverServices(
            override val operationId: Long,
            override val gatt: GattClient,
            val deferred: CompletableDeferred<Int>,
        ) : HandshakeOp() {
            override fun fail(error: Throwable) {
                deferred.completeExceptionally(error)
            }
        }
    }

    suspend fun connect(
        generation: Long,
        address: String,
        canCancelDiscovery: Boolean,
        onDisconnectError: (Throwable) -> Unit,
    ): GattConnection = withContext(ioDispatcher) {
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

        val device = scanCoordinator.resolveBleDevice(address, config.resolveTimeoutMs)
        if (canCancelDiscovery) {
            runCatching {
                if (platform.isDiscovering()) {
                    platform.cancelDiscovery()
                }
            }
        }

        val maxAttempts = config.connectAttempts.coerceAtLeast(1)
        var lastError: BluetoothException? = null

        for (attempt in 1..maxAttempts) {
            currentCoroutineContext().ensureActive()
            val opLock = Any()
            val nextOpId = AtomicLong(0L)
            var handshakeOp: HandshakeOp? = null
            var activeConnection: GattConnection? = null
            var currentClient: GattClient? = null
            var earlyConnectEvent: Pair<Boolean, Int>? = null
            val disconnectedDuringHandshake = AtomicBoolean(false)

            val eventHandler: (GattCallbackEvent) -> Unit = { event ->
                val connection = synchronized(opLock) { activeConnection }
                if (connection != null) {
                    connection.handleEvent(event)
                } else {
                    val expectedClient = synchronized(opLock) { currentClient }
                    if (expectedClient == null) {
                        if (event is GattCallbackEvent.ConnectionStateChanged) {
                            synchronized(opLock) {
                                if (!event.connected) {
                                    disconnectedDuringHandshake.set(true)
                                }
                                earlyConnectEvent = event.connected to event.status
                            }
                        }
                    } else if (event.gatt === expectedClient) {
                        when (event) {
                            is GattCallbackEvent.ConnectionStateChanged -> {
                                if (!event.connected) {
                                    disconnectedDuringHandshake.set(true)
                                }
                                val op = synchronized(opLock) {
                                    val current = handshakeOp
                                    if (current is HandshakeOp.Connect && current.gatt === event.gatt) {
                                        handshakeOp = null
                                        current
                                    } else if (!event.connected && current != null && current.gatt === event.gatt) {
                                        handshakeOp = null
                                        current
                                    } else {
                                        null
                                    }
                                }
                                when (op) {
                                    is HandshakeOp.Connect -> op.deferred.complete(event.connected to event.status)
                                    null -> Unit
                                    else -> op.fail(
                                        BluetoothException(
                                            BluetoothErrorCode.DISCONNECTED,
                                            "BLE disconnected during handshake: status=${event.status}",
                                        ),
                                    )
                                }
                            }
                            is GattCallbackEvent.MtuChanged -> {
                                val op = synchronized(opLock) {
                                    val current = handshakeOp as? HandshakeOp.RequestMtu
                                    if (current != null && current.gatt === event.gatt) {
                                        handshakeOp = null
                                        current
                                    } else {
                                        null
                                    }
                                }
                                op?.deferred?.complete(event.mtu to event.status)
                            }
                            is GattCallbackEvent.ServicesDiscovered -> {
                                val op = synchronized(opLock) {
                                    val current = handshakeOp as? HandshakeOp.DiscoverServices
                                    if (current != null && current.gatt === event.gatt) {
                                        handshakeOp = null
                                        current
                                    } else {
                                        null
                                    }
                                }
                                op?.deferred?.complete(event.status)
                            }
                            else -> Unit
                        }
                    }
                }
            }

            val connectOpId = nextOpId.incrementAndGet()
            val connectDeferred = CompletableDeferred<Pair<Boolean, Int>>()
            val client = device.connectGatt(eventHandler)
                ?: throw BluetoothException(
                    BluetoothErrorCode.BLE_CONNECT_FAILED,
                    "connectGatt returned null",
                )
            val clientClosed = AtomicBoolean(false)
            val closeClientOnce = {
                if (clientClosed.compareAndSet(false, true)) {
                    closeClientQuietly(client)
                }
            }
            synchronized(opLock) {
                currentClient = client
                val early = earlyConnectEvent
                if (early != null) {
                    connectDeferred.complete(early)
                } else if (disconnectedDuringHandshake.get()) {
                    connectDeferred.complete(false to -1)
                } else {
                    handshakeOp = HandshakeOp.Connect(connectOpId, client, connectDeferred)
                }
            }

            try {
                val connectOutcome = withTimeoutOrNull(config.connectTimeoutMs) {
                    connectDeferred.await()
                }
                synchronized(opLock) {
                    if (handshakeOp?.operationId == connectOpId) handshakeOp = null
                }

                if (connectOutcome == null) {
                    closeClientOnce()
                    throw BluetoothException(
                        BluetoothErrorCode.CONNECT_TIMEOUT,
                        "BLE GATT connection timed out after ${config.connectTimeoutMs}ms",
                    )
                }

                val (isConnected, connectStatus) = connectOutcome
                if (!isConnected || connectStatus != GattConnection.GATT_SUCCESS) {
                    closeClientOnce()
                    lastError = BluetoothException(
                        BluetoothErrorCode.GATT_ERROR,
                        "BLE GATT connect failed with status=$connectStatus",
                    )
                    if (attempt < maxAttempts) {
                        logger.w(
                            TAG,
                            "BLE GATT connection failed immediately (status=$connectStatus); retrying ($attempt/$maxAttempts)",
                        )
                        delay(config.connectRetryDelayMs)
                        continue
                    }
                    throw lastError
                }

                // Connected! Negotiate MTU (best effort, falls back to default 23 on failure/timeout).
                val acceptedMtu = requestMtu(client, nextOpId, opLock, { handshakeOp = it }, { handshakeOp })

                // Discover services with explicit timeout and op ID matching.
                discoverServices(client, nextOpId, opLock, { handshakeOp = it }, { handshakeOp })

                val characteristics = extractBleCharacteristics(client.services())
                    ?: throw BluetoothException(
                        BluetoothErrorCode.GATT_CHARACTERISTIC_NOT_FOUND,
                        "BLE VSCP characteristics not found",
                    )

                val connection = GattConnection(
                    generation = generation,
                    device = device,
                    gatt = client,
                    characteristics = characteristics,
                    initialMtu = acceptedMtu,
                    config = config,
                    ioDispatcher = ioDispatcher,
                    logger = logger,
                    onDisconnectError = onDisconnectError,
                )
                val lostAfterHandshake = synchronized(opLock) {
                    activeConnection = connection
                    disconnectedDuringHandshake.get()
                }
                if (lostAfterHandshake) {
                    connection.close()
                    throw BluetoothException(
                        BluetoothErrorCode.DISCONNECTED,
                        "BLE disconnected right after handshake",
                    )
                }
                logger.i(TAG, "BLE GATT connected to ${device.address} (mtu=$acceptedMtu, gen=$generation)")
                return@withContext connection
            } catch (ce: CancellationException) {
                closeClientOnce()
                throw ce
            } catch (btErr: BluetoothException) {
                closeClientOnce()
                throw btErr
            } catch (error: Throwable) {
                closeClientOnce()
                throw BluetoothException(
                    BluetoothErrorCode.BLE_CONNECT_FAILED,
                    error.message ?: error.toString(),
                    error,
                )
            }
        }

        throw lastError ?: BluetoothException(
            BluetoothErrorCode.BLE_CONNECT_FAILED,
            "BLE GATT connection failed",
        )
    }

    private suspend fun requestMtu(
        client: GattClient,
        nextOpId: AtomicLong,
        opLock: Any,
        setOp: (HandshakeOp?) -> Unit,
        getOp: () -> HandshakeOp?,
    ): Int {
        val opId = nextOpId.incrementAndGet()
        val deferred = CompletableDeferred<Pair<Int, Int>>()
        synchronized(opLock) {
            setOp(HandshakeOp.RequestMtu(opId, client, deferred))
        }
        return try {
            if (!client.requestMtu(BluetoothConstants.BLE_REQUESTED_MTU)) {
                BluetoothConstants.BLE_DEFAULT_MTU
            } else {
                val res = withTimeoutOrNull(config.mtuTimeoutMs) { deferred.await() }
                if (res != null && res.second == GattConnection.GATT_SUCCESS) {
                    res.first
                } else {
                    BluetoothConstants.BLE_DEFAULT_MTU
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            logger.w(TAG, "BLE requestMtu failed, falling back to default MTU: ${err.message}")
            BluetoothConstants.BLE_DEFAULT_MTU
        } finally {
            synchronized(opLock) {
                if (getOp()?.operationId == opId) setOp(null)
            }
        }
    }

    private suspend fun discoverServices(
        client: GattClient,
        nextOpId: AtomicLong,
        opLock: Any,
        setOp: (HandshakeOp?) -> Unit,
        getOp: () -> HandshakeOp?,
    ) {
        val opId = nextOpId.incrementAndGet()
        val deferred = CompletableDeferred<Int>()
        synchronized(opLock) {
            setOp(HandshakeOp.DiscoverServices(opId, client, deferred))
        }
        try {
            if (!client.discoverServices()) {
                throw BluetoothException(
                    BluetoothErrorCode.GATT_ERROR,
                    "BLE discoverServices failed to start",
                )
            }
            val status = withTimeoutOrNull(config.serviceDiscoveryTimeoutMs) {
                deferred.await()
            } ?: throw BluetoothException(
                BluetoothErrorCode.GATT_TIMEOUT,
                "BLE service discovery timed out after ${config.serviceDiscoveryTimeoutMs}ms",
            )
            if (status != GattConnection.GATT_SUCCESS) {
                throw BluetoothException(
                    BluetoothErrorCode.GATT_ERROR,
                    "BLE service discovery failed with status=$status",
                )
            }
        } finally {
            synchronized(opLock) {
                if (getOp()?.operationId == opId) setOp(null)
            }
        }
    }

    private fun closeClientQuietly(client: GattClient) {
        runCatching { client.disconnect() }
        runCatching { client.close() }
    }

    companion object {
        private const val TAG = "GattTransport"
    }
}
