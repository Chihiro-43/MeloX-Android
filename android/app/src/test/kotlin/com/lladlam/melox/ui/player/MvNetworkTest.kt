package com.lladlam.melox.ui.player

import org.junit.Assert.assertEquals
import org.junit.Test

class MvNetworkTest {
    private val wifi = MvCapabilities(wifi = true, cellular = false, validated = true, unmetered = true)

    @Test fun meteringIsAnIndependentSwitch() {
        val hotspot = wifi.copy(unmetered = false)
        assertEquals(MvAccess.Allowed, wifi.access(unmeteredOnly = true))
        assertEquals(MvAccess.Allowed, wifi.access(unmeteredOnly = false))
        assertEquals(MvAccess.Metered, hotspot.access(unmeteredOnly = true))
        assertEquals(MvAccess.Allowed, hotspot.access(unmeteredOnly = false))
    }

    @Test fun cellularMixedAndUnvalidatedNetworksNeverPass() {
        for (strict in listOf(true, false)) {
            assertEquals(MvAccess.WifiRequired, wifi.copy(wifi = false, cellular = true).access(strict))
            assertEquals(MvAccess.WifiRequired, wifi.copy(wifi = false).access(strict))
            assertEquals(MvAccess.WifiRequired, wifi.copy(cellular = true).access(strict))
            assertEquals(MvAccess.NotValidated, wifi.copy(validated = false, unmetered = false).access(strict))
        }
    }

    @Test fun firstFrameWaitsForCapabilitiesAndFailedMonitorDoesNotAllowTraffic() {
        val state = MvNetworkState()
        assertEquals(MvAccess.Checking, state.access(false))
        assertEquals(MvAccess.Checking, state.available(1).access(false))
        assertEquals(MvAccess.MonitorFailed, MvNetworkState(pending = MvAccess.MonitorFailed).access(false))
    }

    @Test fun lateEventsFromPreviousNetworkCannotGrantOrRevokeAccess() {
        val first = MvNetworkState().available(7).changed(7, wifi)
        val waiting = first.available(8).changed(7, wifi)
        assertEquals(MvAccess.Checking, waiting.access(false))
        val second = waiting.changed(8, wifi.copy(unmetered = false))
        assertEquals(second, second.lost(7).changed(7, wifi))
        assertEquals(MvAccess.Metered, second.access(true))
        assertEquals(MvAccess.Allowed, second.access(false))
        assertEquals(MvAccess.Offline, second.lost(8).changed(8, wifi).access(false))
    }

    @Test fun lossOfValidationAndMeteringChangesTakeEffectOnTheSameHandle() {
        val first = MvNetworkState().available(1).changed(1, wifi)
        val portal = first.changed(1, wifi.copy(validated = false))
        assertEquals(MvAccess.NotValidated, portal.access(false))
        val hotspot = portal.changed(1, wifi.copy(unmetered = false))
        assertEquals(MvAccess.Metered, hotspot.access(true))
        assertEquals(MvAccess.Allowed, hotspot.changed(1, wifi).access(true))
    }
}
