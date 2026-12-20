package com.rcc.birdview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which way the car rolls, by its turning sensor against the steering wheel (WheelOdo), run over the owner's test
 * of 20 Dec 2026: with R selected the car rolled forwards down a slope ten times and backwards up it three times.
 * Which way each move went is known from the turning sensor's own values looked at by hand, from the pictures' check
 * in the app's log of that drive, and from the driver.
 */
class WheelOdoDirectionTest {
    private fun lines() = javaClass.getResourceAsStream("/direction_r_roll.txt")!!.bufferedReader().readLines().filter { it.isNotEmpty() && it[0] != '#' }

    /** Feeds the recording; returns the mm rolled along the path (backwards negative) at each picture's time, and the notes. */
    private fun run(watch: Boolean): Pair<java.util.TreeMap<Double, Double>, List<String>> {
        val odo = WheelOdo(2400.0, 1214.5); odo.lagMs = 40.0; odo.watchDirection = watch
        val rolled = java.util.TreeMap<Double, Double>(); val notes = ArrayList<String>()
        for (l in lines()) {
            val c = l.split(','); val t = c[1].toDouble(); val at = Math.round(t)
            when (c[0]) {
                "W" -> odo.wheels(at, c[2].toInt(), c[3].toInt())
                "S" -> odo.steering(at, c[2].toInt())
                "G" -> odo.reverse(at, c[2] == "1")
                "Y" -> odo.turnRate(at, c[2].toInt())
                "P" -> odo.pulses(at, c[2].toLong(), c[3].toLong())
                "F" -> { rolled[t] = odo.pose(t)[3]; while (true) notes.add(odo.takeNote() ?: break) }
            }
        }
        return rolled to notes
    }

    // the moves: from, to (ms of the recording), 1 forwards / -1 backwards, and what the gear said
    private val moves = listOf(
        Triple(4500.0, 11500.0, 1),      // in D, forwards
        Triple(16500.0, 24500.0, 1),     // R selected from here on: rolling forwards, the wheel turned a lot
        Triple(29500.0, 33500.0, 1),     // forwards, the steering wheel about 30 degrees
        Triple(34800.0, 37800.0, 1),     // forwards, about 20 degrees
        Triple(40800.0, 46800.0, 1),     // forwards twice, about 20 degrees
        Triple(47300.0, 53300.0, 1),     // forwards, 3.5 m
        Triple(56300.0, 58600.0, 1),     // forwards, 0.3 m
        Triple(58900.0, 67600.0, -1),    // backwards, 3.4 m
        Triple(73400.0, 95500.0, -1))    // backwards, 6 m

    @Test fun everyMoveGoesTheWayTheCarRolled() {
        val (now, notes) = run(true)
        val (before, _) = run(false)
        for ((from, to, way) in moves) {
            val gone = now.ceilingEntry(to)!!.value - now.ceilingEntry(from)!!.value
            val byGear = before.ceilingEntry(to)!!.value - before.ceilingEntry(from)!!.value
            assertTrue("the move $from-$to: ${Math.abs(byGear)} mm by the wheels", Math.abs(byGear) > 250.0)
            assertEquals("the move $from-$to rolled ${if (way > 0) "forwards" else "backwards"}: $gone mm (by the gear's word alone $byGear)", way * Math.abs(byGear), gone, Math.abs(byGear) * 0.08 + 30.0)
        }
        // forwards in R: turned round by the turning sensor, every time from the roll's start
        val turned = notes.count { it.contains("turning sensor") }
        assertTrue("rolls turned round by the turning sensor: $turned ($notes)", turned in 9..13)
        assertTrue("none turned round in mid-roll: $notes", notes.none { it.contains("from where that began") })
    }

    @Test fun byTheGearAloneTheForwardRollsInReverseGoBackwards() {
        // (what the car's place was before 0.49.0, and still is with the watch off)
        val (before, _) = run(false)
        val gone = before.ceilingEntry(53300.0)!!.value - before.ceilingEntry(47300.0)!!.value
        assertTrue("3.5 m forwards with R selected, taken as backwards: $gone", gone < -3000.0)
    }

    @Test fun anOpenRollIsNotSureAndASettledOneIs() {
        val odo = WheelOdo(2400.0, 0.0); odo.lagMs = 40.0
        odo.reverse(0, false); odo.steering(0, 0)
        odo.wheels(0, 0, 0); odo.pose(0.0)
        // rolling straight: nothing shows the direction
        var t = 1000L
        odo.wheels(t, 10, 10)
        while (t < 1400) { t += 40; odo.wheels(t, 10 + (t % 3).toInt(), 10); odo.turnRate(t, -15); odo.pose(t.toDouble()) }
        assertTrue("open while nothing has shown the direction", odo.directionOpen)
        assertTrue("nothing of the roll is sure: ${odo.sureUntil}", odo.sureUntil <= 1000.0)
        // ... until 1.2 m have been rolled (10 turns a minute is 0.3 m/s)
        while (t < 6000) { t += 40; odo.wheels(t, 10 + (t % 3).toInt(), 10); odo.turnRate(t, -15); odo.pose(t.toDouble()) }
        assertTrue("settled by the distance", !odo.directionOpen)
        assertTrue("sure again, up to the values that have arrived: ${odo.sureUntil}", odo.sureUntil > 5500.0)
        assertTrue("forwards, as the gear said", odo.pose(t.toDouble())[3] > 1200.0)
    }

    @Test fun steeringLeftAndTurningRightIsBackwards() {
        val odo = WheelOdo(2400.0, 0.0); odo.lagMs = 40.0
        odo.reverse(0, false); odo.steering(0, 1800)          // the wheel half a turn to the left
        odo.wheels(0, 0, 0); odo.pose(0.0)
        var t = 1000L
        // 20 turns a minute (0.6 m/s) with the road wheels at 11 degrees: 2.8 degrees a second; the sensor shows it to the right
        val raw = -15 - Math.round(2.8 / 0.021).toInt()
        while (t < 2000) { t += 40; odo.wheels(t, 20 + (t % 2).toInt(), 20); odo.turnRate(t, raw); odo.pose(t.toDouble()) }
        assertTrue("turned round", odo.reversing)
        assertEquals("one roll settled by the turning sensor, and turned round", 1, odo.turnedRound)
        val rolled = odo.pose(t.toDouble())[3]
        assertTrue("backwards from the roll's start: $rolled mm", rolled < -450.0)
    }
}
