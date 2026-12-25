package com.astralsight.astrobox.plugin.btclassic_spp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

enum class RfcommSecurity {
    INSECURE,
    SECURE,
}

sealed class SppConnectCandidate {
    abstract val security: RfcommSecurity
    abstract val timeoutMs: Long

    data class SdpUuid(
        val uuid: UUID,
        override val security: RfcommSecurity,
        override val timeoutMs: Long = 6_000L,
    ) : SppConnectCandidate()

    data class FallbackChannel(
        val channel: Int,
        override val security: RfcommSecurity,
        override val timeoutMs: Long,
    ) : SppConnectCandidate()
}

data class SppCandidateFailure(
    val candidate: SppConnectCandidate,
    val reason: String,
)

data class SppTransportConfig(
    val sdpPollAttempts: Int = 20,
    val sdpPollIntervalMs: Long = 100L,
    val sdpConnectTimeoutMs: Long = 6_000L,
    val primaryChannelTimeoutMs: Long = 8_000L,
    val secondaryChannelTimeoutMs: Long = 6_000L,
    val writeTimeoutMs: Long = 10_000L,
    val bondTimeoutMs: Long = 30_000L,
)

internal fun buildSppCandidates(
    sdpUuid: UUID?,
    fallbackChannels: List<Int>,
    config: SppTransportConfig = SppTransportConfig(),
): List<SppConnectCandidate> {
    val candidates = mutableListOf<SppConnectCandidate>()
    if (sdpUuid != null) {
        candidates += SppConnectCandidate.SdpUuid(
            uuid = sdpUuid,
            security = RfcommSecurity.INSECURE,
            timeoutMs = config.sdpConnectTimeoutMs,
        )
        candidates += SppConnectCandidate.SdpUuid(
            uuid = sdpUuid,
            security = RfcommSecurity.SECURE,
            timeoutMs = config.sdpConnectTimeoutMs,
        )
    }
    for (channel in sanitizeFallbackChannels(fallbackChannels)) {
        val timeout = if (channel == 5) {
            config.primaryChannelTimeoutMs
        } else {
            config.secondaryChannelTimeoutMs
        }
        candidates += SppConnectCandidate.FallbackChannel(
            channel = channel,
            security = RfcommSecurity.INSECURE,
            timeoutMs = timeout,
        )
        candidates += SppConnectCandidate.FallbackChannel(
            channel = channel,
            security = RfcommSecurity.SECURE,
            timeoutMs = timeout,
        )
    }
    return candidates
}

class SppConnection(
    val generation: Long,
    val device: RemoteBluetoothDevice,
    private val socket: TransportSocket,
    private val inputStream: InputStream,
    private val outputStream: OutputStream,
    private val config: SppTransportConfig,
    private val ioDispatcher: CoroutineDispatcher,
    private val logger: BluetoothLogger,
    private val onDisconnectError: (Throwable) -> Unit,
) {
    private val closed = AtomicBoolean(false)
    private val errorReported = AtomicBoolean(false)
    private val readingStarted = AtomicBoolean(false)
    private val writeMutex = Mutex()
    @Volatile
    private var readerThread: Thread? = null

    val isOpen: Boolean
        get() = !closed.get() && socket.isConnected

    val deviceInfo: BluetoothDeviceInfo
        get() = BluetoothDeviceInfo(name = device.name, address = device.address)

    fun maxSendLen(): Int? = if (isOpen) BluetoothConstants.SPP_STREAM_WRITE_HINT else null

    fun startReading(onData: (ByteArray) -> Unit) {
        if (closed.get()) {
            throw BluetoothException(BluetoothErrorCode.DISCONNECTED, "SPP connection is already closed")
        }
        if (!readingStarted.compareAndSet(false, true)) {
            return
        }

        val ownedInput = this.inputStream
        val thread = Thread({
            val buf = ByteArray(BluetoothConstants.SPP_READ_BUFFER_SIZE)
            var failure: Throwable? = null
            try {
                while (!closed.get() && !Thread.currentThread().isInterrupted) {
                    val len = ownedInput.read(buf)
                    if (len <= 0) {
                        if (!closed.get()) {
                            failure = BluetoothException(
                                BluetoothErrorCode.DISCONNECTED,
                                "SPP connection closed by peer",
                            )
                        }
                        break
                    }
                    val packet = buf.copyOf(len)
                    if (!closed.get()) {
                        // Deliver off main thread and isolate downstream Channel exceptions
                        // so a closed/throwing callback never kills the read loop unexpectedly.
                        runCatching { onData(packet) }.onFailure { err ->
                            logger.w(TAG, "SPP data callback threw on gen=$generation", err)
                        }
                    }
                }
            } catch (ioe: IOException) {
                if (!closed.get()) {
                    failure = ioe
                }
            } catch (t: Throwable) {
                if (!closed.get()) {
                    failure = t
                }
            } finally {
                if (!closed.get()) {
                    val err = failure ?: BluetoothException(
                        BluetoothErrorCode.DISCONNECTED,
                        "SPP connection closed by peer",
                    )
                    closeAndReportOnce(err)
                }
            }
        }, "bt-spp-reader-${device.address}-g$generation")
        thread.isDaemon = true
        readerThread = thread
        thread.start()
    }

    suspend fun write(data: ByteArray) = withContext(ioDispatcher) {
        writeMutex.withLock {
            if (closed.get() || !socket.isConnected) {
                throw BluetoothException(
                    BluetoothErrorCode.DISCONNECTED,
                    "SPP device ${device.address} is not connected",
                )
            }
            val timedOut = AtomicBoolean(false)
            val ownedOutput = outputStream
            try {
                coroutineScope {
                    val watchdog = launch(ioDispatcher) {
                        delay(config.writeTimeoutMs)
                        timedOut.set(true)
                        logger.w(
                            TAG,
                            "SPP write timed out after ${config.writeTimeoutMs}ms on ${device.address} (gen=$generation)",
                        )
                        closeQuietly()
                    }
                    try {
                        // Synchronous write preserves real RFCOMM credit backpressure.
                        ownedOutput.write(data)
                    } finally {
                        watchdog.cancel()
                    }
                }
            } catch (ce: CancellationException) {
                closeQuietly()
                throw ce
            } catch (ioe: IOException) {
                val err = if (timedOut.get()) {
                    BluetoothException(
                        BluetoothErrorCode.WRITE_TIMEOUT,
                        "SPP write timed out after ${config.writeTimeoutMs}ms",
                        ioe,
                    )
                } else {
                    BluetoothException(
                        BluetoothErrorCode.WRITE_FAILED,
                        ioe.message ?: "SPP write failed",
                        ioe,
                    )
                }
                closeAndReportOnce(err)
                throw err
            }

            if (timedOut.get()) {
                val err = BluetoothException(
                    BluetoothErrorCode.WRITE_TIMEOUT,
                    "SPP write timed out after ${config.writeTimeoutMs}ms",
                )
                closeAndReportOnce(err)
                throw err
            }
        }
    }

    fun close() {
        closeQuietly()
    }

    private fun closeAndReportOnce(error: Throwable) {
        closeQuietly()
        if (errorReported.compareAndSet(false, true)) {
            runCatching { onDisconnectError(error) }.onFailure { cbErr ->
                logger.w(TAG, "SPP disconnect error callback threw on gen=$generation", cbErr)
            }
        }
    }

    private fun closeQuietly() {
        if (!closed.compareAndSet(false, true)) return
        readerThread?.let { t ->
            if (t !== Thread.currentThread()) {
                t.interrupt()
            }
        }
        readerThread = null
        runCatching { inputStream.close() }
        runCatching { outputStream.close() }
        runCatching { socket.close() }
    }

    companion object {
        private const val TAG = "SppConnection"
    }
}

class SppTransport(
    private val platform: BluetoothPlatform,
    private val config: SppTransportConfig = SppTransportConfig(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val logger: BluetoothLogger = NoopBluetoothLogger,
) {
    suspend fun connect(
        generation: Long,
        address: String,
        removeBond: Boolean,
        fallbackChannels: List<Int>,
        canCancelDiscovery: Boolean,
        onDisconnectError: (Throwable) -> Unit,
    ): SppConnection = withContext(ioDispatcher) {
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

        val normalized = normalizeBluetoothAddress(address)
        val device = try {
            platform.getRemoteDevice(normalized)
        } catch (iae: IllegalArgumentException) {
            throw BluetoothException(
                BluetoothErrorCode.INVALID_ADDRESS,
                "Invalid MAC address: ${iae.message}",
                iae,
            )
        }

        if (canCancelDiscovery) {
            runCatching {
                if (platform.isDiscovering()) {
                    platform.cancelDiscovery()
                }
            }
        }

        val bondReady = prepareSppBond(
            sdk = platform.sdkInt,
            removeBond = removeBond,
            state = { device.bondState },
            unpair = { device.removeBond() },
            pair = { device.createBond() },
            timeoutMs = config.bondTimeoutMs,
        )
        if (!bondReady) {
            logger.w(TAG, "SPP pairing failed or timed out for $normalized (state=${device.bondState})")
            throw BluetoothException(BluetoothErrorCode.PAIRING_FAILED, PAIRING_FAILED)
        }

        currentCoroutineContext().ensureActive()

        val sdpUuid = fetchSppUuid(device)
        val candidates = buildSppCandidates(sdpUuid, fallbackChannels, config)
        val failures = mutableListOf<SppCandidateFailure>()

        for (candidate in candidates) {
            currentCoroutineContext().ensureActive()
            val socket = try {
                createCandidateSocket(device, candidate)
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                val reason = error.message ?: error.toString()
                failures += SppCandidateFailure(candidate, reason)
                logger.d(TAG, "SPP candidate $candidate socket creation failed: $reason")
                continue
            }

            try {
                connectSocketWithTimeout(socket, candidate.timeoutMs)
                val connection = SppConnection(
                    generation = generation,
                    device = device,
                    socket = socket,
                    inputStream = socket.inputStream,
                    outputStream = socket.outputStream,
                    config = config,
                    ioDispatcher = ioDispatcher,
                    logger = logger,
                    onDisconnectError = onDisconnectError,
                )
                logger.i(TAG, "SPP connected to $normalized via $candidate (gen=$generation)")
                return@withContext connection
            } catch (ce: CancellationException) {
                runCatching { socket.close() }
                throw ce
            } catch (error: Throwable) {
                runCatching { socket.close() }
                val reason = error.message ?: error.toString()
                failures += SppCandidateFailure(candidate, reason)
                logger.d(TAG, "SPP candidate $candidate failed: $reason")
            }
        }

        val summary = failures.joinToString("; ") { "${it.candidate}: ${it.reason}" }
        throw BluetoothException(
            BluetoothErrorCode.CONNECT_FAILED,
            "No SPP channel/UUID available ($summary)",
        )
    }

    private suspend fun fetchSppUuid(device: RemoteBluetoothDevice): UUID? {
        val fetched = runCatching { device.fetchUuidsWithSdp() }.getOrDefault(false)
        if (!fetched) {
            return device.cachedUuids().firstOrNull {
                it.toString().startsWith(BluetoothConstants.SPP_UUID_PREFIX, ignoreCase = true)
            }
        }
        repeat(config.sdpPollAttempts) {
            currentCoroutineContext().ensureActive()
            val uuid = device.cachedUuids().firstOrNull {
                it.toString().startsWith(BluetoothConstants.SPP_UUID_PREFIX, ignoreCase = true)
            }
            if (uuid != null) return uuid
            delay(config.sdpPollIntervalMs)
        }
        return null
    }

    private fun createCandidateSocket(
        device: RemoteBluetoothDevice,
        candidate: SppConnectCandidate,
    ): TransportSocket {
        return when (candidate) {
            is SppConnectCandidate.SdpUuid -> when (candidate.security) {
                RfcommSecurity.INSECURE -> device.createInsecureRfcommSocketToServiceRecord(candidate.uuid)
                RfcommSecurity.SECURE -> device.createRfcommSocketToServiceRecord(candidate.uuid)
            }
            is SppConnectCandidate.FallbackChannel -> when (candidate.security) {
                RfcommSecurity.INSECURE -> device.createInsecureRfcommSocket(candidate.channel)
                RfcommSecurity.SECURE -> device.createRfcommSocket(candidate.channel)
            }
        }
    }

    private suspend fun connectSocketWithTimeout(socket: TransportSocket, timeoutMs: Long) {
        val timedOut = AtomicBoolean(false)
        try {
            coroutineScope {
                val watchdog = launch(ioDispatcher) {
                    delay(timeoutMs)
                    timedOut.set(true)
                    runCatching { socket.close() }
                }
                val cancelGuard = launch(ioDispatcher) {
                    try {
                        kotlinx.coroutines.awaitCancellation()
                    } finally {
                        if (!socket.isConnected) {
                            runCatching { socket.close() }
                        }
                    }
                }
                try {
                    socket.connect()
                } finally {
                    watchdog.cancel()
                    cancelGuard.cancel()
                }
            }
        } catch (ce: CancellationException) {
            runCatching { socket.close() }
            throw ce
        } catch (ioe: IOException) {
            if (timedOut.get()) {
                throw BluetoothException(
                    BluetoothErrorCode.CONNECT_TIMEOUT,
                    "RFCOMM connect timed out after ${timeoutMs}ms",
                    ioe,
                )
            }
            throw ioe
        }
        if (timedOut.get() || !socket.isConnected) {
            throw BluetoothException(
                BluetoothErrorCode.CONNECT_TIMEOUT,
                "RFCOMM connect timed out after ${timeoutMs}ms",
            )
        }
    }

    companion object {
        private const val TAG = "SppTransport"
    }
}
