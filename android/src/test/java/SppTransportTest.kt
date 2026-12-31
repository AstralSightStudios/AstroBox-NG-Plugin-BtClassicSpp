package com.astralsight.astrobox.plugin.btclassic_spp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SppTransportTest {
    private val fastConfig = SppTransportConfig(
        sdpPollAttempts = 2,
        sdpPollIntervalMs = 10L,
        sdpConnectTimeoutMs = 120L,
        primaryChannelTimeoutMs = 120L,
        secondaryChannelTimeoutMs = 120L,
        writeTimeoutMs = 150L,
        bondTimeoutMs = 200L,
    )

    @Test
    fun fallsBackAcrossSdpInsecureSecureAndChannelInsecureSecure() = runBlocking {
        val platform = FakeBluetoothPlatform()
        val sppUuid = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
        val device = platform.registerDevice(FakeRemoteDevice("11:22:33:44:55:66"))
        device.uuidsProvider = { listOf(sppUuid) }
        device.insecureSdpSocketFactory = { FakeTransportSocket(connectAction = { throw IOException("sdp insecure fail") }) }
        device.secureSdpSocketFactory = { FakeTransportSocket(connectAction = { throw IOException("sdp secure fail") }) }
        device.insecureChannelSocketFactory = { FakeTransportSocket(connectAction = { throw IOException("ch insecure fail") }) }
        device.secureChannelSocketFactory = { ch ->
            if (ch == 5) FakeTransportSocket() else FakeTransportSocket(connectAction = { throw IOException("unexpected") })
        }

        val transport = SppTransport(platform, fastConfig, Dispatchers.IO)
        val conn = transport.connect(
            generation = 1L,
            address = device.address,
            removeBond = false,
            fallbackChannels = listOf(5, 1),
            canCancelDiscovery = true,
            onDisconnectError = {},
        )
        assertTrue(conn.isOpen)
        assertEquals(
            listOf(
                "sdp:insecure:$sppUuid",
                "sdp:secure:$sppUuid",
                "ch:insecure:5",
                "ch:secure:5",
            ),
            device.socketAttempts.toList(),
        )
        // All 3 failed sockets must have been closed; only the 4th connected socket stays open.
        assertEquals(4, device.createdSockets.size)
        assertTrue(device.createdSockets[0].isClosed)
        assertTrue(device.createdSockets[1].isClosed)
        assertTrue(device.createdSockets[2].isClosed)
        assertTrue(!device.createdSockets[3].isClosed)

        conn.close()
        assertTrue(device.createdSockets[3].isClosed)
    }

    @Test
    fun connectTimeoutClosesHangingSocketAndProceedsToNextCandidate() = runBlocking {
        val platform = FakeBluetoothPlatform()
        val device = platform.registerDevice(FakeRemoteDevice("11:22:33:44:55:67"))
        device.sdpFetchResult = false
        device.insecureChannelSocketFactory = {
            FakeTransportSocket(connectAction = { sock ->
                // Block until watchdog closes the socket
                sock.connectClosedLatch.await(2, TimeUnit.SECONDS)
                throw IOException("closed by timeout")
            })
        }
        device.secureChannelSocketFactory = { FakeTransportSocket() }

        val transport = SppTransport(platform, fastConfig, Dispatchers.IO)
        val conn = transport.connect(
            generation = 1L,
            address = device.address,
            removeBond = false,
            fallbackChannels = listOf(5),
            canCancelDiscovery = false,
            onDisconnectError = {},
        )
        assertTrue(conn.isOpen)
        assertTrue(device.createdSockets[0].isClosed)
        conn.close()
    }

    @Test
    fun writeTimeoutClosesSocketAndReportsSingleDisconnectError() = runBlocking {
        val platform = FakeBluetoothPlatform()
        val device = platform.registerDevice(FakeRemoteDevice("11:22:33:44:55:68"))
        device.sdpFetchResult = false
        device.insecureChannelSocketFactory = {
            FakeTransportSocket(writeAction = { _, sock ->
                // Simulate dead RFCOMM link blocking write until closed by watchdog
                sock.connectClosedLatch.await(2, TimeUnit.SECONDS)
                throw IOException("write aborted on close")
            })
        }

        val disconnectErrors = CopyOnWriteArrayList<Throwable>()
        val transport = SppTransport(platform, fastConfig, Dispatchers.IO)
        val conn = transport.connect(
            generation = 1L,
            address = device.address,
            removeBond = false,
            fallbackChannels = listOf(5),
            canCancelDiscovery = false,
            onDisconnectError = { disconnectErrors.add(it) },
        )

        try {
            conn.write(byteArrayOf(1, 2, 3))
            fail("Expected WRITE_TIMEOUT")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.WRITE_TIMEOUT, err.errorCode)
        }

        assertTrue(device.createdSockets.first().isClosed)
        assertEquals(1, disconnectErrors.size)
    }

    @Test
    fun duplicateStartReadingIsIdempotentAndSurvivesThrowingCallback() = runBlocking {
        val platform = FakeBluetoothPlatform()
        val device = platform.registerDevice(FakeRemoteDevice("11:22:33:44:55:69"))
        device.sdpFetchResult = false
        val socket = FakeTransportSocket()
        device.insecureChannelSocketFactory = { socket }

        val transport = SppTransport(platform, fastConfig, Dispatchers.IO)
        val conn = transport.connect(
            generation = 1L,
            address = device.address,
            removeBond = false,
            fallbackChannels = listOf(5),
            canCancelDiscovery = false,
            onDisconnectError = {},
        )

        val received = CopyOnWriteArrayList<ByteArray>()
        val secondPacketLatch = CountDownLatch(1)
        val callCount = AtomicInteger(0)

        conn.startReading { bytes ->
            val count = callCount.incrementAndGet()
            if (count == 1) {
                throw IllegalStateException("Channel already closed")
            }
            received.add(bytes)
            secondPacketLatch.countDown()
        }
        // Duplicate call must not spawn a second reader thread
        conn.startReading { error("Duplicate reader should never run") }

        socket.pushIncoming(byteArrayOf(0x01))
        socket.pushIncoming(byteArrayOf(0x02, 0x03))

        assertTrue(secondPacketLatch.await(2, TimeUnit.SECONDS))
        assertEquals(1, received.size)
        assertArrayEquals(byteArrayOf(0x02, 0x03), received[0])
        conn.close()
    }

    @Test
    fun cancellingConnectImmediatelyClosesBlockedSocket() = runBlocking {
        val platform = FakeBluetoothPlatform()
        val device = platform.registerDevice(FakeRemoteDevice("11:22:33:44:55:70"))
        device.sdpFetchResult = false
        val connectEntered = CountDownLatch(1)
        val blockingSocket = FakeTransportSocket(connectAction = { sock ->
            connectEntered.countDown()
            sock.connectClosedLatch.await(5, TimeUnit.SECONDS)
            throw IOException("socket closed on cancel")
        })
        device.insecureChannelSocketFactory = { blockingSocket }

        val transport = SppTransport(
            platform,
            fastConfig.copy(primaryChannelTimeoutMs = 5_000L),
            Dispatchers.IO,
        )
        val job = async(Dispatchers.IO) {
            transport.connect(
                generation = 1L,
                address = device.address,
                removeBond = false,
                fallbackChannels = listOf(5),
                canCancelDiscovery = false,
                onDisconnectError = {},
            )
        }

        assertTrue(connectEntered.await(2, TimeUnit.SECONDS))
        job.cancel()
        delay(50)
        assertTrue("Expected blocked socket to be closed on cancellation", blockingSocket.isClosed)
    }

    @Test
    fun writeIoErrorDisconnectsAndReportsOnceAndPairingFailureMapsToPairingCode() = runBlocking {
        val platform = FakeBluetoothPlatform(sdkInt = 31)
        val device = platform.registerDevice(FakeRemoteDevice("11:22:33:44:55:71"))
        device.sdpFetchResult = false
        device.insecureChannelSocketFactory = {
            FakeTransportSocket(writeAction = { _, _ -> throw IOException("Broken pipe") })
        }

        val errors = CopyOnWriteArrayList<Throwable>()
        val transport = SppTransport(platform, fastConfig, Dispatchers.IO)
        val conn = transport.connect(
            generation = 1L,
            address = device.address,
            removeBond = false,
            fallbackChannels = listOf(5),
            canCancelDiscovery = false,
            onDisconnectError = { errors.add(it) },
        )
        try {
            conn.write(byteArrayOf(0xAA.toByte()))
            fail("Expected WRITE_FAILED")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.WRITE_FAILED, err.errorCode)
        }
        assertTrue(device.createdSockets.first().isClosed)
        assertEquals(1, errors.size)

        // Pairing failure on Android 12 returns PAIRING_FAILED
        val unpaired = platform.registerDevice(
            FakeRemoteDevice("11:22:33:44:55:72", currentBondState = android.bluetooth.BluetoothDevice.BOND_NONE),
        )
        unpaired.onCreateBond = { false }
        try {
            transport.connect(
                generation = 2L,
                address = unpaired.address,
                removeBond = false,
                fallbackChannels = listOf(5),
                canCancelDiscovery = false,
                onDisconnectError = {},
            )
            fail("Expected PAIRING_FAILED")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.PAIRING_FAILED, err.errorCode)
        }
    }

    @Test
    fun removeBondOnAndroid14PlusPrefersInsecureFirstAndSkipsUnbondedSdp() = runBlocking {
        val platform = FakeBluetoothPlatform(sdkInt = 35)
        val device = platform.registerDevice(
            FakeRemoteDevice("11:22:33:44:55:73", currentBondState = android.bluetooth.BluetoothDevice.BOND_BONDED),
        )
        device.onRemoveBond = {
            device.currentBondState = android.bluetooth.BluetoothDevice.BOND_NONE
            true
        }
        device.insecureChannelSocketFactory = { FakeTransportSocket() }
        device.secureChannelSocketFactory = { error("Should try INSECURE before SECURE after removeBond") }

        val transport = SppTransport(platform, fastConfig.copy(postUnpairSettleMs = 0L), Dispatchers.IO)
        val conn = transport.connect(
            generation = 1L,
            address = device.address,
            removeBond = true,
            fallbackChannels = listOf(5, 1),
            canCancelDiscovery = false,
            onDisconnectError = {},
        )
        assertTrue(conn.isOpen)
        assertEquals(listOf("ch:insecure:5"), device.socketAttempts.toList())
        assertEquals(android.bluetooth.BluetoothDevice.BOND_BONDED, conn.connectDiagnostics?.bondBefore)
        assertEquals(android.bluetooth.BluetoothDevice.BOND_NONE, conn.connectDiagnostics?.bondAfter)
        assertEquals(true, conn.connectDiagnostics?.unpairAttempted)
        assertEquals(true, conn.connectDiagnostics?.unpairSucceeded)
        assertEquals("ch5:insecure", conn.connectDiagnostics?.candidate)
        conn.close()
    }

    @Test
    fun removeBondFallsBackToExplicitCreateBondIfFirstPassExhaustedWhileUnbonded() = runBlocking {
        val platform = FakeBluetoothPlatform(sdkInt = 31)
        val device = platform.registerDevice(
            FakeRemoteDevice("11:22:33:44:55:74", currentBondState = android.bluetooth.BluetoothDevice.BOND_BONDED),
        )
        device.sdpFetchResult = false
        device.onRemoveBond = {
            device.currentBondState = android.bluetooth.BluetoothDevice.BOND_NONE
            true
        }
        var createBondCalls = 0
        device.onCreateBond = {
            createBondCalls++
            device.currentBondState = android.bluetooth.BluetoothDevice.BOND_BONDED
            true
        }
        device.insecureChannelSocketFactory = {
            if (device.currentBondState == android.bluetooth.BluetoothDevice.BOND_BONDED) {
                FakeTransportSocket()
            } else {
                FakeTransportSocket(connectAction = { throw IOException("unbonded insecure rejected") })
            }
        }
        device.secureChannelSocketFactory = {
            FakeTransportSocket(connectAction = { throw IOException("unbonded secure rejected") })
        }

        val transport = SppTransport(platform, fastConfig.copy(postUnpairSettleMs = 0L), Dispatchers.IO)
        val conn = transport.connect(
            generation = 1L,
            address = device.address,
            removeBond = true,
            fallbackChannels = listOf(5),
            canCancelDiscovery = false,
            onDisconnectError = {},
        )
        assertTrue(conn.isOpen)
        assertEquals(1, createBondCalls)
        assertEquals(
            listOf("ch:insecure:5", "ch:secure:5", "ch:insecure:5"),
            device.socketAttempts.toList(),
        )
        conn.close()
    }
}
