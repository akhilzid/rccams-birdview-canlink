package com.rcc.canlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KeyLightTest {
    @Test fun readingsAsLoggedOnTheStereo() {
        // volume down held and let go, 20 Dec 2026 19:54:35-36
        assertEquals(0x0933, KeyLight.adOf("handleAnalyzedData ~~~: ff550600ad000933ef"))
        assertEquals(0x090C, KeyLight.adOf("handleAnalyzedData ~~~: ff550600ad00090cc8"))
        assertEquals(0x0912, KeyLight.adOf("ff550600ad000912ce"))
        assertEquals(0x0CE4, KeyLight.adOf("handleAnalyzedData ~~~: ff550600ad000ce4a3"))
    }

    @Test fun otherMessagesAndBrokenOnesAreNoPress() {
        assertNull(KeyLight.adOf("handleAnalyzedData ~~~: ff5504000f0114"))
        assertNull(KeyLight.adOf("handleAnalyzedData ~~~: ff550600ad000933e0"))   // wrong sum
        assertNull(KeyLight.adOf("ff550600ad0009"))                               // cut short
    }

    @Test fun pressAndLetGo() {
        assert(0x0933 < KeyLight.PRESSED_BELOW)
        assert(0x0CE4 >= KeyLight.PRESSED_BELOW)
    }

    @Test fun panelKeysButNotTheWheelsAgain() {
        assertEquals(324, KeyLight.panelKeyOf("PwmKeyEventInterceptManager intercept keyCode = 324     policyFlags = 570425344"))
        assertEquals(3, KeyLight.panelKeyOf("PwmKeyEventInterceptManager intercept keyCode = 3     policyFlags = 570425344"))
        assertNull(KeyLight.panelKeyOf("PwmKeyEventInterceptManager intercept keyCode = 88     policyFlags = 721420288"))
        assertNull(KeyLight.panelKeyOf("interceptKeyTq keycode=4 interactive=true"))
    }
}
