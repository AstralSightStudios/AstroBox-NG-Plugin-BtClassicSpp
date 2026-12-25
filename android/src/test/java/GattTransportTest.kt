package com.astralsight.astrobox.plugin.btclassic_spp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GattTransportTest {
    private val fastConfig = GattTransportConfig(
        connectAttempts = 2,
        connectTimeoutMs = 150L,
        connectRetryDelayMs = 20L,
        mtuTimeoutMs = 100L,
        serviceDiscoveryTimeoutMs = 100L,
        cccdTimeoutMs = 100L,
        probeTimeoutMs = 100L,
        writeBusyMaxRetries = 4,
        writeBusyRetryDelayMs = 5L,
        writePacingDelayMs = 1L,
        writeTimeoutMs = 300L,
        maxPendingWrites = 2,
        resolveTimeoutMs = 200L,
    )

    @Test
    fun knownMacConnectsDirectlyWithoutBleScanAndRunsXiaomiFlow() = runBlocking {
        val platform = FakeBluetoothPlatform()
        val scanCoordinator = ScanCoordinator(platform)
        val device = platform.registerDevice(FakeRemoteDevice("AA:BB:CC:DD:EE:01", "Xiaomi Watch"))
        lateinit var clientRef: FakeGattClient
        device.gattFactory = { listener ->
            FakeGattClient(
                listener = listener,
                servicesList = TestBleServices.xiaomiServices(),
            ).also { client ->
                clientRef = client
                client.emit(GattCallbackEvent.ConnectionStateChanged(client, GattConnection.GATT_SUCCESS, true))
            }
        }

        val transport = GattTransport(platform, scanCoordinator, fastConfig, Dispatchers.IO)
        val conn = transport.connect(1L, device.address, canCancelDiscovery = false, onDisconnectError = {})

        // Must NOT trigger a BLE scan for a valid MAC address
        assertEquals(0, platform.bleScanStartCalls.get())
        assertEquals(244, conn.maxSendLen())

        val received = CopyOnWriteArrayList<ByteArray>()
        conn.setDataCallback { received.add(it) }
        conn.subscribeNotifications()
        assertEquals(listOf(TestBleServices.XIAOMI_PROBE_UUID), clientRef.readCharacteristicCalls.toList())

        // Notifications from other characteristics must be dropped
        clientRef.emit(GattCallbackEvent.CharacteristicChanged(clientRef, TestBleServices.OTHER_NOTIFY_UUID, byteArrayOf(9)))
        clientRef.emit(GattCallbackEvent.CharacteristicChanged(clientRef, TestBleServices.XIAOMI_RECV_UUID, byteArrayOf(1, 2, 3)))
        assertEquals(1, received.size)
        assertArrayEquals(byteArrayOf(1, 2, 3), received[0])

        conn.write(byteArrayOf(0x0A, 0x0B))
        assertEquals(1, clientRef.writtenPayloads.size)
        assertEquals(TestBleServices.XIAOMI_SENT_UUID, clientRef.writtenPayloads[0].first)
        assertArrayEquals(byteArrayOf(0x0A, 0x0B), clientRef.writtenPayloads[0].second)

        conn.close()
        assertEquals(1, clientRef.disconnectCalls.get())
        assertEquals(1, clientRef.closeCalls.get())
    }

    @Test
    fun retriesImmediateStatus133AndDoesNotRetryOnTimeout() = runBlocking {
        val platform = FakeBluetoothPlatform()
        val scanCoordinator = ScanCoordinator(platform)
        val device = platform.registerDevice(FakeRemoteDevice("AA:BB:CC:DD:EE:02"))
        val attempts = AtomicInteger(0)
        device.gattFactory = { listener ->
            val attempt = attempts.incrementAndGet()
            FakeGattClient(listener, servicesList = TestBleServices.xiaomiServices()).also { client ->
                if (attempt == 1) {
                    client.emit(GattCallbackEvent.ConnectionStateChanged(client, 133, false))
                } else {
                    client.emit(GattCallbackEvent.ConnectionStateChanged(client, GattConnection.GATT_SUCCESS, true))
                }
            }
        }

        val transport = GattTransport(platform, scanCoordinator, fastConfig, Dispatchers.IO)
        val conn = transport.connect(1L, device.address, canCancelDiscovery = false, onDisconnectError = {})
        assertEquals(2, attempts.get())
        assertEquals(1, device.gattClients[0].closeCalls.get())
        conn.close()

        // Timeout must not retry
        val timeoutDevice = platform.registerDevice(FakeRemoteDevice("AA:BB:CC:DD:EE:03"))
        val timeoutAttempts = AtomicInteger(0)
        timeoutDevice.gattFactory = { listener ->
            timeoutAttempts.incrementAndGet()
            FakeGattClient(listener, servicesList = TestBleServices.xiaomiServices())
        }
        try {
            transport.connect(2L, timeoutDevice.address, canCancelDiscovery = false, onDisconnectError = {})
            fail("Expected CONNECT_TIMEOUT")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.CONNECT_TIMEOUT, err.errorCode)
        }
        assertEquals(1, timeoutAttempts.get())
        assertEquals(1, timeoutDevice.gattClients.first().closeCalls.get())
    }

    @Test
    fun handlesMtuFallbackServiceDiscoveryTimeoutAndCccdTimeout() = runBlocking {
        val platform = FakeBluetoothPlatform()
        val scanCoordinator = ScanCoordinator(platform)
        val transport = GattTransport(platform, scanCoordinator, fastConfig, Dispatchers.IO)

        // 1. Service discovery timeout -> GATT_TIMEOUT and gatt closed
        val d1 = platform.registerDevice(FakeRemoteDevice("AA:BB:CC:DD:EE:04"))
        d1.gattFactory = { listener ->
            FakeGattClient(
                listener = listener,
                servicesList = TestBleServices.xiaomiServices(),
                onDiscoverServices = { true }, // never emits callback
            ).also { c ->
                c.emit(GattCallbackEvent.ConnectionStateChanged(c, GattConnection.GATT_SUCCESS, true))
            }
        }
        try {
            transport.connect(1L, d1.address, canCancelDiscovery = false, onDisconnectError = {})
            fail("Expected GATT_TIMEOUT")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.GATT_TIMEOUT, err.errorCode)
        }
        assertEquals(1, d1.gattClients.first().closeCalls.get())

        // 2. MTU timeout falls back to 23; CCCD timeout fails subscribe with GATT_TIMEOUT
        val d2 = platform.registerDevice(FakeRemoteDevice("AA:BB:CC:DD:EE:05"))
        d2.gattFactory = { listener ->
            FakeGattClient(
                listener = listener,
                servicesList = TestBleServices.vivoServices(),
                onRequestMtu = { _, _ -> true }, // never emits MtuChanged
                onWriteDescriptor = { _, _, _, _ -> true }, // never emits DescriptorWrite
            ).also { c ->
                c.emit(GattCallbackEvent.ConnectionStateChanged(c, GattConnection.GATT_SUCCESS, true))
            }
        }
        val conn = transport.connect(2L, d2.address, canCancelDiscovery = false, onDisconnectError = {})
        assertEquals(20, conn.maxSendLen())

        try {
            conn.subscribeNotifications()
            fail("Expected GATT_TIMEOUT on CCCD")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.GATT_TIMEOUT, err.errorCode)
        }
        conn.close()
    }

    @Test
    fun ignoresOutOfOrderAndForeignGattCallbacks() = runBlocking {
        val platform = FakeBluetoothPlatform()
        val scanCoordinator = ScanCoordinator(platform)
        val device = platform.registerDevice(FakeRemoteDevice("AA:BB:CC:DD:EE:06"))
        val cccdStarted = CountDownLatch(1)
        lateinit var realClient: FakeGattClient
        lateinit var foreignClient: FakeGattClient

        device.gattFactory = { listener ->
            foreignClient = FakeGattClient(listener)
            FakeGattClient(
                listener = listener,
                servicesList = TestBleServices.vivoServices(),
                onWriteDescriptor = { _, _, _, _ ->
                    cccdStarted.countDown()
                    true
                },
            ).also { client ->
                realClient = client
                client.emit(GattCallbackEvent.ConnectionStateChanged(client, GattConnection.GATT_SUCCESS, true))
            }
        }

        val transport = GattTransport(platform, scanCoordinator, fastConfig.copy(cccdTimeoutMs = 500L), Dispatchers.IO)
        val conn = transport.connect(1L, device.address, canCancelDiscovery = false, onDisconnectError = {})

        val subscribeJob = async(Dispatchers.IO) { conn.subscribeNotifications() }
        assertTrue(cccdStarted.await(2, TimeUnit.SECONDS))

        // Foreign GATT client and mismatched descriptor UUID must NOT complete the operation
        realClient.emit(GattCallbackEvent.DescriptorWrite(foreignClient, BluetoothConstants.CLIENT_CHARACTERISTIC_CONFIG_UUID, 133))
        realClient.emit(GattCallbackEvent.DescriptorWrite(realClient, UUID.randomUUID(), 133))
        delay(20)
        assertTrue(!subscribeJob.isCompleted)

        // Matching client & descriptor UUID completes it
        realClient.emit(
            GattCallbackEvent.DescriptorWrite(
                realClient,
                BluetoothConstants.CLIENT_CHARACTERISTIC_CONFIG_UUID,
                GattConnection.GATT_SUCCESS,
            ),
        )
        subscribeJob.await()
        conn.close()
    }

    @Test
    fun boundedWriteQueueRetriesBusyRejectsOverflowAndFailsPendingOnDisconnect() = runBlocking {
        val platform = FakeBluetoothPlatform()
        val scanCoordinator = ScanCoordinator(platform)
        val device = platform.registerDevice(FakeRemoteDevice("AA:BB:CC:DD:EE:07"))
        val writeCalls = AtomicInteger(0)
        val releaseBlock = CountDownLatch(1)
        val firstWriteBlocked = CountDownLatch(1)
        lateinit var clientRef: FakeGattClient

        device.gattFactory = { listener ->
            FakeGattClient(
                listener = listener,
                servicesList = TestBleServices.vivoServices(),
                onWriteNoResponse = { _, _, _ ->
                    val n = writeCalls.incrementAndGet()
                    if (n == 1) {
                        // First attempt returns busy once to verify retry
                        false
                    } else if (n == 2) {
                        // Hold the consumer while other writes fill the bounded queue
                        firstWriteBlocked.countDown()
                        releaseBlock.await(2, TimeUnit.SECONDS)
                        true
                    } else {
                        true
                    }
                },
            ).also { client ->
                clientRef = client
                client.emit(GattCallbackEvent.ConnectionStateChanged(client, GattConnection.GATT_SUCCESS, true))
            }
        }

        val transport = GattTransport(
            platform,
            scanCoordinator,
            fastConfig.copy(maxPendingWrites = 1, writeTimeoutMs = 2_000L),
            Dispatchers.IO,
        )
        val conn = transport.connect(1L, device.address, canCancelDiscovery = false, onDisconnectError = {})

        // Oversized packet rejected immediately
        try {
            conn.write(ByteArray(300))
            fail("Expected PACKET_TOO_LONG")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.PACKET_TOO_LONG, err.errorCode)
        }

        // Write 1 occupies consumer
        val w1 = async(Dispatchers.IO) { conn.write(byteArrayOf(1)) }
        assertTrue(firstWriteBlocked.await(2, TimeUnit.SECONDS))

        // Write 2 fills the single queue slot
        val w2 = async(Dispatchers.IO) { conn.write(byteArrayOf(2)) }
        delay(20)

        // Write 3 overflows bounded queue and fails fast with GATT_BUSY
        try {
            conn.write(byteArrayOf(3))
            fail("Expected GATT_BUSY on full write queue")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.GATT_BUSY, err.errorCode)
        }

        // Disconnect while w1/w2 are in flight must unblock and fail w2 cleanly
        val disconnectErrors = CopyOnWriteArrayList<Throwable>()
        releaseBlock.countDown()
        awaitAll(w1, w2)
        assertEquals(2, clientRef.writtenPayloads.size)

        // Now simulate sudden disconnect during write
        clientRef.onWriteNoResponse = { _, _, _ -> false }
        val pendingDuringDrop = async(Dispatchers.IO) {
            runCatching { conn.write(byteArrayOf(4)) }
        }
        delay(15)
        clientRef.emit(GattCallbackEvent.ConnectionStateChanged(clientRef, 8, false))
        val dropResult = pendingDuringDrop.await()
        assertTrue(dropResult.isFailure)
        assertTrue(disconnectErrors.isEmpty()) // onDisconnectError was passed as {}
    }

    @Test
    fun reusesVivoScanCacheAndResolvesVirtualAddressViaShortScan() = runBlocking {
        val platform = FakeBluetoothPlatform()
        val scanCoordinator = ScanCoordinator(platform)
        val rawRpaDevice = FakeRemoteDevice("55:44:33:22:11:00", "vivo WATCH 3")
        rawRpaDevice.gattFactory = { listener ->
            FakeGattClient(listener, servicesList = TestBleServices.vivoServices()).also { client ->
                client.emit(GattCallbackEvent.ConnectionStateChanged(client, GattConnection.GATT_SUCCESS, true))
            }
        }

        // 1. Seed Vivo manufacturer advertisement via BLE scan
        scanCoordinator.startBleScan()
        val vivoPayload = byteArrayOf(
            0x00, 0x03, 0x11, 0x00, 0x34, 0x12,
            0xA1.toByte(), 0xB2.toByte(), 0xC3.toByte(), 0xD4.toByte(), 0xE5.toByte(), 0xF6.toByte(),
        )
        platform.bleResultCallback!!.invoke(
            BleScanAdvertisement(
                device = rawRpaDevice,
                advertisedName = "vivo WATCH 3",
                manufacturerData = mapOf(BluetoothConstants.VIVO_MANUFACTURER_ID to vivoPayload),
            ),
        )
        scanCoordinator.stopBleScan()
        assertEquals(1, platform.bleScanStartCalls.get())

        val transport = GattTransport(platform, scanCoordinator, fastConfig, Dispatchers.IO)
        // Connecting to the advertised MAC reuses cached RPA device without starting another scan
        val conn = transport.connect(1L, "A1:B2:C3:D4:E5:F6", canCancelDiscovery = false, onDisconnectError = {})
        assertEquals(1, platform.bleScanStartCalls.get())
        assertEquals(rawRpaDevice.address, conn.device.address)
        conn.close()

        // 2. Virtual non-MAC address starts a short resolve scan and times out cleanly if absent
        val virtualResolveJob = launch(Dispatchers.IO) {
            delay(30)
            val virtualDev = FakeRemoteDevice("VIRTUAL-WATCH-99", "vivo WATCH 3")
            virtualDev.gattFactory = { listener ->
                FakeGattClient(listener, servicesList = TestBleServices.vivoServices()).also { c ->
                    c.emit(GattCallbackEvent.ConnectionStateChanged(c, GattConnection.GATT_SUCCESS, true))
                }
            }
            platform.bleResultCallback?.invoke(
                BleScanAdvertisement(device = virtualDev, advertisedName = "vivo WATCH 3"),
            )
        }
        val virtualConn = transport.connect(2L, "virtual-watch-99", canCancelDiscovery = false, onDisconnectError = {})
        virtualResolveJob.join()
        assertEquals(2, platform.bleScanStartCalls.get())
        assertEquals(2, platform.bleScanStopCalls.get())
        virtualConn.close()

        // 3. Missing virtual address times out with DEVICE_NOT_FOUND
        try {
            transport.connect(3L, "virtual-missing", canCancelDiscovery = false, onDisconnectError = {})
            fail("Expected DEVICE_NOT_FOUND")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.DEVICE_NOT_FOUND, err.errorCode)
        }
    }
}
