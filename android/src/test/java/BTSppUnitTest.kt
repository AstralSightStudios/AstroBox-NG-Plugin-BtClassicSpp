package com.astralsight.astrobox.plugin.btclassic_spp

import app.tauri.plugin.JSObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class BTSppUnitTest {
    @Test
    fun safeInvokeOnlySettlesOnceAcrossResolveAndReject() {
        val events = CopyOnWriteArrayList<String>()
        val safe = SafeInvoke(
            onResolveEmpty = { events.add("resolve:empty") },
            onResolveObject = { obj -> events.add("resolve:$obj") },
            onReject = { msg, code -> events.add("reject:$code:$msg") },
        )
        safe.reject("invalid payload", BluetoothErrorCode.INVALID_PAYLOAD.code)
        safe.resolve(JSObject())
        safe.resolve()
        safe.reject("second reject", BluetoothErrorCode.CONNECT_FAILED.code)

        assertEquals(listOf("reject:INVALID_PAYLOAD:invalid payload"), events.toList())
    }

    @Test
    fun errorCodesAreStableAndUnique() {
        val codes = BluetoothErrorCode.values().map { it.code }
        assertEquals(codes.size, codes.toSet().size)
        assertEquals("BLUETOOTH_PERMISSION_DENIED", BluetoothErrorCode.PERMISSION_DENIED.code)
        assertEquals("BLUETOOTH_PERMISSION_PERMANENTLY_DENIED", BluetoothErrorCode.PERMISSION_PERMANENTLY_DENIED.code)
        assertEquals("PAIRING_FAILED", BluetoothErrorCode.PAIRING_FAILED.code)
    }
}
