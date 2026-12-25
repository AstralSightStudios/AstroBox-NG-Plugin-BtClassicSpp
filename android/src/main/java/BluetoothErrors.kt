package com.astralsight.astrobox.plugin.btclassic_spp

import android.util.Log
import java.io.IOException

enum class BluetoothErrorCode(val code: String) {
    ADAPTER_UNAVAILABLE("ADAPTER_UNAVAILABLE"),
    BLUETOOTH_DISABLED("BLUETOOTH_DISABLED"),
    PERMISSION_DENIED("BLUETOOTH_PERMISSION_DENIED"),
    PERMISSION_PERMANENTLY_DENIED("BLUETOOTH_PERMISSION_PERMANENTLY_DENIED"),
    PERMISSION_REQUEST_IN_PROGRESS("PERMISSION_REQUEST_IN_PROGRESS"),
    PERMISSION_REQUEST_ERROR("PERMISSION_REQUEST_ERROR"),
    INVALID_ADDRESS("INVALID_ADDRESS"),
    INVALID_PAYLOAD("INVALID_PAYLOAD"),
    SCAN_START_FAILED("SCAN_START_ERROR"),
    SCAN_FAILED("SCAN_FAILED"),
    SCAN_CANCELLED("SCAN_CANCELLED"),
    DEVICE_NOT_FOUND("DEVICE_NOT_FOUND"),
    PAIRING_FAILED("PAIRING_FAILED"),
    CONNECT_FAILED("CONNECT_ERROR"),
    CONNECT_TIMEOUT("CONNECT_TIMEOUT"),
    BLE_CONNECT_FAILED("BLE_CONNECT_ERROR"),
    BLE_SUBSCRIBE_FAILED("BLE_SUBSCRIBE_ERROR"),
    DISCONNECTED("DISCONNECTED"),
    GATT_ERROR("GATT_ERROR"),
    GATT_TIMEOUT("GATT_TIMEOUT"),
    GATT_BUSY("GATT_BUSY"),
    GATT_CHARACTERISTIC_NOT_FOUND("GATT_CHARACTERISTIC_NOT_FOUND"),
    GATT_CCCD_FAILED("GATT_CCCD_FAILED"),
    WRITE_TIMEOUT("WRITE_TIMEOUT"),
    WRITE_FAILED("SEND_ERROR"),
    BLE_WRITE_FAILED("BLE_SEND_ERROR"),
    PACKET_TOO_LONG("PACKET_TOO_LONG"),
    SESSION_CLOSED("SESSION_CLOSED"),
    OPERATION_CANCELLED("OPERATION_CANCELLED"),
    PLUGIN_DESTROYED("PLUGIN_DESTROYED"),
}

class BluetoothException(
    val errorCode: BluetoothErrorCode,
    override val message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

interface BluetoothLogger {
    fun d(tag: String, message: String)
    fun i(tag: String, message: String)
    fun w(tag: String, message: String, throwable: Throwable? = null)
    fun e(tag: String, message: String, throwable: Throwable? = null)
}

object AndroidBluetoothLogger : BluetoothLogger {
    override fun d(tag: String, message: String) {
        Log.d(tag, message)
    }

    override fun i(tag: String, message: String) {
        Log.i(tag, message)
    }

    override fun w(tag: String, message: String, throwable: Throwable?) {
        if (throwable != null) {
            Log.w(tag, message, throwable)
        } else {
            Log.w(tag, message)
        }
    }

    override fun e(tag: String, message: String, throwable: Throwable?) {
        if (throwable != null) {
            Log.e(tag, message, throwable)
        } else {
            Log.e(tag, message)
        }
    }
}

object NoopBluetoothLogger : BluetoothLogger {
    override fun d(tag: String, message: String) = Unit
    override fun i(tag: String, message: String) = Unit
    override fun w(tag: String, message: String, throwable: Throwable?) = Unit
    override fun e(tag: String, message: String, throwable: Throwable?) = Unit
}
