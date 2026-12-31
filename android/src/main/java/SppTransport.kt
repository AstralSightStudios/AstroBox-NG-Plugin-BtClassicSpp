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

data class SppConnectDiagnostics(
    val bondBefore: Int,
    val bondAfter: Int,
    val unpairAttempted: Boolean,
    val unpairSucceeded: Boolean,
    val candidate: String,
)

data class SppTransportConfig(
    val sdpPollAttempts: Int = 20,
    val sdpPollIntervalMs: Long = 100L,
    val sdpConnectTimeoutMs: Long = 6_000L,
    val primaryChannelTimeoutMs: Long = 8_000L,
    val secondaryChannelTimeoutMs: Long = 6_000L,
    val writeTimeoutMs: Long = 10_000L,
    val bondTimeoutMs: Long = 30_000L,
    val postUnpairSettleMs: Long = 500L,
)

internal fun buildSppCandidates(
    sdpUuid: UUID?,
    fallbackChannels: List<Int>,
    config: SppTransportConfig = SppTransportConfig(),
    preferSecureFirst: Boolean = false,
): List<SppConnectCandidate> {
    val securityOrder = if (preferSecureFirst) {
        listOf(RfcommSecurity.SECURE, RfcommSecurity.INSECURE)
    } else {
        listOf(RfcommSecurity.INSECURE, RfcommSecurity.SECURE)
    }
    val candidates = mutableListOf<SppConnectCandidate>()
    if (sdpUuid != null) {
        for (security in securityOrder) {
            candidates += SppConnectCandidate.SdpUuid(
                uuid = sdpUuid,
                security = security,
                timeoutMs = config.sdpConnectTimeoutMs,
            )
        }
    }
    for (channel in sanitizeFallbackChannels(fallbackChannels)) {
        val timeout = if (channel == 5) {
            config.primaryChannelTimeoutMs
        } else {
            config.secondaryChannelTimeoutMs
        }
        for (security in securityOrder) {
            candidates += SppConnectCandidate.FallbackChannel(
                channel = channel,
                security = security,
                timeoutMs = timeout,
            )
        }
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
    val connectDiagnostics: SppConnectDiagnostics? = null,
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

        val bondStateBefore = device.bondState
        logger.i(
            TAG,
            "SPP connect start addr=$normalized gen=$generation sdk=${platform.sdkInt} removeBond=$removeBond bondBefore=$bondStateBefore fallback=$fallbackChannels",
        )

        var unpairAttempted = false
        var unpairSucceeded = false
        val bondReady = prepareSppBond(
            sdk = platform.sdkInt,
            removeBond = removeBond,
            state = { device.bondState },
            unpair = {
                unpairAttempted = true
                val ok = device.removeBond()
                unpairSucceeded = ok
                ok
            },
            pair = { device.createBond() },
            timeoutMs = config.bondTimeoutMs,
            postUnpairSettleMs = config.postUnpairSettleMs,
        )
        if (!bondReady) {
            logger.w(TAG, "SPP pairing failed or timed out for $normalized (before=$bondStateBefore, after=${device.bondState})")
            throw BluetoothException(BluetoothErrorCode.PAIRING_FAILED, PAIRING_FAILED)
        }

        currentCoroutineContext().ensureActive()

        val bondStateAfter = device.bondState
        val isUnbonded = bondStateAfter != android.bluetooth.BluetoothDevice.BOND_BONDED
        val sanitizedFallback = sanitizeFallbackChannels(fallbackChannels)
        // 未配对态（尤其是刚刚 removeBond 完）直接调 fetchUuidsWithSdp() 会向设备多发一次未加密的 ACL+SDP 连接请求，
        // 且刚取消配对时缓存为空；有已知 fallback 通道时只读本地缓存，避免多发一次连接请求。
        val sdpUuid = if (isUnbonded && sanitizedFallback.isNotEmpty()) {
            readCachedSppUuid(device)
        } else {
            fetchSppUuid(device)
        }
        // 始终优先 INSECURE RFCOMM（对齐 2.2.7 稳定策略）：removeBond() 刚清掉系统配对后如果
        // 立刻优先 SECURE，会把设备重新绑回系统蓝牙（BOND_BONDED），导致 HyperOS / 小米运动健康
        // 或系统蓝牙栈再次抢链引发 1–3 秒断连；仅在 INSECURE 失败时再回退到 SECURE。
        val candidates = buildSppCandidates(
            sdpUuid = sdpUuid,
            fallbackChannels = sanitizedFallback,
            config = config,
            preferSecureFirst = false,
        )
        logger.i(
            TAG,
            "SPP candidates ready addr=$normalized gen=$generation bondAfter=$bondStateAfter unpairAttempted=$unpairAttempted unpairSucceeded=$unpairSucceeded preferSecure=false sdpUuid=$sdpUuid count=${candidates.size}",
        )
        val failures = mutableListOf<SppCandidateFailure>()

        val firstPass = tryCandidates(
            device = device,
            normalized = normalized,
            generation = generation,
            bondStateBefore = bondStateBefore,
            unpairAttempted = unpairAttempted,
            unpairSucceeded = unpairSucceeded,
            candidates = candidates,
            failures = failures,
            onDisconnectError = onDisconnectError,
        )
        if (firstPass != null) {
            return@withContext firstPass
        }

        // 兜底：部分 Android 10+ 设备在 removeBond 后若 INSECURE/SECURE 首轮均失败且仍停留在
        // BOND_NONE，说明设备或 ROM 需要先显式建立系统配对，再尝试连接一次。
        if (
            removeBond &&
            platform.sdkInt >= android.os.Build.VERSION_CODES.Q &&
            device.bondState == android.bluetooth.BluetoothDevice.BOND_NONE
        ) {
            logger.w(
                TAG,
                "SPP first pass failed while still BOND_NONE after removeBond on sdk=${platform.sdkInt}; trying explicit fallback createBond for $normalized",
            )
            val fallbackBonded = triggerFallbackBond(
                state = { device.bondState },
                pair = { device.createBond() },
                timeoutMs = config.bondTimeoutMs,
            )
            if (fallbackBonded) {
                val retrySdp = fetchSppUuid(device)
                val retryCandidates = buildSppCandidates(
                    sdpUuid = retrySdp,
                    fallbackChannels = sanitizedFallback,
                    config = config,
                    preferSecureFirst = false,
                )
                val secondPass = tryCandidates(
                    device = device,
                    normalized = normalized,
                    generation = generation,
                    bondStateBefore = bondStateBefore,
                    unpairAttempted = unpairAttempted,
                    unpairSucceeded = unpairSucceeded,
                    candidates = retryCandidates,
                    failures = failures,
                    onDisconnectError = onDisconnectError,
                )
                if (secondPass != null) {
                    return@withContext secondPass
                }
            } else {
                logger.w(TAG, "SPP explicit fallback createBond failed for $normalized (state=${device.bondState})")
            }
        }

        val summary = failures.joinToString("; ") { "${it.candidate}: ${it.reason}" }
        logger.w(TAG, "SPP all candidates exhausted for $normalized (gen=$generation): $summary")
        throw BluetoothException(
            BluetoothErrorCode.CONNECT_FAILED,
            "No SPP channel/UUID available ($summary)",
        )
    }

    private suspend fun tryCandidates(
        device: RemoteBluetoothDevice,
        normalized: String,
        generation: Long,
        bondStateBefore: Int,
        unpairAttempted: Boolean,
        unpairSucceeded: Boolean,
        candidates: List<SppConnectCandidate>,
        failures: MutableList<SppCandidateFailure>,
        onDisconnectError: (Throwable) -> Unit,
    ): SppConnection? {
        for (candidate in candidates) {
            currentCoroutineContext().ensureActive()
            val socket = try {
                createCandidateSocket(device, candidate)
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Throwable) {
                val reason = error.message ?: error.toString()
                failures += SppCandidateFailure(candidate, reason)
                logger.w(TAG, "SPP candidate $candidate socket creation failed: $reason")
                continue
            }

            val attemptStartMs = System.currentTimeMillis()
            try {
                connectSocketWithTimeout(
                    socket = socket,
                    timeoutMs = candidate.timeoutMs,
                    isBonding = { device.bondState == android.bluetooth.BluetoothDevice.BOND_BONDING },
                    maxBondWaitMs = config.bondTimeoutMs,
                )
                val bondNow = device.bondState
                val candidateLabel = when (candidate) {
                    is SppConnectCandidate.SdpUuid -> "sdp:${candidate.security.name.lowercase()}"
                    is SppConnectCandidate.FallbackChannel -> "ch${candidate.channel}:${candidate.security.name.lowercase()}"
                }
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
                    connectDiagnostics = SppConnectDiagnostics(
                        bondBefore = bondStateBefore,
                        bondAfter = bondNow,
                        unpairAttempted = unpairAttempted,
                        unpairSucceeded = unpairSucceeded,
                        candidate = candidateLabel,
                    ),
                )
                val elapsedMs = System.currentTimeMillis() - attemptStartMs
                logger.i(TAG, "SPP connected to $normalized via $candidate in ${elapsedMs}ms (gen=$generation, bond=$bondNow)")
                return connection
            } catch (ce: CancellationException) {
                runCatching { socket.close() }
                throw ce
            } catch (error: Throwable) {
                runCatching { socket.close() }
                val elapsedMs = System.currentTimeMillis() - attemptStartMs
                val reason = error.message ?: error.toString()
                failures += SppCandidateFailure(candidate, reason)
                logger.w(TAG, "SPP candidate $candidate failed in ${elapsedMs}ms (bond=${device.bondState}): $reason")
            }
        }
        return null
    }

    private fun readCachedSppUuid(device: RemoteBluetoothDevice): UUID? {
        return device.cachedUuids().firstOrNull {
            it.toString().startsWith(BluetoothConstants.SPP_UUID_PREFIX, ignoreCase = true)
        }
    }

    private suspend fun fetchSppUuid(device: RemoteBluetoothDevice): UUID? {
        val fetched = runCatching { device.fetchUuidsWithSdp() }.getOrDefault(false)
        if (!fetched) {
            return readCachedSppUuid(device)
        }
        repeat(config.sdpPollAttempts) {
            currentCoroutineContext().ensureActive()
            val uuid = readCachedSppUuid(device)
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

    private suspend fun connectSocketWithTimeout(
        socket: TransportSocket,
        timeoutMs: Long,
        isBonding: () -> Boolean = { false },
        maxBondWaitMs: Long = config.bondTimeoutMs,
    ) {
        val timedOut = AtomicBoolean(false)
        try {
            coroutineScope {
                val watchdog = launch(ioDispatcher) {
                    var nonBondingElapsed = 0L
                    var totalElapsed = 0L
                    val pollStepMs = 100L
                    val maxTotalMs = maxOf(timeoutMs, maxBondWaitMs)
                    while (true) {
                        val step = minOf(pollStepMs, timeoutMs)
                        delay(step)
                        totalElapsed += step
                        if (totalElapsed >= maxTotalMs) {
                            break
                        }
                        // 用户正在系统配对弹窗确认期间，不掐断 socket，避免打断配对并触发二次连接。
                        if (!isBonding()) {
                            nonBondingElapsed += step
                            if (nonBondingElapsed >= timeoutMs) {
                                break
                            }
                        }
                    }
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
