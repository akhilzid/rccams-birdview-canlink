package com.rcc.canlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which call the notice is about, with one call and with two (see Calls). */
class CallsTest {
    private var now = 1_000_000L
    private val calls = Calls { now }

    @Test fun oneIncomingCall_ringsIsOnEnds() {
        calls.told("1", Calls.RINGING, "111")
        calls.show()!!.let { assertEquals(Calls.Kind.RINGING, it.kind); assertEquals(0, it.others); assertEquals("111", it.call.num) }
        now += 5000
        calls.told("1", Calls.ACTIVE, "111")
        calls.show()!!.let { assertEquals(Calls.Kind.LIVE, it.kind); assertEquals(now, it.call.activeAt) }
        assertNull(calls.told("1", Calls.ENDED, "111"))
        assertNull(calls.show()); assertEquals(0, calls.count)
    }

    @Test fun aDialledCall_showsAsDialledThenOn() {
        calls.told("1", Calls.DIALLING, "111")
        assertEquals(Calls.Kind.DIALLING, calls.show()!!.kind)
        calls.told("1", Calls.ACTIVE, "111")
        assertEquals(Calls.Kind.LIVE, calls.show()!!.kind)
    }

    /** What happened on 19 Dec 2026: the second call's end must leave the first, with its running time. */
    @Test fun aSecondCallThatRingsAndGoes_leavesTheFirstOn() {
        calls.told("1", Calls.RINGING, "111"); calls.told("1", Calls.ACTIVE, "111")
        val answeredAt = now
        now += 60_000
        calls.told("2", Calls.RINGING, "222")
        calls.show()!!.let { assertEquals(Calls.Kind.RINGING, it.kind); assertEquals("222", it.call.num); assertEquals("one other call is on", 1, it.others) }
        now += 8000
        assertNull(calls.told("2", Calls.ENDED, "222"))
        calls.show()!!.let {
            assertEquals(Calls.Kind.LIVE, it.kind); assertEquals("111", it.call.num); assertEquals(0, it.others)
            assertEquals("its time runs on from its own answer", answeredAt, it.call.activeAt)
        }
        assertEquals(1, calls.count)
    }

    @Test fun aSecondCallAnswered_holdsTheFirst_andTheFirstComesBack() {
        calls.told("1", Calls.ACTIVE, "111")
        val firstAt = now
        now += 30_000
        calls.told("2", Calls.RINGING, "222")
        calls.told("1", Calls.HELD, "111"); calls.told("2", Calls.ACTIVE, "222")
        calls.show()!!.let { assertEquals(Calls.Kind.LIVE, it.kind); assertEquals("the answered one", "222", it.call.num); assertEquals(1, it.others) }
        now += 20_000
        calls.told("2", Calls.ENDED, null)
        calls.show()!!.let { assertEquals("111", it.call.num); assertEquals(Calls.HELD, it.call.state) }
        calls.told("1", Calls.ACTIVE, "111")
        calls.show()!!.let { assertEquals(Calls.ACTIVE, it.call.state); assertEquals("a hold does not start its time again", firstAt, it.call.activeAt) }
    }

    @Test fun aNameIsKept_untilTheNumberChanges() {
        val c = calls.told("1", Calls.RINGING, "111")!!
        c.name = "Somebody"
        assertEquals("Somebody", calls.told("1", Calls.ACTIVE, "111")!!.name)
        assertNull(calls.told("1", Calls.ACTIVE, "999")!!.name)
    }

    @Test fun statesThatShowNothing_keepTheCallInTheList() {
        calls.told("1", 9, "111")                // connecting
        assertNull(calls.show()); assertEquals(1, calls.count)
        calls.told("1", Calls.DIALLING, "111")
        assertEquals(Calls.Kind.DIALLING, calls.show()!!.kind)
        calls.told("1", 10, "111")               // hanging up
        assertNull(calls.show())
        calls.clear(); assertEquals(0, calls.count)
    }
}
