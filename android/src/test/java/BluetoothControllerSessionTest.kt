package com.astralsight.astrobox.plugin.btclassic_spp

import android.Manifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BluetoothControllerSessionTest {
    private fun grantedPlatform(sdk: Int = 34): FakeBluetoothPlatform {
        return FakeBluetoothPlatform(sdkInt = sdk).apply {
            grantAll(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            )
        }
    }

    private val fastSppConfig = SppTransportConfig(
        sdpPollAttempts = 1,
        sdpPollIntervalMs = 5L,
        sdpConnectTimeoutMs = 200L,
        primaryChannelTimeoutMs = 200L,
        secondaryChannelTimeoutMs = 200L,
        writeTimeoutMs = 200L,
        bondTimeoutMs = 200L,
    )

    private val fastGattConfig = GattTransportConfig(
        connectAttempts = 1,
        connectTimeoutMs = 200L,
        mtuTimeoutMs = 100L,
        serviceDiscoveryTimeoutMs = 100L,
        cccdTimeoutMs = 100L,
        probeTimeoutMs = 100L,
        writePacingDelayMs = 1L,
        resolveTimeoutMs = 150L,
    )

    @Test
    fun concurrentConnectSupersedesOldConnectionAndDisconnectCancelsPending() = runBlocking {
        val platform = grantedPlatform()
        val addr = "AA:BB:CC:DD:EE:10"
        val device = platform.registerDevice(FakeRemoteDevice(addr))
        device.sdpFetchResult = false

        val firstEntered = CountDownLatch(1)
        val attemptCounter = AtomicInteger(0)
        val firstSocket = FakeTransportSocket(connectAction = { sock ->
            firstEntered.countDown()
            sock.connectClosedLatch.await(5, TimeUnit.SECONDS)
            throw IOException("first cancelled")
        })
        val secondSocket = FakeTransportSocket()
        device.insecureChannelSocketFactory = {
            if (attemptCounter.incrementAndGet() == 1) firstSocket else secondSocket
        }

        val controller = BluetoothController(platform, Dispatchers.IO, fastSppConfig, fastGattConfig)

        val onConnectedCount = AtomicInteger(0)
        controller.onConnected(addr) { onConnectedCount.incrementAndGet() }

        val firstConnect = async(Dispatchers.IO) {
            runCatching { controller.connectSpp(addr, fallbackChannels = listOf(5)) }
        }
        assertTrue(firstEntered.await(2, TimeUnit.SECONDS))

        // Second connect on same address cancels first and succeeds cleanly
        controller.connectSpp(addr, fallbackChannels = listOf(5))
        val firstResult = firstConnect.await()
        assertTrue(firstResult.isFailure)
        assertTrue(firstSocket.isClosed)
        assertEquals(SessionState.ConnectedSpp, controller.sessionState(addr))
        assertEquals(1, onConnectedCount.get())

        // Disconnect closes transport and evicts idle session
        controller.disconnect(addr)
        assertTrue(secondSocket.isClosed)
        assertEquals(0, controller.activeSessionCount())
        assertNull(controller.sessionState(addr))

        // Disconnect cancels an in-flight connect immediately
        val thirdEntered = CountDownLatch(1)
        val thirdSocket = FakeTransportSocket(connectAction = { sock ->
            thirdEntered.countDown()
            sock.connectClosedLatch.await(5, TimeUnit.SECONDS)
            throw IOException("third cancelled by disconnect")
        })
        device.insecureChannelSocketFactory = { thirdSocket }

        val pendingConnect = async(Dispatchers.IO) {
            runCatching { controller.connectSpp(addr, fallbackChannels = listOf(5)) }
        }
        assertTrue(thirdEntered.await(2, TimeUnit.SECONDS))
        controller.disconnect(addr)
        assertTrue(pendingConnect.await().isFailure)
        assertTrue(thirdSocket.isClosed)
        assertEquals(0, controller.activeSessionCount())

        controller.destroy()
    }

    @Test
    fun staleReaderCannotDeliverDataOrDisconnectErrorToReconnectedSession() = runBlocking {
        val platform = grantedPlatform()
        val addr = "AA:BB:CC:DD:EE:11"
        val device = platform.registerDevice(FakeRemoteDevice(addr))
        device.sdpFetchResult = false

        val sock1 = FakeTransportSocket()
        val sock2 = FakeTransportSocket()
        val counter = AtomicInteger(0)
        device.insecureChannelSocketFactory = { if (counter.incrementAndGet() == 1) sock1 else sock2 }

        val controller = BluetoothController(platform, Dispatchers.IO, fastSppConfig, fastGattConfig)
        val received = CopyOnWriteArrayList<ByteArray>()
        val errors = CopyOnWriteArrayList<Throwable>()
        val newPacketLatch = CountDownLatch(1)

        controller.setDataListener(
            addr,
            object : DataListener {
                override fun onDataReceived(data: ByteArray) {
                    received.add(data)
                    if (data.contentEquals(byteArrayOf(0x22))) {
                        newPacketLatch.countDown()
                    }
                }

                override fun onError(error: Throwable) {
                    errors.add(error)
                }
            },
        )

        // Connect gen 1 and start reading
        controller.connectSpp(addr, fallbackChannels = listOf(5))
        controller.startSubscription(addr)

        // Reconnect gen 2 immediately; old socket EOF must not emit error to gen 2
        controller.connectSpp(addr, fallbackChannels = listOf(5))
        controller.startSubscription(addr)

        sock1.pushEof()
        sock2.pushIncoming(byteArrayOf(0x22))

        assertTrue(newPacketLatch.await(2, TimeUnit.SECONDS))
        delay(30)
        assertTrue("Stale socket must not report disconnect error to new generation", errors.isEmpty())
        assertEquals(1, received.size)
        assertArrayEquals(byteArrayOf(0x22), received[0])

        controller.destroy()
    }

    @Test
    fun multipleAddressesStayCompletelyIsolated() = runBlocking {
        val platform = grantedPlatform()
        val addrA = "AA:BB:CC:DD:EE:21"
        val addrB = "AA:BB:CC:DD:EE:22"
        val devA = platform.registerDevice(FakeRemoteDevice(addrA, "WatchA"))
        val devB = platform.registerDevice(FakeRemoteDevice(addrB, "WatchB"))
        devA.sdpFetchResult = false
        devB.sdpFetchResult = false
        val sockA = FakeTransportSocket()
        val sockB = FakeTransportSocket()
        devA.insecureChannelSocketFactory = { sockA }
        devB.insecureChannelSocketFactory = { sockB }

        val controller = BluetoothController(platform, Dispatchers.IO, fastSppConfig, fastGattConfig)
        controller.connectSpp(addrA, fallbackChannels = listOf(5))
        controller.connectSpp(addrB, fallbackChannels = listOf(5))
        assertEquals(2, controller.activeSessionCount())

        // Disconnect A must not affect B
        controller.disconnect(addrA)
        assertTrue(sockA.isClosed)
        assertTrue(!sockB.isClosed)
        assertEquals(1, controller.activeSessionCount())
        assertEquals(SessionState.ConnectedSpp, controller.sessionState(addrB))

        controller.sendSpp(addrB, byteArrayOf(0x55))
        assertEquals(1, sockB.writtenChunks.size)
        assertArrayEquals(byteArrayOf(0x55), sockB.writtenChunks[0])

        controller.destroy()
        assertTrue(sockB.isClosed)
        assertEquals(0, controller.activeSessionCount())
    }

    @Test
    fun onConnectedFiresWhetherRegisteredBeforeOrAfterConnect() = runBlocking {
        val platform = grantedPlatform()
        val addr = "AA:BB:CC:DD:EE:30"
        val dev = platform.registerDevice(FakeRemoteDevice(addr))
        dev.sdpFetchResult = false
        dev.insecureChannelSocketFactory = { FakeTransportSocket() }

        val controller = BluetoothController(platform, Dispatchers.IO, fastSppConfig, fastGattConfig)
        controller.connectSpp(addr, fallbackChannels = listOf(5))

        // Registered AFTER connect -> fires immediately once
        val lateHits = AtomicInteger(0)
        controller.onConnected(addr) { lateHits.incrementAndGet() }
        assertEquals(1, lateHits.get())

        controller.destroy()
    }

    @Test
    fun permissionBrokerResumesAfterGrantAndDistinguishesDeniedVsPermanent() = runBlocking {
        // 1. Missing permission -> granted -> scan starts automatically
        val platform = FakeBluetoothPlatform(sdkInt = 34)
        var pendingCallback: ((Map<String, Boolean>) -> Unit)? = null
        val requestedLatch = CountDownLatch(1)
        platform.permissionRequestHandler = { _, cb ->
            pendingCallback = cb
            requestedLatch.countDown()
        }

        val controller = BluetoothController(platform, Dispatchers.IO, fastSppConfig, fastGattConfig)
        val scanJob = async(Dispatchers.IO) { controller.startScan() }
        assertTrue(requestedLatch.await(2, TimeUnit.SECONDS))

        // Concurrent permission request while one is in flight is rejected
        try {
            controller.startBleScan()
            fail("Expected PERMISSION_REQUEST_IN_PROGRESS")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.PERMISSION_REQUEST_IN_PROGRESS, err.errorCode)
        }

        platform.grantAll(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        pendingCallback!!.invoke(
            mapOf(
                Manifest.permission.BLUETOOTH_SCAN to true,
                Manifest.permission.BLUETOOTH_CONNECT to true,
            ),
        )
        scanJob.await()
        assertEquals(ScanState.Scanning, controller.scanCoordinator.classicScanState())
        controller.stopScan()

        // 2. Denied with rationale -> PERMISSION_DENIED
        val deniedPlatform = FakeBluetoothPlatform(sdkInt = 34).apply {
            rationalePermissions.add(Manifest.permission.BLUETOOTH_SCAN)
            rationalePermissions.add(Manifest.permission.BLUETOOTH_CONNECT)
            permissionRequestHandler = { perms, cb -> cb(perms.associateWith { false }) }
        }
        val deniedController = BluetoothController(deniedPlatform, Dispatchers.IO, fastSppConfig, fastGattConfig)
        try {
            deniedController.startScan()
            fail("Expected PERMISSION_DENIED")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.PERMISSION_DENIED, err.errorCode)
        }

        // 3. Denied without rationale -> PERMISSION_PERMANENTLY_DENIED with settings guidance
        val permanentPlatform = FakeBluetoothPlatform(sdkInt = 34).apply {
            permissionRequestHandler = { perms, cb -> cb(perms.associateWith { false }) }
        }
        val permanentController = BluetoothController(permanentPlatform, Dispatchers.IO, fastSppConfig, fastGattConfig)
        try {
            permanentController.startScan()
            fail("Expected PERMISSION_PERMANENTLY_DENIED")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.PERMISSION_PERMANENTLY_DENIED, err.errorCode)
            assertTrue(err.message.contains("settings", ignoreCase = true))
        }

        controller.destroy()
        deniedController.destroy()
        permanentController.destroy()
    }

    @Test
    fun scanCoordinatorHandlesIdempotencyFailureThreadSafetyAndBluetoothToggle() = runBlocking {
        val platform = grantedPlatform()
        val controller = BluetoothController(platform, Dispatchers.IO, fastSppConfig, fastGattConfig)

        // Adapter disabled fails cleanly
        platform.adapterEnabled = false
        try {
            controller.startScan()
            fail("Expected BLUETOOTH_DISABLED")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.BLUETOOTH_DISABLED, err.errorCode)
        }
        platform.adapterEnabled = true

        // Idempotent startScan & stopScan
        controller.startScan()
        controller.startScan()
        assertEquals(1, platform.classicScanStartCalls.get())

        // Concurrent discoveries + reads without ConcurrentModificationException
        val workers = (1..8).map { idx ->
            async(Dispatchers.IO) {
                repeat(25) { n ->
                    val mac = "AA:BB:CC:DD:%02X:%02X".format(idx, n)
                    platform.classicDeviceCallback?.invoke(FakeRemoteDevice(mac, "Dev-$idx-$n"))
                    controller.getScannedDevices()
                }
            }
        }
        workers.forEach { it.await() }
        assertEquals(200, controller.getScannedDevices().size)

        controller.stopScan()
        controller.stopScan()
        assertEquals(1, platform.classicScanStopCalls.get())
        // Results remain readable right after stopScan for Rust stop_scan() snapshot collection
        assertEquals(200, controller.getScannedDevices().size)

        // BLE scan async onScanFailed enters Failed state and surfaces error
        controller.startBleScan()
        platform.bleFailedCallback!!.invoke(2)
        val bleState = controller.scanCoordinator.bleScanState()
        assertTrue(bleState is ScanState.Failed)
        try {
            controller.getBleScannedDevices()
            fail("Expected SCAN_FAILED")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.SCAN_FAILED, err.errorCode)
        }

        // Classic startDiscovery failure records Failed state
        platform.failClassicStart = BluetoothException(BluetoothErrorCode.SCAN_START_FAILED, "startDiscovery false")
        try {
            controller.startScan()
            fail("Expected SCAN_START_FAILED")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.SCAN_START_FAILED, err.errorCode)
        }
        assertTrue(controller.scanCoordinator.classicScanState() is ScanState.Failed)

        controller.destroy()
    }

    @Test
    fun destroyCancelsPendingWorkClosesAllResourcesAndBlocksSubsequentCalls() = runBlocking {
        val platform = FakeBluetoothPlatform(sdkInt = 34)
        val permLatch = CountDownLatch(1)
        platform.permissionRequestHandler = { _, _ -> permLatch.countDown() }

        val controller = BluetoothController(platform, Dispatchers.IO, fastSppConfig, fastGattConfig)
        val pendingPermScan = async(Dispatchers.IO) { runCatching { controller.startScan() } }
        assertTrue(permLatch.await(2, TimeUnit.SECONDS))

        controller.destroy()
        val permResult = pendingPermScan.await()
        assertTrue(permResult.isFailure)

        try {
            controller.connectSpp("AA:BB:CC:DD:EE:FF")
            fail("Expected PLUGIN_DESTROYED")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.PLUGIN_DESTROYED, err.errorCode)
        }
    }

    @Test
    fun connectResumesAfterPermissionGrantAndBleReconnectFiltersStaleDisconnect() = runBlocking {
        val platform = FakeBluetoothPlatform(sdkInt = 34)
        val addr = "AA:BB:CC:DD:EE:40"
        val device = platform.registerDevice(FakeRemoteDevice(addr))
        device.sdpFetchResult = false
        device.insecureChannelSocketFactory = { FakeTransportSocket() }
        platform.permissionRequestHandler = { perms, cb ->
            platform.grantAll(*perms)
            cb(perms.associateWith { true })
        }

        val controller = BluetoothController(platform, Dispatchers.IO, fastSppConfig, fastGattConfig)
        controller.connectSpp(addr, fallbackChannels = listOf(5))
        assertEquals(SessionState.ConnectedSpp, controller.sessionState(addr))
        assertEquals(1, platform.permissionRequestCount.get())

        // Switch same address to BLE twice; stale first GATT disconnect must not hurt gen 2
        val bleClients = CopyOnWriteArrayList<FakeGattClient>()
        device.gattFactory = { listener ->
            FakeGattClient(listener, servicesList = TestBleServices.xiaomiServices()).also { client ->
                bleClients.add(client)
                client.emit(GattCallbackEvent.ConnectionStateChanged(client, GattConnection.GATT_SUCCESS, true))
            }
        }
        val errors = CopyOnWriteArrayList<Throwable>()
        controller.setDataListener(
            addr,
            object : DataListener {
                override fun onDataReceived(data: ByteArray) = Unit
                override fun onError(error: Throwable) {
                    errors.add(error)
                }
            },
        )

        controller.connectBle(addr)
        controller.connectBle(addr)
        assertEquals(2, bleClients.size)

        // Late disconnect event from old GATT client is ignored
        bleClients[0].emit(GattCallbackEvent.ConnectionStateChanged(bleClients[0], 19, false))
        assertEquals(SessionState.ConnectedBle, controller.sessionState(addr))
        assertTrue(errors.isEmpty())

        // Disconnect event from active GATT client notifies once and marks Failed
        bleClients[1].emit(GattCallbackEvent.ConnectionStateChanged(bleClients[1], 8, false))
        assertEquals(SessionState.Failed, controller.sessionState(addr))
        assertEquals(1, errors.size)

        controller.destroy()
    }

    @Test
    fun connectSppStopsClassicScanAndSuppressesClassicScanWhileActive() = runBlocking {
        val platform = grantedPlatform()
        val addr = "AA:BB:CC:DD:EE:55"
        val device = platform.registerDevice(FakeRemoteDevice(addr))
        device.sdpFetchResult = false
        device.insecureChannelSocketFactory = { FakeTransportSocket() }

        val controller = BluetoothController(platform, Dispatchers.IO, fastSppConfig, fastGattConfig)

        // Active classic scan must be stopped when SPP connect begins
        controller.startScan()
        assertEquals(ScanState.Scanning, controller.scanCoordinator.classicScanState())
        assertEquals(1, platform.classicScanStartCalls.get())

        controller.connectSpp(addr, fallbackChannels = listOf(5))
        assertEquals(ScanState.Idle, controller.scanCoordinator.classicScanState())
        assertEquals(1, platform.classicScanStopCalls.get())

        // Classic scan requested while SPP is connected must be suppressed
        controller.startScan()
        assertEquals(ScanState.Idle, controller.scanCoordinator.classicScanState())
        assertEquals(1, platform.classicScanStartCalls.get())

        // Once disconnected, classic scan works again
        controller.disconnect(addr)
        controller.startScan()
        assertEquals(ScanState.Scanning, controller.scanCoordinator.classicScanState())
        assertEquals(2, platform.classicScanStartCalls.get())

        controller.destroy()
    }
}
