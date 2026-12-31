package com.astralsight.astrobox.plugin.btclassic_spp

import android.app.Activity
import android.util.Base64
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Channel
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSArray
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

@InvokeArg
class ConnectArg {
    lateinit var addr: String
    var remove_bond: Boolean = false
    var fallback_channels: IntArray = intArrayOf()
}

internal class SafeInvoke(
    private val onResolveEmpty: () -> Unit,
    private val onResolveObject: (JSObject) -> Unit,
    private val onReject: (message: String, code: String) -> Unit,
) {
    constructor(invoke: Invoke) : this(
        onResolveEmpty = { invoke.resolve() },
        onResolveObject = { data -> invoke.resolve(data) },
        onReject = { msg, code -> invoke.reject(msg, code) },
    )

    private val settled = AtomicBoolean(false)

    fun resolve() {
        if (settled.compareAndSet(false, true)) {
            onResolveEmpty()
        }
    }

    fun resolve(data: JSObject) {
        if (settled.compareAndSet(false, true)) {
            onResolveObject(data)
        }
    }

    fun reject(message: String, code: String) {
        if (settled.compareAndSet(false, true)) {
            onReject(message, code)
        }
    }
}

internal object PayloadCodec {
    fun decodeBase64(encoded: String): ByteArray {
        return try {
            Base64.decode(encoded, Base64.DEFAULT)
        } catch (error: IllegalArgumentException) {
            throw BluetoothException(
                BluetoothErrorCode.INVALID_PAYLOAD,
                "Invalid Base64 payload: ${error.message ?: "malformed input"}",
                error,
            )
        }
    }

    fun encodeBase64(data: ByteArray): String = Base64.encodeToString(data, Base64.NO_WRAP)
}

@TauriPlugin
class BtClassicSPPPlugin(private val activity: Activity) : Plugin(activity) {
    private val logger: BluetoothLogger = AndroidBluetoothLogger
    private val initLock = Any()
    @Volatile
    private var controller: BluetoothController? = null

    override fun load(webView: WebView) {
        ensureController()
    }

    override fun onDestroy(activity: AppCompatActivity) {
        teardown()
    }

    @Deprecated("use onDestroy(activity: AppCompatActivity) instead")
    override fun onDestroy() {
        teardown()
    }

    private fun ensureController(): BluetoothController {
        controller?.let { return it }
        return synchronized(initLock) {
            controller ?: BluetoothController(
                platform = AndroidBluetoothPlatform(activity, logger),
                logger = logger,
            ).also { controller = it }
        }
    }

    private fun teardown() {
        val current = synchronized(initLock) {
            val c = controller
            controller = null
            c
        }
        current?.destroy()
    }

    /** ------------ 蓝牙扫描 ------------ **/
    @Command
    fun startScan(invoke: Invoke) {
        runAsyncCommand(invoke, BluetoothErrorCode.SCAN_START_FAILED) { ctrl, safe ->
            ctrl.startScan()
            safe.resolve()
        }
    }

    @Command
    fun stopScan(invoke: Invoke) {
        val safe = SafeInvoke(invoke)
        runCatching {
            controller?.stopScan()
            safe.resolve()
        }.onFailure { err ->
            rejectWithError(safe, err, BluetoothErrorCode.SCAN_FAILED)
        }
    }

    @Command
    fun getScannedDevices(invoke: Invoke) {
        val safe = SafeInvoke(invoke)
        runCatching {
            val devices = ensureController().getScannedDevices()
            safe.resolve(JSObject().put("ret", devicesToJsArray(devices)))
        }.onFailure { err ->
            rejectWithError(safe, err, BluetoothErrorCode.SCAN_FAILED)
        }
    }

    /** ------------ BLE 扫描 ------------ **/
    @Command
    fun startBleScan(invoke: Invoke) {
        runAsyncCommand(invoke, BluetoothErrorCode.SCAN_START_FAILED) { ctrl, safe ->
            ctrl.startBleScan()
            safe.resolve()
        }
    }

    @Command
    fun stopBleScan(invoke: Invoke) {
        val safe = SafeInvoke(invoke)
        runCatching {
            controller?.stopBleScan()
            safe.resolve()
        }.onFailure { err ->
            rejectWithError(safe, err, BluetoothErrorCode.SCAN_FAILED)
        }
    }

    @Command
    fun getBleScannedDevices(invoke: Invoke) {
        val safe = SafeInvoke(invoke)
        runCatching {
            val devices = ensureController().getBleScannedDevices()
            safe.resolve(JSObject().put("ret", devicesToJsArray(devices)))
        }.onFailure { err ->
            rejectWithError(safe, err, BluetoothErrorCode.SCAN_FAILED)
        }
    }

    /** ------------ 连接 ------------ **/
    @Command
    fun connect(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, ConnectArg::class.java) ?: return
        runAsyncCommand(invoke, BluetoothErrorCode.CONNECT_FAILED) { ctrl, safe ->
            try {
                val diag = ctrl.connectSpp(
                    address = args.addr,
                    removeBond = args.remove_bond,
                    fallbackChannels = args.fallback_channels.toList(),
                )
                val res = JSObject().put("ret", true)
                if (diag != null) {
                    res.put("bond_before", diag.bondBefore)
                    res.put("bond_after", diag.bondAfter)
                    res.put("unpair_attempted", diag.unpairAttempted)
                    res.put("unpair_succeeded", diag.unpairSucceeded)
                    res.put("candidate", diag.candidate)
                }
                safe.resolve(res)
            } catch (err: BluetoothException) {
                if (err.errorCode == BluetoothErrorCode.PAIRING_FAILED) {
                    safe.resolve(JSObject().put("ret", false).put("pairing_failed", true))
                } else {
                    throw err
                }
            }
        }
    }

    @Command
    fun connectBle(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, ConnectArg::class.java) ?: return
        runAsyncCommand(invoke, BluetoothErrorCode.BLE_CONNECT_FAILED) { ctrl, safe ->
            ctrl.connectBle(args.addr)
            safe.resolve(JSObject().put("ret", true))
        }
    }

    @Command
    fun disconnect(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, RustTypes.AddressArg::class.java) ?: return
        val ctrl = controller
        if (ctrl == null || ctrl.isDestroyed) {
            SafeInvoke(invoke).resolve()
            return
        }
        runAsyncCommand(invoke, BluetoothErrorCode.DISCONNECTED) { activeCtrl, safe ->
            activeCtrl.disconnect(args.addr)
            safe.resolve()
        }
    }

    @Command
    fun disconnectBle(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, RustTypes.AddressArg::class.java) ?: return
        val ctrl = controller
        if (ctrl == null || ctrl.isDestroyed) {
            SafeInvoke(invoke).resolve()
            return
        }
        runAsyncCommand(invoke, BluetoothErrorCode.DISCONNECTED) { activeCtrl, safe ->
            activeCtrl.disconnectBle(args.addr)
            safe.resolve()
        }
    }

    /** ------------ 连接成功回调 ------------ **/
    @Command
    fun onConnected(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, RustTypes.AddressChannelArg::class.java) ?: return
        val safe = SafeInvoke(invoke)
        runCatching {
            val ctrl = ensureController()
            val address = args.addr
            val channel = args.channel
            ctrl.onConnected(address) {
                safeSendChannel(ctrl, channel, JSObject().put("addr", address))
            }
            safe.resolve()
        }.onFailure { err ->
            rejectWithError(safe, err, BluetoothErrorCode.CONNECT_FAILED)
        }
    }

    /** ------------ 连接信息 ------------ **/
    @Command
    fun getConnectedDeviceInfo(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, RustTypes.AddressArg::class.java) ?: return
        val safe = SafeInvoke(invoke)
        runCatching {
            val info = ensureController().getConnectedDeviceInfo(args.addr)
            val ret = JSObject().put("addr", args.addr)
            info?.let {
                ret.put("name", it.name)
                ret.put("address", it.address)
            }
            safe.resolve(ret)
        }.onFailure { err ->
            rejectWithError(safe, err, BluetoothErrorCode.DISCONNECTED)
        }
    }

    @Command
    fun getMaxSendLen(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, RustTypes.AddressArg::class.java) ?: return
        val safe = SafeInvoke(invoke)
        runCatching {
            val ret = JSObject()
                .put("addr", args.addr)
                .put("ret", ensureController().getMaxSendLen(args.addr))
            safe.resolve(ret)
        }.onFailure { err ->
            rejectWithError(safe, err, BluetoothErrorCode.DISCONNECTED)
        }
    }

    @Command
    fun getBleMaxSendLen(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, RustTypes.AddressArg::class.java) ?: return
        val safe = SafeInvoke(invoke)
        runCatching {
            val ret = JSObject()
                .put("addr", args.addr)
                .put("ret", ensureController().getBleMaxSendLen(args.addr))
            safe.resolve(ret)
        }.onFailure { err ->
            rejectWithError(safe, err, BluetoothErrorCode.DISCONNECTED)
        }
    }

    /** ------------ 数据监听 ------------ **/
    @Command
    fun setDataListener(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, RustTypes.AddressChannelArg::class.java) ?: return
        val safe = SafeInvoke(invoke)
        runCatching {
            val ctrl = ensureController()
            val address = args.addr
            val channel = args.channel
            ctrl.setDataListener(
                address,
                object : DataListener {
                    override fun onDataReceived(data: ByteArray) {
                        safeSendChannel(
                            ctrl,
                            channel,
                            JSObject()
                                .put("addr", address)
                                .put("ret", PayloadCodec.encodeBase64(data)),
                        )
                    }

                    override fun onError(error: Throwable) {
                        safeSendChannel(
                            ctrl,
                            channel,
                            JSObject()
                                .put("addr", address)
                                .put("ret", "")
                                .put("err", error.toString()),
                        )
                    }
                },
            )
            safe.resolve()
        }.onFailure { err ->
            rejectWithError(safe, err, BluetoothErrorCode.DISCONNECTED)
        }
    }

    /** ------------ 开启订阅读取 ------------ **/
    @Command
    fun startSubscription(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, RustTypes.AddressArg::class.java) ?: return
        val safe = SafeInvoke(invoke)
        runCatching {
            ensureController().startSubscription(args.addr)
            safe.resolve()
        }.onFailure { err ->
            rejectWithError(safe, err, BluetoothErrorCode.DISCONNECTED)
        }
    }

    @Command
    fun startBleSubscription(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, RustTypes.AddressArg::class.java) ?: return
        runAsyncCommand(invoke, BluetoothErrorCode.BLE_SUBSCRIBE_FAILED) { ctrl, safe ->
            ctrl.startBleSubscription(args.addr)
            safe.resolve()
        }
    }

    /** ------------ 发送 ------------ **/
    @Command
    fun send(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, RustTypes.AddressSendPayload::class.java) ?: return
        runAsyncCommand(invoke, BluetoothErrorCode.WRITE_FAILED) { ctrl, safe ->
            val data = PayloadCodec.decodeBase64(args.b64data)
            ctrl.sendSpp(args.addr, data)
            safe.resolve()
        }
    }

    @Command
    fun sendBle(invoke: Invoke) {
        val args = parseArgsOrReject(invoke, RustTypes.AddressSendPayload::class.java) ?: return
        runAsyncCommand(invoke, BluetoothErrorCode.BLE_WRITE_FAILED) { ctrl, safe ->
            val data = PayloadCodec.decodeBase64(args.b64data)
            ctrl.sendBle(args.addr, data)
            safe.resolve()
        }
    }

    private fun <T> parseArgsOrReject(invoke: Invoke, cls: Class<T>): T? {
        return try {
            invoke.parseArgs(cls)
        } catch (error: Throwable) {
            SafeInvoke(invoke).reject(
                error.message ?: "Invalid command arguments",
                BluetoothErrorCode.INVALID_PAYLOAD.code,
            )
            null
        }
    }

    private fun runAsyncCommand(
        invoke: Invoke,
        fallbackCode: BluetoothErrorCode,
        block: suspend (BluetoothController, SafeInvoke) -> Unit,
    ) {
        val safe = SafeInvoke(invoke)
        val ctrl = try {
            ensureController()
        } catch (error: Throwable) {
            rejectWithError(safe, error, fallbackCode)
            return
        }
        if (ctrl.isDestroyed) {
            safe.reject("Bluetooth plugin has been destroyed", BluetoothErrorCode.PLUGIN_DESTROYED.code)
            return
        }
        ctrl.scope.launch {
            try {
                block(ctrl, safe)
            } catch (ce: CancellationException) {
                safe.reject(
                    ce.message ?: "Bluetooth operation was cancelled",
                    BluetoothErrorCode.OPERATION_CANCELLED.code,
                )
            } catch (error: Throwable) {
                rejectWithError(safe, error, fallbackCode)
            }
        }
    }

    private fun rejectWithError(
        safe: SafeInvoke,
        error: Throwable,
        fallbackCode: BluetoothErrorCode,
    ) {
        val code = (error as? BluetoothException)?.errorCode?.code ?: fallbackCode.code
        val message = error.message ?: error.toString()
        logger.w(TAG, "Command failed [$code]: $message")
        safe.reject(message, code)
    }

    private fun safeSendChannel(
        ctrl: BluetoothController,
        channel: Channel,
        payload: JSObject,
    ) {
        if (ctrl.isDestroyed) return
        runCatching {
            channel.send(payload)
        }.onFailure { err ->
            logger.w(TAG, "Failed to deliver message to Tauri channel ${channel.id}", err)
        }
    }

    private fun devicesToJsArray(devices: List<BluetoothDeviceInfo>): JSArray {
        val array = JSArray()
        for (device in devices) {
            val obj = JSObject()
            obj.put("name", device.name)
            obj.put("address", device.address)
            array.put(obj)
        }
        return array
    }

    companion object {
        private const val TAG = "BtClassicSPPPlugin"
    }
}
