package com.rcc.birdview

/**
 * The car's movement from its own wheels and steering wheel, as CAN Link reads them off the car's bus: the ground
 * memory's source of movement when they are to be had (the pictures are the fallback, see GroundFill).
 *
 * Distance: the rear wheels' pulse counters (86 a turn of the wheel, 21 mm of road each) while CAN Link tells them,
 * else the rear wheels' speeds (turns a minute) times the tyre's length round. Over the arrival of 18 Dec 2026
 * (full-rate values from the adapter's motion messages) the two agree within about 1 % while the car rolls, but in the
 * last second before the stop the speed message, being smoothed, still gave 291 mm where the wheels turned 224: the
 * ground painted while braking was stretched by that. The counters stop when the wheels stop. Both are times `scale`
 * (1.03: it fitted the pictures best, so it belongs to the cameras' ground, not to the speed message). Turn: the steering wheel's angle
 * through one ratio; the rear axle's middle then runs on a circle of bend tan(road-wheel angle) / wheelbase; while the
 * counters are told, the sum of the turn is kept to what the rear wheels' difference says (see wheelTurn).
 * Backwards when the selector says R, until the car itself shows otherwise (see "which way the car rolls" below).
 * The figures were fitted on the drives of 17 Dec 2026 (the same model in
 * Python: sim/wheelodo.py (not included), where it was first tried against recordings).
 *
 * The values reach the stereo late: about 0.4 s behind the pictures (the adapter hands each message on only about six
 * times a second, and only when it has changed). So the car's place for a picture is: what the values that have
 * arrived tell for sure (up to 0.4 s ago), carried on to now as the last values say. Without that the remembered
 * ground lay decimetres out of place whenever the car moved (sim/wheelfill.py, the roll of 17 Dec 2026).
 *
 * Times are milliseconds on any clock that only runs forwards, the same for the values and for the pictures.
 */
class WheelOdo(private val wheelbase: Double, private val axleToMiddle: Double) {
    /** Wheel distance to distance in the bird view: 1.03 fitted the pictures best (sim, first drive); 1 = as measured. */
    @Volatile var scale = 1.0
    @Volatile var lagMs = LAG_MS
    /** See SMOOTH_MS; 0 = the last gap's speed alone (as before 0.41.0, for comparing). */
    @Volatile var smoothMs = SMOOTH_MS
    /** See PULSE_LATE_MS; changeable for a trial on the car (PRETEND --ei pulselate N, -1 = back to the default). */
    @Volatile var pulseLateMs = PULSE_LATE_MS

    private class Series(val keepMs: Double) {
        var t = DoubleArray(64); var v = DoubleArray(64); var n = 0
        fun add(at: Double, value: Double) {
            if (n > 0 && at < t[n - 1]) return                 // out of order: not taken
            if (n == t.size) {
                // drop what is too old to be asked for again; grow only if that frees nothing
                var from = 0
                while (from < n - 2 && t[from + 1] < at - keepMs) from++
                if (from == 0) { t = t.copyOf(n * 2); v = v.copyOf(n * 2) }
                else { System.arraycopy(t, from, t, 0, n - from); System.arraycopy(v, from, v, 0, n - from); n -= from }
            }
            t[n] = at; v[n] = value; n++
        }
        /** The last value that had arrived by `at` (0 before the first). */
        fun held(at: Double): Double {
            var lo = 0; var hi = n - 1; var i = -1
            while (lo <= hi) { val m = (lo + hi) ushr 1; if (t[m] <= at) { i = m; lo = m + 1 } else hi = m - 1 }
            return if (i < 0) 0.0 else v[i]
        }
        fun clear() { n = 0 }
    }

    private val speed = Series(5000.0)       // mm/s along the road, never negative
    // From the pulse counters: the speed over each gap between two changes of the rear counters, filed at the second
    // change's arrival; read PULSE_LATE_MS later than the other values (they tell of an earlier moment, see below).
    private val pulseSpeed = Series(5000.0)
    private val pulseChange = Series(5000.0) // arrival of each change, for "has the car stopped": no change for PULSE_STALE_MS
    private var pulseAt = Double.NaN; private var pulseTotal = 0L; private var pulseL = 0L; private var pulseR = 0L
    // The turn by the rear wheels: (left - right) distance / REAR_TRACK, to the right, summed at each change of the
    // counters (backwards in reverse). The steering model gives the turn from moment to moment; this keeps its sum
    // true: after each sure stretch the heading is drawn towards the wheels' by the share of TURN_BLEND_MM driven.
    private val wheelTurn = Series(5000.0); private var turnSum = 0.0
    private val wheelTurnPlain = Series(5000.0); private var turnPlain = 0.0     // the same summed as if always forwards: to put the sum right when the direction is turned round after the fact
    private var hAnchor = Double.NaN; private var wAnchor = 0.0
    @Volatile var byPulses = false; private set      // the last distance came from the counters
    private var pulsesHeard = Double.NaN     // when CAN Link last told the counters, changed or not (a standing car's do not change)
    /** CAN Link told the counters again (they may not have changed): they are still to be had. */
    @Synchronized fun pulsesHeard(atMs: Long) { if (pulsesHeard.isNaN() || atMs > pulsesHeard) pulsesHeard = atMs.toDouble() }
    private fun countersOn(now: Double) = pulseChange.n > 0 && !pulsesHeard.isNaN() && now - pulsesHeard < 3000.0
    private val steer = Series(5000.0)       // degrees of the steering wheel, left positive
    private val gear = Series(5000.0)        // -1 in reverse, else 1
    private var at = Double.NaN              // the time the sure place holds for (0.4 s behind the newest picture asked for)
    private var x = 0.0; private var z = 0.0; private var h = 0.0     // the rear axle's middle: mm north, mm east, turned to the right
    private var r = 0.0                      // mm the rear axle's middle has rolled along its path, backwards negative (for the 3D model's wheels)
    @Volatile var lastAt = 0L; private set   // when anything last arrived
    @Volatile var kmh = 0f; private set      // the speed last told

    @Synchronized fun wheels(atMs: Long, rearLeftRpm: Int, rearRightRpm: Int) {
        val mmS = (rearLeftRpm + rearRightRpm) / 2.0 * TYRE_ROUND / 60.0
        speed.add(atMs.toDouble(), mmS); kmh = (mmS * 0.0036).toFloat()
        if (watchDirection) rolling(atMs.toDouble(), mmS)
    }
    /**
     * The rear wheels' pulse counters as CAN Link keeps them (running totals since it started; they count up whichever
     * way the car rolls), told when they have changed, with when that was.
     */
    @Synchronized fun pulses(atMs: Long, rearLeft: Long, rearRight: Long) {
        val total = rearLeft + rearRight; val at = atMs.toDouble()
        if (pulsesHeard.isNaN() || at > pulsesHeard) pulsesHeard = at
        val gap = at - pulseAt
        if (!pulseAt.isNaN() && gap > 20.0 && gap < 1500.0 && total >= pulseTotal) {
            val mmS = (total - pulseTotal) / 2.0 * MM_A_PULSE / gap * 1000.0
            if (mmS < 17_000.0) {                                                        // more than 60 km/h: counts lost, not taken
                pulseSpeed.add(at, mmS); pulseChange.add(at, at)
                val g = if (gear.held(at) < 0.0) -1.0 else 1.0
                val step = ((rearLeft - pulseL) - (rearRight - pulseR)) * MM_A_PULSE / REAR_TRACK
                turnSum += g * step; turnPlain += step
                wheelTurn.add(at, turnSum); wheelTurnPlain.add(at, turnPlain)
            }
        } else if (!pulseAt.isNaN() && gap >= 1500.0) pulseChange.add(at, at)             // after a silence: a start, speed not yet known
        if (pulseAt.isNaN() || gap > 20.0 || total < pulseTotal) {
            if (pulseAt.isNaN() || gap >= 1500.0 || total < pulseTotal) hAnchor = Double.NaN    // a fresh start: compare from here on
            pulseAt = at; pulseTotal = total; pulseL = rearLeft; pulseR = rearRight
        }
    }
    /**
     * How fast the speed changes now (mm/s2, plus = speeding up), by the speed message over the last 0.4 s: it is
     * smooth (0.03 m/s a step), where the pulse counters, 21 mm a pulse, are too coarse for it at parking speed.
     */
    @Synchronized fun accel(atMs: Long): Double {
        val t = atMs.toDouble()
        return (speed.held(t) - speed.held(t - 400.0)) / 0.4
    }
    @Synchronized fun steering(atMs: Long, tenthsOfDegree: Int) { steer.add(atMs.toDouble(), tenthsOfDegree / 10.0) }
    @Synchronized fun reverse(atMs: Long, on: Boolean) {
        val t = atMs.toDouble(); val d = if (on) -1.0 else 1.0
        selectorDir = d
        if (!watchDirection || rollFrom.isNaN()) { gear.add(t, d); return }       // standing: the next roll begins with it
        when {
            // the gear's word came while the car already rolls and nothing has shown which way: it is taken for the whole roll
            // (17 Dec 2026: the selector's message reached the stereo 4.7 s after the car began to roll back)
            rollOpen -> if (gearFrom(rollFrom, d)) notes.add("the gear's word came after the car began to roll: taken for this roll from its start")
            // settled by the turning sensor or the pictures: the car rolls as it rolls; the gear counts from the next standstill
            rollBy == BY_TURN || rollBy == BY_PICTURES -> {}
            // nothing but the distance had settled it: as before, from now, and open again
            else -> { gear.add(t, d); rollFrom = t; rollOpen = true; rollBy = 0; rollMm = 0.0; turnE = 0.0; turnM = 0.0; turnEE = 0.0; turnFrom = t }
        }
    }
    /** CAN Link is there and reading, though nothing has changed (a standing car sends nothing new). */
    fun alive(atMs: Long) { if (lastAt == 0L || atMs - lastAt > 1500) silentUntil = atMs; lastAt = atMs }
    fun fresh(nowMs: Long) = lastAt != 0L && nowMs - lastAt < 2500
    /** The pictures show the car rolling the other way than the gear last told (see GroundFill): turned round from now. */
    @Synchronized fun turnRound(atMs: Long) { gear.add(atMs.toDouble(), if (gear.held(atMs.toDouble()) < 0.0) 1.0 else -1.0) }

    // ---- which way the car rolls ----
    // The wheels do not say which way they turn, and no message on the car's bus does (looked for in a recording of
    // the car rolling forwards down a slope with R selected, 20 Dec 2026: the speeds have no sign, the pulse counters
    // count up both ways, the motor's torque follows gear and pedal). The gear says which way the driver means to go.
    // What does tell is the car's turning sensor against the steering wheel: steering left and turning left is
    // forwards, steering left and turning right is backwards. In that recording it was right in all rolls in which
    // the wheel was turned a little, 0.1 to 1.0 s and at most 0.35 m after the start; the pictures (GroundFill's
    // old check) took 0.5 to 5 s.
    //
    // A roll: from one standstill to the next (a car cannot change its direction without standing in between). It
    // begins by the gear's word and is "open" until something has shown the direction: the turning sensor (the turn
    // expected for forwards has summed to TURN_OPEN_DEG, whichever way the wheel was turned, and the turn seen goes
    // with it or against it by at least TURN_SHARE: the two multiplied and summed, so that a wheel swung through
    // its middle at the start does not cancel itself out), the pictures (GroundFill), or OPEN_MM rolled with
    // neither speaking. Shown to be the other
    // way, the whole roll is turned round from its start: the place is taken back to where the roll began and run
    // again. While a roll is open nothing of it counts as sure (`sureUntil`), so the ground memory paints none of
    // its pictures and has nothing to take back (the owner, 20 Dec 2026: room round the car "as a buffer for
    // recovering": the memory's 1.5 m round the body is that room).
    /** Off: the gear's word alone, as before 0.49.0 (for comparing, and for the tests against the first model). */
    @Volatile var watchDirection = true
    private var selectorDir = 1.0             // the gear's last word: -1 in reverse
    private var stoodFrom = Double.NaN        // when the present standstill began; NaN while rolling
    private var rollFrom = Double.NaN         // the present roll: the direction is one from here on; NaN while standing
    private var rollOpen = false; private var rollBy = 0; private var rollMm = 0.0; private var rollSeenAt = Double.NaN
    // the turning sensor's sums since `turnFrom`: the turn expected for forwards (degrees, without its sign), expected x seen, expected x expected
    private var turnZero = TURN_ZERO; private var turnE = 0.0; private var turnM = 0.0; private var turnEE = 0.0; private var turnFrom = Double.NaN; private var turnSeenAt = Double.NaN
    private val notes = java.util.ArrayDeque<String>()
    /** What has happened to the direction since last asked, for the log (null: nothing). */
    @Synchronized fun takeNote(): String? = notes.pollFirst()
    /** The present roll's direction has not been shown yet: nothing of it is sure. */
    val directionOpen: Boolean @Synchronized get() = watchDirection && rollOpen && !rollFrom.isNaN()
    /** How the turning sensor has done, for the log: rolls it settled, and of those turned round. */
    @Volatile var turnSettled = 0; private set
    @Volatile var turnedRound = 0; private set

    private fun rolling(t: Double, mmS: Double) {
        if (mmS <= STAND_MM_S) {
            if (!rollFrom.isNaN()) {
                // the roll is over. Still open: a last look at the turning sensor with less asked of it, else the gear's word stands
                if (rollOpen && turnE >= TURN_LAST_DEG && Math.abs(turnM) >= TURN_SHARE * turnEE) shown(if (turnM > 0) 1.0 else -1.0, rollFrom, BY_TURN)
                rollFrom = Double.NaN; rollOpen = false; stoodFrom = t
            } else if (stoodFrom.isNaN()) stoodFrom = t
            return
        }
        if (rollFrom.isNaN()) {
            // A roll begins, by the gear's word. From a little before the first speed above nothing (the counters'
            // first pulses tell of an earlier moment), but not from before the car stood.
            val from = if (stoodFrom.isNaN()) t else maxOf(stoodFrom, t - ROLL_LEAD_MS)
            rollFrom = from; stoodFrom = Double.NaN; rollOpen = true; rollBy = 0; rollMm = 0.0; turnE = 0.0; turnM = 0.0; turnEE = 0.0; turnFrom = from
            gearFrom(from, selectorDir)
        } else if (!rollSeenAt.isNaN()) {
            rollMm += mmS * minOf(t - rollSeenAt, 200.0) / 1000.0
            if (rollOpen && rollMm >= OPEN_MM) { rollOpen = false; rollBy = BY_DISTANCE }
        }
        rollSeenAt = t
    }

    /**
     * The turning sensor's value as CAN Link hands it on (message 2DB bytes 5-6: about 0.021 degrees a second a
     * step, left positive, about -15 at rest; the rest value is learnt while the car stands).
     */
    @Synchronized fun turnRate(atMs: Long, raw: Int) {
        val t = atMs.toDouble()
        val dt = if (turnSeenAt.isNaN()) 0.0 else minOf(t - turnSeenAt, 200.0) / 1000.0
        turnSeenAt = t
        val v = speed.held(t)
        if (v <= STAND_MM_S) {
            if (v == 0.0 && !stoodFrom.isNaN() && t - stoodFrom > 500.0 && Math.abs(raw - turnZero) < 40.0) turnZero += (raw - turnZero) * 0.02
            return
        }
        if (!watchDirection || rollFrom.isNaN()) return
        // the turn expected if the car rolls forwards (degrees a second to the left), and the turn seen
        val e = Math.toDegrees(Math.tan(Math.toRadians((steer.held(t) - STEERING_STRAIGHT) / STEERING_RATIO)) / wheelbase * v)
        val m = (raw - turnZero) * TURN_STEP
        turnE += Math.abs(e) * dt; turnM += m * e * dt; turnEE += e * e * dt
        if (turnE >= (if (rollOpen) TURN_OPEN_DEG else TURN_AGAIN_DEG)) {
            if (Math.abs(turnM) >= TURN_SHARE * turnEE) shown(if (turnM > 0) 1.0 else -1.0, turnFrom, BY_TURN)
            turnE = 0.0; turnM = 0.0; turnEE = 0.0; turnFrom = t
        }
    }

    /**
     * The pictures show the car rolling forwards or backwards (GroundFill: six measurements in a row, both sides
     * clearly moving). Returns true when that turned the direction round.
     */
    @Synchronized fun picturesShow(atMs: Long, forwards: Boolean): Boolean {
        val d = if (forwards) 1.0 else -1.0; val t = atMs.toDouble()
        val was = if (gear.n > 0) gear.v[gear.n - 1] else 1.0
        if (!watchDirection || rollFrom.isNaN()) { if (d != was) gear.add(t, d); return d != was }
        return shown(d, t - PICTURES_SPAN_MS, BY_PICTURES)
    }

    // The direction has been shown: `d` (1 forwards, -1 backwards), by what, and from when that showed it.
    private fun shown(d: Double, from: Double, by: Int): Boolean {
        val was = if (gear.n > 0) gear.v[gear.n - 1] else 1.0
        val wasOpen = rollOpen
        if (by == BY_TURN && wasOpen) turnSettled++
        rollOpen = false; rollBy = by
        if (d == was) return false
        // an open roll is turned round from its start; a settled one from where the other way began to show
        val since = if (wasOpen || rollFrom.isNaN()) rollFrom else maxOf(from, rollFrom)
        if (since.isNaN()) { gear.add(from, d); return true }
        gearFrom(since, d)
        if (by == BY_TURN) { turnedRound++; notes.add("the turning sensor shows the car rolling %s against the gear's word: this roll turned round %s".format(if (d > 0) "forwards" else "backwards", if (wasOpen) "from its start, %.0f mm in".format(rollMm) else "from where that began")) }
        return true
    }

    /** The direction is `d` from `t0` on, whatever was told for the time since. True when that changed anything; the place is then run again from there. */
    private fun gearFrom(t0: Double, d: Double): Boolean {
        var changed = gear.n == 0 || gear.held(t0) != d
        var n = gear.n
        while (n > 0 && gear.t[n - 1] >= t0) { if (gear.v[n - 1] != d) changed = true; n-- }
        gear.n = n
        if (n == 0 || gear.v[n - 1] != d) gear.add(t0, d)
        if (!changed) return false
        // the wheels' own turn, summed with the old direction since then
        var k = wheelTurn.n; while (k > 0 && wheelTurn.t[k - 1] >= t0) k--
        if (k < wheelTurn.n && wheelTurn.n == wheelTurnPlain.n) {
            var sum = if (k > 0) wheelTurn.v[k - 1] else 0.0; var plain = if (k > 0) wheelTurnPlain.v[k - 1] else 0.0
            for (i in k until wheelTurn.n) { sum += d * (wheelTurnPlain.v[i] - plain); plain = wheelTurnPlain.v[i]; wheelTurn.v[i] = sum }
            turnSum = sum
        }
        // the place: back to the last one settled before the change could count (a moment's values count for the
        // picture `lagMs` earlier), and run again from there at the next asking
        val to = t0 - lagMs - pulseLateMs
        val s = settled
        if (s.n > 0 && !at.isNaN() && at > to) {
            var i = s.n - 1; while (i > 0 && s.t[i] > to) i--
            val back = at - s.t[i]
            at = s.t[i]; x = s.x[i]; z = s.z[i]; h = s.h[i]; r = s.r[i]; s.n = i + 1
            hAnchor = Double.NaN
            notes.add("the car's place is run again from %.0f ms back, %s from there on".format(back, if (d > 0) "forwards" else "backwards"))
        }
        return true
    }
    val reversing: Boolean @Synchronized get() = gear.n > 0 && gear.v[gear.n - 1] < 0.0
    /** When word last came after a silence of more than a second and a half (or first came): what the car did before that is not known. */
    @Volatile var silentUntil = 0L; private set

    @Synchronized fun reset() { speed.clear(); steer.clear(); gear.clear(); pulseSpeed.clear(); pulseChange.clear(); pulseAt = Double.NaN; pulseTotal = 0L; byPulses = false; pulsesHeard = Double.NaN; wheelTurn.clear(); turnSum = 0.0; wheelTurnPlain.clear(); turnPlain = 0.0; selectorDir = 1.0; stoodFrom = Double.NaN; rollFrom = Double.NaN; rollOpen = false; rollBy = 0; rollSeenAt = Double.NaN; turnSeenAt = Double.NaN; turnE = 0.0; turnM = 0.0; turnEE = 0.0; notes.clear(); hAnchor = Double.NaN; at = Double.NaN; x = 0.0; z = 0.0; h = 0.0; r = 0.0; lastAt = 0L; silentUntil = 0L; kmh = 0f; lastT = Double.NaN; settled.clear() }

    /**
     * The sure places as they were settled, one at each step of the frontier: the rear axle's middle (x, z, h) at the
     * time `t`. A picture's own place is looked up here once the values for its moment have all arrived (`surePose`):
     * the ground memory paints it then, where nothing of it is guessed (see GroundFill).
     */
    private class Settled {
        var t = DoubleArray(SETTLED); var x = DoubleArray(SETTLED); var z = DoubleArray(SETTLED); var h = DoubleArray(SETTLED); var r = DoubleArray(SETTLED); var n = 0
        fun add(at: Double, px: Double, pz: Double, ph: Double, pr: Double) {
            if (n > 0 && at <= t[n - 1]) { t[n - 1] = at; x[n - 1] = px; z[n - 1] = pz; h[n - 1] = ph; r[n - 1] = pr; return }
            if (n == t.size) { val k = n / 2; for (a in arrayOf(t, x, z, h, r)) System.arraycopy(a, k, a, 0, n - k); n -= k }
            t[n] = at; x[n] = px; z[n] = pz; h[n] = ph; r[n] = pr; n++
        }
        fun clear() { n = 0 }
    }
    private val settled = Settled()

    /** Up to when the places are sure (the frontier), NaN before the first. */
    val sureUntil: Double @Synchronized get() = when {
        settled.n == 0 -> Double.NaN
        // an open roll: sure only up to where it began (a picture counts with the values `lagMs` after it)
        watchDirection && rollOpen && !rollFrom.isNaN() -> minOf(settled.t[settled.n - 1], rollFrom - lagMs - pulseLateMs)
        else -> settled.t[settled.n - 1]
    }

    /**
     * Where the car's middle was at `t`, as settled for good (mm north, mm east, turned to the right), between two settled
     * steps taken as a straight line; null when `t` is not yet sure, or older than what is kept (about 5 s).
     */
    @Synchronized fun surePose(t: Double): DoubleArray? {
        val s = settled; val n = s.n
        if (n == 0 || t > s.t[n - 1] + 1e-6 || t < s.t[0] - 1e-6) return null
        var i = 0; while (i < n - 2 && s.t[i + 1] < t) i++
        val f = if (n == 1 || s.t[i + 1] <= s.t[i]) 0.0 else ((t - s.t[i]) / (s.t[i + 1] - s.t[i])).coerceIn(0.0, 1.0)
        val j = minOf(i + 1, n - 1)
        val px = s.x[i] + (s.x[j] - s.x[i]) * f; val pz = s.z[i] + (s.z[j] - s.z[i]) * f; val ph = s.h[i] + (s.h[j] - s.h[i]) * f
        return doubleArrayOf(px + Math.cos(ph) * axleToMiddle, pz + Math.sin(ph) * axleToMiddle, ph)
    }

    /** The place the last `move` ended at (the car's middle, as `pose` gave it), or null before the first. */
    @Synchronized fun lastMoved(): DoubleArray? = if (lastT.isNaN()) null else lastPose.copyOf()

    // one stretch of time, with the values as they stood at `arrival`
    private fun run(p: DoubleArray, from: Double, to: Double, knownUntil: Double): Double {
        var t = from; var driven = 0.0
        while (t < to - 1e-6) {
            val dt = minOf(STEP_MS, to - t)
            val arrival = minOf(t + dt / 2 + lagMs, knownUntil)
            val g = gear.held(arrival)
            val ds = along(t + dt / 2, knownUntil, arrival) * (if (g < 0.0) -1.0 else 1.0) * dt / 1000.0
            val bend = Math.tan(Math.toRadians((steer.held(arrival) - STEERING_STRAIGHT) / STEERING_RATIO)) / wheelbase   // to the left, per mm
            p[0] += Math.cos(p[2]) * ds; p[1] += Math.sin(p[2]) * ds; p[2] -= bend * ds
            if (p.size > 3) p[3] += ds
            driven += Math.abs(ds); t += dt
        }
        return driven
    }

    /**
     * The speed along the road (mm/s) for the moment `t`: by the pulse counters while they have been told within the
     * last 3 s, else by the speed message (times `scale`, which made up for its shortfall at walking pace). The counters'
     * speed for a moment is the one filed PULSE_LATE_MS after it (as far as known by `knownUntil`); with no change of the
     * counters for PULSE_STALE_MS before that, the car stands. Both times `scale`.
     */
    private fun along(t: Double, knownUntil: Double, arrival: Double): Double {
        if (countersOn(knownUntil)) {
            val want = t + lagMs + pulseLateMs
            val pa = minOf(want, knownUntil)
            val lastChange = pulseChange.held(pa)
            byPulses = true
            if (lastChange <= 0.0) return 0.0
            // the next change is due within a counter message (100 ms) or the time a pulse takes at the last speed, give
            // or take half: when it is overdue the car has stopped (holding the last speed rolled it on 10 cm past the stop)
            // Not yet told (carried on): the counters' speed over the last SMOOTH_MS, not that of the last gap alone. One
            // gap holds only a few pulses of 21 mm (about 7 at 5 km/h), so its speed jumps by a pulse's worth from gap to
            // gap, and the place carried on with it jumped 2-4 cm from picture to picture (18 Dec 2026: the owner's "jumping
            // each value of wheel speed pulse"). The sure part keeps each gap's own speed: its distance is the pulses'.
            val v = if (want > knownUntil + 1e-6) smoothPulseSpeed(pa) else pulseSpeed.held(pa)
            val due = 1.5 * maxOf(110.0, if (v > 1.0) MM_A_PULSE / v * 1000.0 else PULSE_STALE_MS)
            return if (pa - lastChange > minOf(due, PULSE_STALE_MS)) 0.0 else v * scale
        }
        byPulses = false
        return speed.held(arrival) * scale
    }

    /** The counters' speed evened over the SMOOTH_MS up to `pa` (each gap's speed counted for the time it held). */
    private fun smoothPulseSpeed(pa: Double): Double {
        if (smoothMs <= 0.0) return pulseSpeed.held(pa)
        var sum = 0.0; var k = 0
        var q = pa - smoothMs
        // (a moment with no change of the counters for PULSE_STALE_MS before it counts as standing: the last speed
        // before a stop is still held then, and was else carried into the pull-away)
        while (q <= pa + 1e-6) { if (q - pulseChange.held(q) <= PULSE_STALE_MS) sum += pulseSpeed.held(q); k++; q += 10.0 }
        return sum / k
    }

    /** Where the car's middle is at the moment a picture taken at `t` shows: mm north, mm east, turned to the right (rad). */
    @Synchronized fun pose(t: Double): DoubleArray {
        // what is sure goes as far as the values for it have arrived: with the counters PULSE_LATE_MS less far
        val frontier = t - lagMs - (if (countersOn(t)) pulseLateMs else 0.0)
        // first asked, or not asked for seconds (another view showed, the memory rested): what lay between is not followed
        if (at.isNaN() || frontier - at > 3000.0) { at = frontier; hAnchor = Double.NaN; settled.clear(); settled.add(at, x, z, h, r) }
        // (a long way to catch up, after a roll was turned round from its start: in steps of a picture's time, so
        // that the places of the pictures waiting in between are settled as closely as ever)
        while (frontier > at) {
            val to = if (frontier - at > 100.0) at + 40.0 else frontier
            val p = doubleArrayOf(x, z, h, r); val driven = run(p, at, to, t); x = p[0]; z = p[1]; h = p[2]; r = p[3]; at = to
            // the turn kept true by the wheels (see wheelTurn): the wheels' turn up to the frontier has arrived by now
            if (countersOn(t) && wheelTurn.n > 0) {
                val w = wheelTurn.held(minOf(to + lagMs + pulseLateMs, t))
                if (hAnchor.isNaN()) { hAnchor = h; wAnchor = w }
                else if (driven > 0.0) h += ((w - wAnchor) - (h - hAnchor)) * minOf(1.0, driven / TURN_BLEND_MM)
            } else hAnchor = Double.NaN
            settled.add(at, x, z, h, r)
        }
        val p = doubleArrayOf(x, z, h, r)
        run(p, at, t, t)                                        // not yet told: carried on as the last values say
        // (a fourth number: mm rolled along the path so far, backwards negative, times `scale`)
        return doubleArrayOf(p[0] + Math.cos(p[2]) * axleToMiddle, p[1] + Math.sin(p[2]) * axleToMiddle, p[2], p[3])
    }

    private var lastT = Double.NaN; private var lastPose = DoubleArray(3)
    /** From the picture at `t0` to the one at `t1`: forward mm and to the right mm (along the car as it stood at t0), turn to the right (rad). */
    @Synchronized fun move(t0: Double, t1: Double): DoubleArray {
        if (lastT != t0) { lastPose = pose(t0); lastT = t0 }
        val a = lastPose; val b = pose(t1)
        lastPose = b; lastT = t1
        val dx = b[0] - a[0]; val dz = b[1] - a[1]; val c = Math.cos(a[2]); val s = Math.sin(a[2])
        return doubleArrayOf(c * dx + s * dz, -s * dx + c * dz, b[2] - a[2])
    }

    companion object {
        const val TYRE_ROUND = 1804.0          // mm a turn of the wheel (175/65 R14; GPS at a steady speed, 17 Dec 2026)
        const val STEERING_RATIO = 16.43       // steering wheel degrees per road-wheel degree (from the rear wheels' left-right difference)
        const val STEERING_STRAIGHT = -1.3     // the steering wheel's reading when the car runs straight
        const val LAG_MS = 375.0
        /** mm of road a pulse: the tyre's length round over 86 pulses a turn (drive of 17 Dec 2026, the four wheels within 0.2 %). */
        const val MM_A_PULSE = TYRE_ROUND / 86.0
        /**
         * The counters' speed is read this much later than the other values: the counters (message 290) run about 100 ms
         * behind the speed message (an analysis, not included, of the drives of 17-18 Dec 2026), and a speed
         * over a gap of about 100 ms between two counter messages tells of the gap's middle. From those bus figures; the
         * pictures of that arrival (close walls, full lock) could not settle it: to be checked on the daylight roll.
         */
        const val PULSE_LATE_MS = 150.0
        /** The rear wheels' track (mm between the two tyres' middles), fitted to the car's turning sensor on the arrival of 18 Dec 2026 (two 92 degree turns within 1 %). */
        const val REAR_TRACK = 1401.0
        /** The steering model's turn is drawn to the wheels' over this much driving: wheels for the sum, steering for the moment (one pulse of difference is 0.86 degrees). */
        const val TURN_BLEND_MM = 1000.0
        /** No change of the counters for this long: the car stands (at 0.3 km/h a pulse comes every 250 ms). */
        const val PULSE_STALE_MS = 400.0
        const val STEP_MS = 20.0
        /** The counters' speed for the part not yet told is evened over this long (about three counter messages). */
        const val SMOOTH_MS = 300.0
        /** Settled places kept (about 10 s at 25 pictures a second): for a picture waiting to be painted, and for a roll turned round from its start. */
        const val SETTLED = 256
        /** The rear wheels at or under this (mm/s; 1.5 turns a minute, 0.16 km/h): the car stands, as far as the direction goes. */
        const val STAND_MM_S = 1.5 * TYRE_ROUND / 60.0
        /** A roll counts from this long before its first speed (the counters' first pulses tell of an earlier moment). */
        const val ROLL_LEAD_MS = 500.0
        /** Rolled this far with neither the turning sensor nor the pictures speaking: the gear's word is taken (within the 1.5 m of ground kept round the body). */
        const val OPEN_MM = 1200.0
        /** The turning sensor (2DB): degrees a second a step, left positive, and its value at rest before that is learnt. */
        const val TURN_STEP = 0.021
        const val TURN_ZERO = -15.0
        /** The turn expected for forwards must have summed to this (degrees) before the sensor is heard on an open roll; on a settled one; at a roll's end. */
        const val TURN_OPEN_DEG = 0.15
        const val TURN_AGAIN_DEG = 0.6
        const val TURN_LAST_DEG = 0.05
        /** ... and the turn seen must go with it, or against it, by at least this share (seen x expected summed, over expected x expected; in the test of 20 Dec 2026 it was 0.6 to 2.7 forwards, -0.5 to -0.7 backwards). */
        const val TURN_SHARE = 0.35
        /** The pictures' six measurements span about this long. */
        const val PICTURES_SPAN_MS = 500.0
        const val BY_TURN = 1; const val BY_PICTURES = 2; const val BY_DISTANCE = 3
    }
}
