package com.astralsight.astrobox.plugin.btclassic_spp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

enum class SessionState {
    Idle,
    Connecting,
    ConnectedSpp,
    ConnectedBle,
    Closing,
    Failed,
}

class DeviceSession(
    val normalizedAddress: String,
    private val sppTransport: SppTransport,
    private val gattTransport: GattTransport,
    private val logger: BluetoothLogger = NoopBluetoothLogger,
) {
    private val stateLock = Any()
    private val lifecycleMutex = Mutex()
    private val generationCounter = AtomicLong(0L)

    private var state: SessionState = SessionState.Idle
    private var currentGeneration: Long = 0L
    private var activeConnectJob: Job? = null
    private var sppConnection: SppConnection? = null
    private var gattConnection: GattConnection? = null
    private var dataListener: DataListener? = null
    private var onConnectedCallback: (() -> Unit)? = null
    private var connectedCallbackDeliveredGen: Long = 0L

    fun state(): SessionState = synchronized(stateLock) { state }

    fun generation(): Long = synchronized(stateLock) { currentGeneration }

    fun canEvict(): Boolean = synchronized(stateLock) {
        state == SessionState.Idle &&
            sppConnection == null &&
            gattConnection == null &&
            activeConnectJob == null &&
            onConnectedCallback == null &&
            dataListener == null
    }

    fun setOnConnectedListener(callback: () -> Unit) {
        val invokeNow = synchronized(stateLock) {
            onConnectedCallback = callback
            val connected = state == SessionState.ConnectedSpp || state == SessionState.ConnectedBle
            if (connected && connectedCallbackDeliveredGen != currentGeneration) {
                connectedCallbackDeliveredGen = currentGeneration
                onConnectedCallback = null
                true
            } else {
                false
            }
        }
        if (invokeNow) {
            runCatching { callback() }.onFailure { err ->
                logger.w(TAG, "onConnected callback threw for $normalizedAddress", err)
            }
        }
    }

    fun setDataListener(listener: DataListener) {
        synchronized(stateLock) {
            dataListener = listener
        }
    }

    fun getConnectedDeviceInfo(): BluetoothDeviceInfo? = synchronized(stateLock) {
        sppConnection?.takeIf { it.isOpen }?.deviceInfo
            ?: gattConnection?.takeIf { it.isOpen }?.deviceInfo
    }

    fun getMaxSendLen(): Int? = synchronized(stateLock) {
        sppConnection?.takeIf { it.isOpen }?.maxSendLen()
    }

    fun getBleMaxSendLen(): Int? = synchronized(stateLock) {
        gattConnection?.takeIf { it.isOpen }?.maxSendLen()
    }

    suspend fun connectSpp(
        rawAddress: String,
        removeBond: Boolean,
        fallbackChannels: List<Int>,
        canCancelDiscovery: Boolean,
    ): SppConnectDiagnostics? {
        val gen = beginGenerationAndCancelInFlight()
        lifecycleMutex.withLock {
            val attemptJob: CompletableJob = Job(currentCoroutineContext()[Job])
            val previousTransports = synchronized(stateLock) {
                if (currentGeneration != gen) {
                    attemptJob.cancel()
                    throw BluetoothException(
                        BluetoothErrorCode.OPERATION_CANCELLED,
                        "SPP connect superseded by newer operation",
                    )
                }
                val oldSpp = sppConnection
                val oldGatt = gattConnection
                sppConnection = null
                gattConnection = null
                state = SessionState.Connecting
                activeConnectJob = attemptJob
                oldSpp to oldGatt
            }
            closeTransportsQuietly(previousTransports.first, previousTransports.second)

            try {
                val connection = withContext(attemptJob) {
                    sppTransport.connect(
                        generation = gen,
                        address = rawAddress,
                        removeBond = removeBond,
                        fallbackChannels = fallbackChannels,
                        canCancelDiscovery = canCancelDiscovery,
                        onDisconnectError = { error -> handleTransportDisconnect(gen, error) },
                    )
                }

                val callbackToFire: (() -> Unit)? = synchronized(stateLock) {
                    if (currentGeneration != gen) {
                        null
                    } else {
                        sppConnection = connection
                        activeConnectJob = null
                        state = SessionState.ConnectedSpp
                        val cb = onConnectedCallback
                        if (cb != null) {
                            onConnectedCallback = null
                            connectedCallbackDeliveredGen = gen
                        }
                        cb
                    }
                }

                if (synchronized(stateLock) { currentGeneration != gen }) {
                    connection.close()
                    throw BluetoothException(
                        BluetoothErrorCode.OPERATION_CANCELLED,
                        "SPP connect superseded before completion",
                    )
                }

                callbackToFire?.let { cb ->
                    runCatching { cb() }.onFailure { err ->
                        logger.w(TAG, "onConnected callback threw for $normalizedAddress", err)
                    }
                }
                return connection.connectDiagnostics
            } catch (ce: CancellationException) {
                val superseded = synchronized(stateLock) {
                    if (activeConnectJob === attemptJob) {
                        activeConnectJob = null
                    }
                    if (currentGeneration == gen) {
                        if (state == SessionState.Connecting) {
                            state = SessionState.Idle
                        }
                        false
                    } else {
                        true
                    }
                }
                if (superseded) {
                    currentCoroutineContext().ensureActive()
                    throw BluetoothException(
                        BluetoothErrorCode.OPERATION_CANCELLED,
                        ce.message ?: "SPP connect cancelled",
                        ce,
                    )
                }
                throw ce
            } catch (error: Throwable) {
                synchronized(stateLock) {
                    if (activeConnectJob === attemptJob) {
                        activeConnectJob = null
                    }
                    if (currentGeneration == gen) {
                        state = SessionState.Failed
                    }
                }
                throw error
            } finally {
                attemptJob.complete()
            }
        }
    }

    suspend fun connectBle(
        rawAddress: String,
        canCancelDiscovery: Boolean,
    ) {
        val gen = beginGenerationAndCancelInFlight()
        lifecycleMutex.withLock {
            val attemptJob: CompletableJob = Job(currentCoroutineContext()[Job])
            val previousTransports = synchronized(stateLock) {
                if (currentGeneration != gen) {
                    attemptJob.cancel()
                    throw BluetoothException(
                        BluetoothErrorCode.OPERATION_CANCELLED,
                        "BLE connect superseded by newer operation",
                    )
                }
                val oldSpp = sppConnection
                val oldGatt = gattConnection
                sppConnection = null
                gattConnection = null
                state = SessionState.Connecting
                activeConnectJob = attemptJob
                oldSpp to oldGatt
            }
            closeTransportsQuietly(previousTransports.first, previousTransports.second)

            try {
                val connection = withContext(attemptJob) {
                    gattTransport.connect(
                        generation = gen,
                        address = rawAddress,
                        canCancelDiscovery = canCancelDiscovery,
                        onDisconnectError = { error -> handleTransportDisconnect(gen, error) },
                    )
                }
                connection.setDataCallback { bytes ->
                    deliverData(gen, bytes)
                }

                val callbackToFire: (() -> Unit)? = synchronized(stateLock) {
                    if (currentGeneration != gen) {
                        null
                    } else {
                        gattConnection = connection
                        activeConnectJob = null
                        state = SessionState.ConnectedBle
                        val cb = onConnectedCallback
                        if (cb != null) {
                            onConnectedCallback = null
                            connectedCallbackDeliveredGen = gen
                        }
                        cb
                    }
                }

                if (synchronized(stateLock) { currentGeneration != gen }) {
                    connection.close()
                    throw BluetoothException(
                        BluetoothErrorCode.OPERATION_CANCELLED,
                        "BLE connect superseded before completion",
                    )
                }

                callbackToFire?.let { cb ->
                    runCatching { cb() }.onFailure { err ->
                        logger.w(TAG, "onConnected callback threw for $normalizedAddress", err)
                    }
                }
            } catch (ce: CancellationException) {
                val superseded = synchronized(stateLock) {
                    if (activeConnectJob === attemptJob) {
                        activeConnectJob = null
                    }
                    if (currentGeneration == gen) {
                        if (state == SessionState.Connecting) {
                            state = SessionState.Idle
                        }
                        false
                    } else {
                        true
                    }
                }
                if (superseded) {
                    currentCoroutineContext().ensureActive()
                    throw BluetoothException(
                        BluetoothErrorCode.OPERATION_CANCELLED,
                        ce.message ?: "BLE connect cancelled",
                        ce,
                    )
                }
                throw ce
            } catch (error: Throwable) {
                synchronized(stateLock) {
                    if (activeConnectJob === attemptJob) {
                        activeConnectJob = null
                    }
                    if (currentGeneration == gen) {
                        state = SessionState.Failed
                    }
                }
                throw error
            } finally {
                attemptJob.complete()
            }
        }
    }

    fun startSppSubscription() {
        val (connection, gen) = synchronized(stateLock) {
            val conn = sppConnection?.takeIf { it.isOpen }
                ?: throw BluetoothException(
                    BluetoothErrorCode.DISCONNECTED,
                    "SPP device $normalizedAddress is not connected",
                )
            conn to conn.generation
        }
        connection.startReading { bytes ->
            deliverData(gen, bytes)
        }
    }

    suspend fun startBleSubscription() {
        val connection = synchronized(stateLock) {
            gattConnection?.takeIf { it.isOpen }
                ?: throw BluetoothException(
                    BluetoothErrorCode.DISCONNECTED,
                    "BLE device $normalizedAddress is not connected",
                )
        }
        connection.subscribeNotifications()
    }

    suspend fun sendSpp(data: ByteArray) {
        val connection = synchronized(stateLock) {
            sppConnection?.takeIf { it.isOpen }
                ?: throw BluetoothException(
                    BluetoothErrorCode.DISCONNECTED,
                    "SPP device $normalizedAddress is not connected",
                )
        }
        connection.write(data)
    }

    suspend fun sendBle(data: ByteArray) {
        val connection = synchronized(stateLock) {
            gattConnection?.takeIf { it.isOpen }
                ?: throw BluetoothException(
                    BluetoothErrorCode.DISCONNECTED,
                    "BLE device $normalizedAddress is not connected",
                )
        }
        connection.write(data)
    }

    suspend fun disconnect() {
        val gen = beginGenerationAndCancelInFlight(closing = true)
        lifecycleMutex.withLock {
            val toClose = synchronized(stateLock) {
                if (currentGeneration != gen) {
                    return@withLock
                }
                val oldSpp = sppConnection
                val oldGatt = gattConnection
                sppConnection = null
                gattConnection = null
                activeConnectJob = null
                onConnectedCallback = null
                dataListener = null
                state = SessionState.Idle
                oldSpp to oldGatt
            }
            closeTransportsQuietly(toClose.first, toClose.second)
        }
    }

    /** Non-suspending teardown used during Activity/Plugin onDestroy. */
    fun forceCloseImmediate() {
        val (jobToCancel, oldSpp, oldGatt) = synchronized(stateLock) {
            currentGeneration = generationCounter.incrementAndGet()
            val j = activeConnectJob
            val s = sppConnection
            val g = gattConnection
            activeConnectJob = null
            sppConnection = null
            gattConnection = null
            onConnectedCallback = null
            dataListener = null
            state = SessionState.Idle
            Triple(j, s, g)
        }
        jobToCancel?.cancel(CancellationException("Bluetooth plugin destroyed"))
        closeTransportsQuietly(oldSpp, oldGatt)
    }

    private fun beginGenerationAndCancelInFlight(closing: Boolean = false): Long {
        val gen = generationCounter.incrementAndGet()
        val previousJob = synchronized(stateLock) {
            currentGeneration = gen
            val job = activeConnectJob
            activeConnectJob = null
            if (closing) {
                state = SessionState.Closing
            }
            job
        }
        previousJob?.cancel(CancellationException("Superseded by generation $gen"))
        return gen
    }

    private fun deliverData(gen: Long, bytes: ByteArray) {
        val listener = synchronized(stateLock) {
            if (currentGeneration != gen) null else dataListener
        } ?: return
        runCatching { listener.onDataReceived(bytes) }.onFailure { err ->
            logger.w(TAG, "Data listener onDataReceived threw for $normalizedAddress (gen=$gen)", err)
        }
    }

    private fun handleTransportDisconnect(gen: Long, error: Throwable) {
        val listener = synchronized(stateLock) {
            if (currentGeneration != gen) {
                logger.d(TAG, "Ignoring stale disconnect error for $normalizedAddress (gen=$gen, current=$currentGeneration)")
                return
            }
            sppConnection = null
            gattConnection = null
            state = SessionState.Failed
            dataListener
        }
        if (listener != null) {
            runCatching { listener.onError(error) }.onFailure { err ->
                logger.w(TAG, "Data listener onError threw for $normalizedAddress (gen=$gen)", err)
            }
        }
    }

    private fun closeTransportsQuietly(spp: SppConnection?, gatt: GattConnection?) {
        spp?.let { runCatching { it.close() } }
        gatt?.let { runCatching { it.close() } }
    }

    companion object {
        private const val TAG = "DeviceSession"
    }
}
