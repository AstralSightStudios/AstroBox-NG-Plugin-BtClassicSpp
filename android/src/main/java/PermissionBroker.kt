package com.astralsight.astrobox.plugin.btclassic_spp

import android.Manifest
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

class PermissionBroker(
    private val platform: BluetoothPlatform,
    private val logger: BluetoothLogger = NoopBluetoothLogger,
    private val requestTimeoutMs: Long = 60_000L,
) {
    private data class ActiveRequest(
        val permissions: List<String>,
        val deferred: CompletableDeferred<Map<String, Boolean>>,
    )

    private val lock = Any()
    private var activeRequest: ActiveRequest? = null
    private val requestedPermissions = HashSet<String>()

    fun requiredPermissions(forScan: Boolean): List<String> {
        return when {
            platform.sdkInt >= Build.VERSION_CODES.S -> {
                if (forScan) {
                    listOf(
                        Manifest.permission.BLUETOOTH_SCAN,
                        Manifest.permission.BLUETOOTH_CONNECT,
                    )
                } else {
                    listOf(Manifest.permission.BLUETOOTH_CONNECT)
                }
            }
            platform.sdkInt >= Build.VERSION_CODES.Q -> {
                if (forScan) listOf(Manifest.permission.ACCESS_FINE_LOCATION) else emptyList()
            }
            else -> {
                if (forScan) listOf(Manifest.permission.ACCESS_COARSE_LOCATION) else emptyList()
            }
        }
    }

    fun missingPermissions(forScan: Boolean): List<String> {
        return requiredPermissions(forScan)
            .distinct()
            .filter { !platform.hasPermission(it) }
    }

    fun hasPermissions(forScan: Boolean): Boolean = missingPermissions(forScan).isEmpty()

    suspend fun ensurePermissions(forScan: Boolean) {
        val missing = missingPermissions(forScan)
        if (missing.isEmpty()) return

        val request = synchronized(lock) {
            if (activeRequest != null) {
                throw BluetoothException(
                    BluetoothErrorCode.PERMISSION_REQUEST_IN_PROGRESS,
                    "Bluetooth permission request is already in progress",
                )
            }
            val created = ActiveRequest(
                permissions = missing,
                deferred = CompletableDeferred(),
            )
            activeRequest = created
            requestedPermissions.addAll(missing)
            created
        }

        try {
            try {
                platform.requestPermissions(missing.toTypedArray()) { grantResults ->
                    completeActive(request, grantResults)
                }
            } catch (error: Throwable) {
                clearActiveIfSame(request)
                throw BluetoothException(
                    BluetoothErrorCode.PERMISSION_REQUEST_ERROR,
                    error.message ?: "Unable to request Bluetooth permissions",
                    error,
                )
            }

            val result = withTimeoutOrNull(requestTimeoutMs) {
                request.deferred.await()
            }
            if (result == null) {
                throw BluetoothException(
                    BluetoothErrorCode.PERMISSION_DENIED,
                    "Bluetooth permission request timed out",
                )
            }

            val stillMissing = missingPermissions(forScan)
            if (stillMissing.isEmpty()) return

            val permanentlyDenied = stillMissing.any { perm ->
                val wasRequested = synchronized(lock) { perm in requestedPermissions }
                wasRequested && !platform.shouldShowRequestPermissionRationale(perm)
            }
            if (permanentlyDenied) {
                logger.w(TAG, "Bluetooth permissions permanently denied: $stillMissing")
                throw BluetoothException(
                    BluetoothErrorCode.PERMISSION_PERMANENTLY_DENIED,
                    buildPermanentlyDeniedMessage(forScan, stillMissing),
                )
            } else {
                logger.w(TAG, "Bluetooth permissions denied: $stillMissing")
                throw BluetoothException(
                    BluetoothErrorCode.PERMISSION_DENIED,
                    buildDeniedMessage(forScan, stillMissing),
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            clearActiveIfSame(request)
        }
    }

    fun cancelActive(reason: String = "Bluetooth permission request was cancelled") {
        val pending = synchronized(lock) {
            val current = activeRequest
            activeRequest = null
            current
        }
        pending?.deferred?.completeExceptionally(
            BluetoothException(BluetoothErrorCode.OPERATION_CANCELLED, reason),
        )
    }

    private fun completeActive(request: ActiveRequest, grantResults: Map<String, Boolean>) {
        synchronized(lock) {
            if (activeRequest === request) {
                activeRequest = null
            }
        }
        request.deferred.complete(grantResults)
    }

    private fun clearActiveIfSame(request: ActiveRequest) {
        synchronized(lock) {
            if (activeRequest === request) {
                activeRequest = null
            }
        }
    }

    private fun buildDeniedMessage(forScan: Boolean, missing: List<String>): String {
        return if (forScan && platform.sdkInt < Build.VERSION_CODES.S) {
            "Location permission is required to scan Bluetooth devices: ${missing.joinToString(", ")}"
        } else {
            "Bluetooth permissions were not granted: ${missing.joinToString(", ")}"
        }
    }

    private fun buildPermanentlyDeniedMessage(forScan: Boolean, missing: List<String>): String {
        val scope = if (forScan && platform.sdkInt < Build.VERSION_CODES.S) {
            "Location permission"
        } else {
            "Nearby devices Bluetooth permission"
        }
        return "$scope was permanently denied (${missing.joinToString(", ")}). Please enable it in system app settings."
    }

    companion object {
        private const val TAG = "PermissionBroker"
    }
}
