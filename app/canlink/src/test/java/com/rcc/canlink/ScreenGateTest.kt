package com.rcc.canlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When Android Auto's own full screen may open: only when the owner asked for it (see ScreenGate.Rule). */
class ScreenGateTest {
    private var now = 1_000_000L
    private val rule = ScreenGate.Rule { now }
    private val aa = ScreenGate.AA_PKG
    private val full = ScreenGate.FULL_SCREEN
    private fun fullScreen() = rule.starting(aa, full)

    @Test fun aCallOverTheHome_isRefused_ringingAndAnswer() {
        rule.starting("com.rcc.canlink", "com.rcc.canlink.HomeActivity")
        assertFalse("at the ringing", fullScreen())
        now += 13_000
        assertFalse("again at the answer", fullScreen())
        assertEquals("the home stays in front", "com.rcc.canlink", rule.inFront)
    }

    @Test fun aCallOverTheCameras_isRefused() {
        rule.starting("com.rcc.birdview", "com.rcc.birdview.MainActivity")
        assertFalse(fullScreen())
    }

    @Test fun beforeAnyScreenWasSeen_isRefused() = assertFalse(fullScreen())

    /** The launcher closes itself (Android tells: the home comes back) and starts the full screen at once. */
    @Test fun openedFromTheAppList_isLetThrough() {
        rule.starting("com.rcc.canlink", "com.rcc.canlink.HomeActivity")
        now += 60_000
        assertTrue(rule.starting(aa, "com.flyaudio.androidauto.MainActivity"))
        rule.resuming("com.rcc.canlink")
        now += 900
        assertTrue(fullScreen())
        assertEquals(aa, rule.inFront)
    }

    @Test fun aTapInItsDeviceList_isLetThrough_howeverLate() {
        rule.starting(aa, "com.flyaudio.androidauto.devicemanager.ManagerActivity")
        now += 120_000
        assertTrue(fullScreen())
    }

    @Test fun afterItsOwnScreenWasLeft_aCallIsRefusedAgain() {
        rule.starting(aa, "com.flyaudio.androidauto.MainActivity")
        now += 1000
        assertTrue(fullScreen())
        now += 30_000
        rule.starting("com.rcc.canlink", "com.rcc.canlink.HomeActivity")          // Home pressed
        assertFalse(fullScreen())
        // and after the device list was closed with Back (the home comes back to the front)
        rule.starting(aa, "com.flyaudio.androidauto.devicemanager.ManagerActivity")
        now += 30_000
        rule.resuming("com.rcc.canlink")
        assertFalse(fullScreen())
    }

    @Test fun everyOtherScreen_alwaysStarts() {
        assertTrue(rule.starting("com.android.settings", "com.android.settings.Settings"))
        assertTrue(rule.starting(null, null))
        assertTrue(rule.starting(aa, null))
    }

    @Test fun switchedOff_nothingIsRefused() {
        rule.on = false
        rule.starting("com.rcc.canlink", "com.rcc.canlink.HomeActivity")
        assertTrue(fullScreen())
    }
}
