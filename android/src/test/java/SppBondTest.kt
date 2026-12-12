package com.astralsight.astrobox.plugin.btclassic_spp

import android.bluetooth.BluetoothDevice.BOND_BONDED
import android.bluetooth.BluetoothDevice.BOND_BONDING
import android.bluetooth.BluetoothDevice.BOND_NONE
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SppBondTest {
    @Test fun keepsExistingPairing() = runBlocking {
        assertTrue(prepareSppBond(29, false, { BOND_BONDED }, { error("unpair") }, { error("pair") }))
    }

    @Test fun phoneInitiatesOnlyOnAffectedVersions() = runBlocking {
        for (sdk in 28..34) {
            var paired = false
            assertTrue(prepareSppBond(sdk, false, { if (paired) BOND_BONDED else BOND_NONE },
                { error("unpair") }, { paired = true; true }))
            assertEquals(sdk in 29..33, paired)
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

    @Test fun waitsForExplicitRemovalBeforePairing() = runBlocking {
        var state = BOND_BONDED
        val calls = mutableListOf<String>()
        assertTrue(prepareSppBond(30, true, { state },
            { calls.add("unpair"); state = BOND_NONE; true },
            { calls.add("pair"); state = BOND_BONDED; true }))
        assertEquals(listOf("unpair", "pair"), calls)
    }

    @Test fun rejectedAndStuckRequestsStopBeforeRfcomm() = runBlocking {
        assertFalse(prepareSppBond(32, false, { BOND_NONE }, { error("unpair") }, { false }))
        assertFalse(prepareSppBond(32, false, { BOND_BONDING }, { error("unpair") }, { error("pair") }, 10))
    }
}
