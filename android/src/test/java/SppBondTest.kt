package com.astralsight.astrobox.plugin.btclassic_spp

import android.bluetooth.BluetoothDevice.BOND_BONDED
import android.bluetooth.BluetoothDevice.BOND_BONDING
import android.bluetooth.BluetoothDevice.BOND_NONE
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SppBondTest {
    @Test fun keepsExistingPairing() = runBlocking {
        assertTrue(prepareSppBond(29, false, { BOND_BONDED }, { error("unpair") }, { error("pair") }))
    }

    @Test fun phoneInitiatesOnlyOnAffectedVersions() = runBlocking {
        for (sdk in 28..36) {
            var paired = false
            assertTrue(
                prepareSppBond(
                    sdk,
                    false,
                    { if (paired) BOND_BONDED else BOND_NONE },
                    { error("unpair") },
                    { paired = true; true },
                ),
            )
            assertEquals("Unexpected proactive pairing behavior for SDK $sdk", sdk in 29..33, paired)
        }
    }

    @Test fun waitsForDelayedTransitionAndConfirmation() = runBlocking {
        val states = listOf(BOND_NONE, BOND_NONE, BOND_BONDING, BOND_BONDED).iterator()
        var requests = 0
        assertTrue(prepareSppBond(31, false, { states.next() }, { error("unpair") }, { requests++; true }))
        assertEquals(1, requests)
        assertFalse(states.hasNext())
    }

    @Test fun joinsPendingPairingAndStopsOnRejection() = runBlocking {
        val states = listOf(BOND_BONDING, BOND_NONE).iterator()
        assertFalse(prepareSppBond(33, true, { states.next() }, { error("unpair") }, { error("pair") }))
    }

    @Test fun removeBondLeavesDeviceUnbondedWithoutImmediateRePair() = runBlocking {
        var state = BOND_BONDED
        val calls = mutableListOf<String>()
        assertTrue(
            prepareSppBond(
                30,
                true,
                { state },
                { calls.add("unpair"); state = BOND_NONE; true },
                { calls.add("pair"); state = BOND_BONDED; true },
                postUnpairSettleMs = 0L,
            ),
        )
        assertEquals(listOf("unpair"), calls)
        assertEquals(BOND_NONE, state)
    }

    @Test fun rejectedAndStuckRequestsStopBeforeRfcomm() = runBlocking {
        assertFalse(prepareSppBond(32, false, { BOND_NONE }, { error("unpair") }, { false }))
        assertFalse(prepareSppBond(32, false, { BOND_BONDING }, { error("unpair") }, { error("pair") }, 10))
    }

    @Test fun android14PlusRegressionHandlesRemoveBondAndPendingPairing() = runBlocking {
        for (sdk in listOf(34, 35, 36)) {
            // Unpair succeeds -> proceeds straight to RFCOMM without proactive createBond
            var state = BOND_BONDED
            var unpairCalls = 0
            assertTrue(
                prepareSppBond(
                    sdk = sdk,
                    removeBond = true,
                    state = { state },
                    unpair = { unpairCalls++; state = BOND_NONE; true },
                    pair = { error("Android $sdk should not proactively call createBond") },
                ),
            )
            assertEquals(1, unpairCalls)

            // Ongoing system pairing on Android 14+ is still awaited cleanly
            val pendingStates = listOf(BOND_BONDING, BOND_BONDED).iterator()
            assertTrue(
                prepareSppBond(
                    sdk = sdk,
                    removeBond = false,
                    state = { pendingStates.next() },
                    unpair = { error("unpair") },
                    pair = { error("pair") },
                ),
            )

            // Ongoing system pairing rejection still returns false on Android 14+
            val rejectedStates = listOf(BOND_BONDING, BOND_NONE).iterator()
            assertFalse(
                prepareSppBond(
                    sdk = sdk,
                    removeBond = false,
                    state = { rejectedStates.next() },
                    unpair = { error("unpair") },
                    pair = { error("pair") },
                ),
            )
        }
    }
}
