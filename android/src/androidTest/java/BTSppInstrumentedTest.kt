package com.astralsight.astrobox.plugin.btclassic_spp

import android.Manifest
import android.bluetooth.BluetoothDevice.BOND_BONDED
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class BTSppInstrumentedTest {
    @Test
    fun useAppContext() {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.astralsight.astrobox.plugin.btclassic_spp", appContext.packageName)
    }

    @Test
    fun payloadCodecHandlesValidAndMalformedBase64() {
        val raw = byteArrayOf(0x01, 0x02, 0x7F, 0x80.toByte(), 0xFF.toByte())
        val encoded = PayloadCodec.encodeBase64(raw)
        assertArrayEquals(raw, PayloadCodec.decodeBase64(encoded))

        try {
            PayloadCodec.decodeBase64("!!!not-valid-base64!!!")
            fail("Expected INVALID_PAYLOAD")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.INVALID_PAYLOAD, err.errorCode)
        }
    }

    @Test
    fun receiverRegistrationIsIdempotentAndCleansUpOnDestroy() = runBlocking {
        val platform = InstrumentedFakePlatform(sdkInt = 34).apply {
            granted.add(Manifest.permission.BLUETOOTH_SCAN)
            granted.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        val controller = BluetoothController(platform, Dispatchers.IO)

        controller.startScan()
        controller.startScan()
        assertEquals(1, platform.receiverRegistrations.get())

        controller.stopScan()
        controller.stopScan()
        assertEquals(1, platform.receiverUnregistrations.get())

        // Restart scan and verify destroy unregisters cleanly
        controller.startScan()
        assertEquals(2, platform.receiverRegistrations.get())
        controller.destroy()
        assertEquals(2, platform.receiverUnregistrations.get())
    }

    @Test
    fun closedChannelExceptionDoesNotCrashDataDeliveryAndSessionsStayIsolated() = runBlocking {
        val platform = InstrumentedFakePlatform(sdkInt = 34).apply {
            granted.add(Manifest.permission.BLUETOOTH_SCAN)
            granted.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        val controller = BluetoothController(platform, Dispatchers.IO)
        val addrA = "AA:BB:CC:DD:EE:01"
        val addrB = "AA:BB:CC:DD:EE:02"

        val deliveredB = CopyOnWriteArrayList<String>()
        val latchB = CountDownLatch(1)

        controller.setDataListener(
            addrA,
            object : DataListener {
                override fun onDataReceived(data: ByteArray) {
                    throw IllegalStateException("Channel already closed")
                }

                override fun onError(error: Throwable) {
                    throw IllegalStateException("Channel already closed")
                }
            },
        )
        controller.setDataListener(
            addrB,
            object : DataListener {
                override fun onDataReceived(data: ByteArray) {
                    deliveredB.add(PayloadCodec.encodeBase64(data))
                    latchB.countDown()
                }

                override fun onError(error: Throwable) = Unit
            },
        )

        controller.connectSpp(addrA, fallbackChannels = listOf(5))
        controller.connectSpp(addrB, fallbackChannels = listOf(5))
        controller.startSubscription(addrA)
        controller.startSubscription(addrB)

        assertTrue(latchB.await(2, TimeUnit.SECONDS))
        assertEquals(1, deliveredB.size)

        // Toggle Bluetooth off and back on
        platform.enabled = false
        try {
            controller.startScan()
            fail("Expected BLUETOOTH_DISABLED")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.BLUETOOTH_DISABLED, err.errorCode)
        }
        platform.enabled = true
        controller.startScan()
        assertEquals(ScanState.Scanning, controller.scanCoordinator.classicScanState())

        controller.destroy()
        assertEquals(0, controller.activeSessionCount())
    }

    @Test
    fun permissionsGrantDenyAndPermanentDenyTransitionsWork() = runBlocking {
        // Grant flow
        val grantPlatform = InstrumentedFakePlatform(sdkInt = 34)
        grantPlatform.onRequestPermissions = { perms, cb ->
            grantPlatform.granted.addAll(perms)
            cb(perms.associateWith { true })
        }
        val grantBroker = PermissionBroker(grantPlatform)
        grantBroker.ensurePermissions(forScan = true)
        assertTrue(grantBroker.hasPermissions(forScan = true))

        // Deny with rationale
        val denyPlatform = InstrumentedFakePlatform(sdkInt = 34)
        denyPlatform.rationales.add(Manifest.permission.BLUETOOTH_SCAN)
        denyPlatform.onRequestPermissions = { perms, cb -> cb(perms.associateWith { false }) }
        try {
            PermissionBroker(denyPlatform).ensurePermissions(forScan = true)
            fail("Expected PERMISSION_DENIED")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.PERMISSION_DENIED, err.errorCode)
        }

        // Permanent deny without rationale
        val permDenyPlatform = InstrumentedFakePlatform(sdkInt = 34)
        permDenyPlatform.onRequestPermissions = { perms, cb -> cb(perms.associateWith { false }) }
        try {
            PermissionBroker(permDenyPlatform).ensurePermissions(forScan = true)
            fail("Expected PERMISSION_PERMANENTLY_DENIED")
        } catch (err: BluetoothException) {
            assertEquals(BluetoothErrorCode.PERMISSION_PERMANENTLY_DENIED, err.errorCode)
        }
    }

    private class InstrumentedFakePlatform(override val sdkInt: Int) : BluetoothPlatform {
        var enabled = true
        val granted = HashSet<String>()
        val rationales = HashSet<String>()
        val receiverRegistrations = AtomicInteger(0)
        val receiverUnregistrations = AtomicInteger(0)
        var onRequestPermissions: (Array<String>, (Map<String, Boolean>) -> Unit) -> Unit = { perms, cb ->
            cb(perms.associateWith { false })
        }

        override fun isAdapterAvailable(): Boolean = true
        override fun isAdapterEnabled(): Boolean = enabled
        override fun isDiscovering(): Boolean = false
        override fun cancelDiscovery() = Unit

        override fun getRemoteDevice(address: String): RemoteBluetoothDevice =
            object : RemoteBluetoothDevice {
                override val address: String = address
                override val name: String = "InstrumentedDevice"
                override val bondState: Int = BOND_BONDED
                override fun createBond(): Boolean = true
                override fun removeBond(): Boolean = true
                override fun fetchUuidsWithSdp(): Boolean = false
                override fun cachedUuids(): List<UUID> = emptyList()
                override fun createInsecureRfcommSocketToServiceRecord(uuid: UUID): TransportSocket = simpleSocket()
                override fun createRfcommSocketToServiceRecord(uuid: UUID): TransportSocket = simpleSocket()
                override fun createInsecureRfcommSocket(channel: Int): TransportSocket = simpleSocket()
                override fun createRfcommSocket(channel: Int): TransportSocket = simpleSocket()
                override fun connectGatt(listener: (GattCallbackEvent) -> Unit): GattClient? = null
            }

        private fun simpleSocket(): TransportSocket = object : TransportSocket {
            private val closed = AtomicBoolean(false)
            private val input = ByteArrayInputStream(byteArrayOf(0x41, 0x42))
            private val output = ByteArrayOutputStream()
            override val isConnected: Boolean get() = !closed.get()
            override fun connect() = Unit
            override val inputStream: InputStream get() = input
            override val outputStream: OutputStream get() = output
            override fun close() {
                closed.set(true)
            }
        }

        override fun startClassicDiscovery(onDeviceFound: (RemoteBluetoothDevice) -> Unit): ClassicScanHandle {
            receiverRegistrations.incrementAndGet()
            return object : ClassicScanHandle {
                private val stopped = AtomicBoolean(false)
                override fun stop() {
                    if (stopped.compareAndSet(false, true)) {
                        receiverUnregistrations.incrementAndGet()
                    }
                }
            }
        }

        override fun startBleScan(
            onResult: (BleScanAdvertisement) -> Unit,
            onFailed: (Int) -> Unit,
        ): BleScanHandle = object : BleScanHandle {
            override fun stop() = Unit
        }

        override fun hasPermission(permission: String): Boolean = permission in granted
        override fun shouldShowRequestPermissionRationale(permission: String): Boolean = permission in rationales
        override fun requestPermissions(
            permissions: Array<String>,
            callback: (Map<String, Boolean>) -> Unit,
        ) = onRequestPermissions(permissions, callback)
    }
}
