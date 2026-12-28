package com.ragbaz.bridge

import org.junit.Assert.*
import org.junit.Test

class NetworkStateTest {
    private val events = mutableListOf<Pair<Boolean, Boolean>>()
    private val state = NetworkState<Int> { up, initial -> events.add(up to initial) }

    @Test fun lossIsImmediateAndDuplicatesAreIgnored() {
        state.snapshot(1, true)
        state.available(1)
        state.capabilities(1, true)
        state.lost(1)
        state.lost(1)
        state.available(2)
        state.capabilities(2, false)
        state.capabilities(2, true)
        assertEquals(listOf(true to true, false to false, true to false), events)
    }

    @Test fun staleLossAndCapabilitiesDuringHandoverAreIgnored() {
        state.snapshot(null, false)
        state.available(1)
        state.capabilities(1, true)
        state.available(2)
        state.lost(1)
        state.capabilities(1, false)
        state.capabilities(2, true)
        assertEquals(listOf(false to true, true to false), events)
    }

    @Test fun noBootDataSyncServiceOnAndroid15OrLater() {
        assertTrue(startServiceAtBoot(34))
        assertFalse(startServiceAtBoot(35))
        assertFalse(startServiceAtBoot(36))
    }
}
