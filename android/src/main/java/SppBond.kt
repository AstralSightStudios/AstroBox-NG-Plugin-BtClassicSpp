package com.astralsight.astrobox.plugin.btclassic_spp

import android.bluetooth.BluetoothDevice.BOND_BONDED
import android.bluetooth.BluetoothDevice.BOND_BONDING
import android.bluetooth.BluetoothDevice.BOND_NONE
import android.os.Build.VERSION_CODES
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal const val PAIRING_FAILED = "PairingFailed"

/** Android 10–13 的部分蓝牙栈在未配对时直接开 RFCOMM 只会让手表弹窗。
 * 先让手机发起一次系统配对，等用户确认后再开始 socket 超时计时。
 * 系统已经在配对时只等待，不打断它，也不重复发起。
 */
internal suspend fun prepareSppBond(
    sdk: Int,
    removeBond: Boolean,
    state: () -> Int,
    unpair: () -> Boolean,
    pair: () -> Boolean,
    timeoutMs: Long = 30_000L,
    postUnpairSettleMs: Long = 500L,
): Boolean {
    var current = state()
    if (current == BOND_BONDED && removeBond && unpair()) {
        // removeBond 成功只表示请求已受理。拆链没结束前不能开始新连接。
        withTimeoutOrNull(3_000L) {
            while (state() == BOND_BONDED) delay(100)
        } ?: return false
        // 给蓝牙协议栈和穿戴端一点时间完成 ACL 拆链与 link key 清理，
        // 避免新发起的配对/RFCOMM 与拆链撞车导致配对弹窗丢失或重复发请求。
        if (postUnpairSettleMs > 0L) {
            delay(postUnpairSettleMs)
        }
        current = state()
    }
    if (current == BOND_BONDED) return true
    var bonding = current == BOND_BONDING
    if (!bonding) {
        // 当 removeBond=true 刚清掉旧配对时，不要立刻调 createBond() 把设备重新绑回系统蓝牙，
        // 应先让 SppTransport 尝试 INSECURE RFCOMM（对齐 2.2.7 稳定行为），仅在首轮连接失败且
        // 仍停留在 BOND_NONE 时再走 triggerFallbackBond 兜底配对。
        if (removeBond || sdk !in VERSION_CODES.Q..VERSION_CODES.TIRAMISU) return true
        // createBond 返回前其它进程也可能已经发起配对。
        if (!pair() && state() == BOND_NONE) return false
    }
    return withTimeoutOrNull(timeoutMs) {
        // 部分 ROM 在 createBond 返回后才异步切到 BOND_BONDING。
        while (true) {
            when (state()) {
                BOND_BONDED -> break
                BOND_BONDING -> bonding = true
                BOND_NONE -> if (bonding) return@withTimeoutOrNull false
            }
            delay(100)
        }
        true
    } ?: false
}

/**
 * 兜底配对：用于 Android 14+ 在 `removeBond` 后如果直接发 SECURE RFCOMM
 * 仍未能拉起系统配对弹窗（仍停留在 `BOND_NONE`）的场景。
 */
internal suspend fun triggerFallbackBond(
    state: () -> Int,
    pair: () -> Boolean,
    timeoutMs: Long = 30_000L,
): Boolean {
    val current = state()
    if (current == BOND_BONDED) return true
    var bonding = current == BOND_BONDING
    if (!bonding) {
        if (!pair() && state() == BOND_NONE) return false
    }
    return withTimeoutOrNull(timeoutMs) {
        while (true) {
            when (state()) {
                BOND_BONDED -> break
                BOND_BONDING -> bonding = true
                BOND_NONE -> if (bonding) return@withTimeoutOrNull false
            }
            delay(100)
        }
        true
    } ?: false
}
