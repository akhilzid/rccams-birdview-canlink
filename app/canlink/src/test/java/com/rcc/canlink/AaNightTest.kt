package com.rcc.canlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Finding the receiver's sessions from its service object (AaNightFeed.sessions), on stand-ins shaped like the real ones. */
class AaNightTest {
    class Gal { var sensors: Any? = null }
    open class Machine                                   // (stands for Android's StateMachine: not one of the receiver's own classes)
    class Session(val name: String) : Machine() { private val kQ = Gal(); private val other = "text"; fun gal() = kQ }
    class Manager { private var usb: Session? = null; private val wireless = HashMap<String, Session>(); private var self: Manager? = this
        fun set(a: Session?, b: Session?) { usb = a; if (b != null) wireless["x"] = b } }
    class TheService { private val manager = Manager(); private val count = 3; fun manager() = manager }

    private val own = "com.rcc.canlink.AaNightTest"
    private val gal = Gal::class.java.name

    @Test fun sessionsAreFound_throughFieldsAndMaps_eachOnce() {
        val s = TheService(); val a = Session("a"); val b = Session("b")
        s.manager().set(a, b)
        val found = AaNightFeed.sessions(listOf(s), own, gal)
        assertEquals(2, found.size)
        assertTrue(found.any { it.first === a && it.second === a.gal() })
        assertTrue(found.any { it.first === b && it.second === b.gal() })
    }

    @Test fun withNoSession_nothingIsFound_andALoopEnds() {
        val s = TheService()                             // (the manager points at itself)
        assertTrue(AaNightFeed.sessions(listOf(s), own, gal).isEmpty())
        val a = Session("a"); s.manager().set(a, a)       // the same session reached two ways
        val found = AaNightFeed.sessions(listOf(s, s), own, gal)
        assertEquals(1, found.size); assertSame(a, found[0].first)
    }

    @Test fun objectsOfOtherPrograms_areNotLookedInto() {
        class Stranger { val hidden = Session("z") }
        val found = AaNightFeed.sessions(listOf(Stranger()), "com.rcc.canlink.AaNightTest\$TheService", gal)
        assertTrue(found.isEmpty())
    }
}
