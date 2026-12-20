package com.rcc.canlink

/**
 * The car's state, as read from the adapter's serial line: from the adapter's own messages (types 11, 12, 1A, 31,
 * 41) and from the car's raw CAN messages, which the adapter's added sniffer passes on inside type-F0 messages.
 *
 * Where each signal sits was found on the car, a Tata Tiago EV (2024), on 17 Dec 2026, by doing each action and
 * watching the bus. "Confirmed" below means the action was repeated or agreed with the instrument cluster;
 * "candidate" means seen once or inferred. Numbers are the CAN message number, the byte (0 first) and the bit.
 *
 * Nothing is known before its message has arrived: every value starts as null.
 */
class Car {
    // --- from the raw bus
    var locked: Boolean? = null            // 2D2 byte 6 bit 5: 0 locked, 1 unlocked (confirmed, two cycles)
    var brake: Boolean? = null             // 2D2 byte 2 bit 7 (confirmed, three presses)
    var brakePressure: Int? = null         // 244 bytes 4-5: 0 released, about 850 on a firm press (confirmed)
    var lights: Boolean? = null            // 2D2 byte 1 bit 0 (confirmed; the adapter's own "lights" flag is the same bit)
    /** The mirrors are folded: not from the car's bus (it says nothing of them) but the bird view's word, kept here by LinkService; null: not known. */
    @Volatile var mirrorsFolded: Boolean? = null
    /** The charging socket's lid is open: the bird view's word too (its left mirror camera sees the lid; the car has no switch on it), kept here by LinkService; null: not known. */
    @Volatile var lidOpen: Boolean? = null
    var leftLitAt = 0L; var rightLitAt = 0L      // when the left / right indicator's bit last came on (CarLamps.steadyMs)
    var indicators: Int? = null            // 2D2 byte 1: 0x10 right, 0x80 left, both = hazard (read from the adapter's program)
    var selector: Char? = null             // 286 byte 4: 8 R, 1 N, 2 D, 7 S (confirmed)
    var reverseEngaged: Boolean? = null    // 2D0 byte 1 bit 6: reverse really engaged, not only selected (confirmed)
    var handbrake: Boolean? = null         // 2B5 byte 2 bit 3: 1 pulled (confirmed twice)
    var driverBelt: Boolean? = null        // 103 byte 3 low two bits: 0 fastened, 3 not (confirmed)
    var passengerUnbelted: Boolean? = null // 103 byte 3 bit 2: passenger seat occupied and belt not fastened (confirmed)
    /**
     * 3B2 byte 4 bit 4: the daytime running lamps are lit. Settled with the owner on 17 Dec 2026: they come on by
     * themselves after a start; the park-lamp switch flicked on twice (off-on-off-on-off) turns them off by hand, the
     * same again turns them on, and a hand-made "off" lasts until the key is taken out; and they go out whenever the
     * parking lamps or headlamps are on. The bit followed all of that: on 0.4 s after the lamps went off, off 0.4 to
     * 0.7 s after they came on (five times within seven seconds), and toggled by each double flick.
     * (A first reading had it the wrong way round, as "switched off by hand".)
     */
    var drlOn: Boolean? = null
    var doors: Int? = null                 // 3B2: bit 0x80 front left, 0x40 front right, 0x20 rear left, 0x10 rear right, 0x08 boot
    var steeringRaw: Int? = null           // 0C0 bytes 0-1, low byte first, signed (the adapter's program reads it so)
    var wheels: IntArray? = null           // 174: wheel speeds front left, front right, rear left, rear right (order seen in turns, drive of 17 Dec 2026), 12 bits each, in turns a minute of the wheel. One turn a minute is 0.108 km/h on this car's tyres: 3 km of the odometer gave 0.1079 to 0.1094, the GPS at a steady 35 km/h 0.108 (drive of 17 Dec 2026)
    /**
     * 290: the four wheels' pulse counters, 10 bits each, here as running totals since this object was made, in the order
     * front left, front right, rear left, rear right (on the bus they come rear right first). They count up whichever
     * way the car rolls. Each wheel gives 1.4365 pulses for every unit-second of its speed in 174 (drive of 17 Dec 2026,
     * the four wheels within 0.2 %): 86 pulses a turn of the wheel, about 21 mm of road each. With the first added program on the adapter this message was missed for seconds at a time at road speed (seen 5 times a second, with waits of up to 9 s, on the drive of 17 Dec 2026: the adapter's own program takes at most 10 messages every 8 ms from a bus that carries more), so whole turns of the counter (1024) got lost. The second added program notes every message and sends the counters in its motion message.
     */
    var wheelPulses: LongArray? = null
    private var pulsesLast: IntArray? = null
    var odometerKm: Int? = null            // 4FA bytes 3-5 (matched the cluster exactly, once)
    var outsideC: Int? = null              // 4FC byte 5 minus 40 (matched the cluster, once)
    /**
     * 245 byte 5: follows the battery's charge (found 17 Dec 2026). It read 85 with the cluster at 55 %, rose on the charger
     * and read 111 with the cluster at 76 % after a drive, 60 with the cluster at 37 %, 51 at 31 % and 45 at 26 %
     * (18 Dec 2026, standing). Not in proportion to the cluster's figure, and a straight line misses them by up to
     * 0.9 % in a bow: [chargePercentOf] is a gentle curve fitted to the five (each within 0.5 %, as near as the
     * cluster's whole percents allow: all five show the cluster's figure), carried on in straight lines beyond them
     * (below 45 at the straight line's slope, so that it never shows more than the line would near empty). Above 111 a
     * straight line to 140 at 97 %, the sixth cluster reading (19 Dec 2026).
     * More cluster readings, near full and near empty, will make it surer. It flickers by one count, so a change is
     * only told when it has moved by two.
     */
    var chargeRaw: Int? = null
    /** 245 byte 3: 02 while charging from an AC charger ("slow charging" in the car's app), 00 with the charge stopped, 80 while driving (20 Dec 2026). A fast charger has not been seen. */
    var chargeState: Int? = null
    // (bit 1 alone: the byte read 02 on the morning's charge and 82 on the afternoon's, 20 Dec 2026; bit 7 was also
    // on, by itself, through the morning's drive and not the afternoon's: not known what it tells)
    val charging: Boolean get() = (chargeState ?: 0) and 0x02 != 0
    /** Minutes of charging left (245 bytes 1-2: hours = byte 1 >> 3, quarter minutes in the 11 bits below; confirmed against the cluster and the app, 4:00 down to 1:15), null while not charging. */
    var chargeLeftMin: Int? = null
    private var leftTold: Int? = null; private var leftAt = 0L       // the car's own figure as last told, and when it last changed
    /** The charging gun is in the car's socket: 244 byte 1's upper half reads 5, with the car not ready to drive, for 1.5 s (the second and third are for safety only). */
    var gunIn: Boolean? = null
    /** When a start was last refused because the charging gun is in (CarLamps.steadyMs; 0: never). */
    @Volatile var startRefusedAt = 0L
    private var driveBit: Boolean? = null
    /** The car takes power back (244 byte 1's upper half reads 4). */
    var takingBack: Boolean? = null
    private var chargeMode: Boolean? = null; private var plugSince = 0L
    private fun plug() {
        val mode = chargeMode ?: return
        val now = CarLamps.steadyMs()
        if (mode && ready == false) {
            if (plugSince == 0L) plugSince = now
            if (now - plugSince >= PLUG_MS) set("gunIn", gunIn, true) { gunIn = it }
        } else { plugSince = 0L; set("gunIn", gunIn, false) { gunIn = it } }
    }
    private var chargeTold: Int? = null
    val chargePercent: Float? get() = chargeRaw?.let { chargePercentOf(it) }
    /**
     * 243: the pack's voltage is 14 bits, ((byte 4 & 0x3F) << 8 | byte 5) x 0.05 V (326.7-336.0 V on the drive of 17 Dec
     * 2026). The top two bits of byte 4 belong to [regenRaw]: read as bytes 4-5 whole, it showed 1150-2800 V whenever
     * power was taken back (fixed 18 Dec 2026).
     */
    var packVolts: Float? = null
    var batteryC: Int? = null              // 243 byte 1 minus 40 (candidate)
    var volts12: Float? = null             // 2D0 byte 0 / 10 (candidate)
    var whPerKmA: Int? = null              // 246 byte 3 (matched the cluster, trip A)
    var whPerKmB: Int? = null              // 246 byte 7 (matched the cluster, trip B)
    /**
     * 2C8 bytes 0 and 1: the two rear parking sensors' distance to what is behind, in cm, left then right, 0 = nothing
     * in reach (the car sends 255; bytes 2-3, for inner sensors this car lacks, are always 255). Found 18 Dec 2026 from
     * the recordings: 25 to 120 cm seen; byte 0 goes with the step in 2C6 byte 1, byte 1 with 2C6 byte 2, and those are
     * the steps the adapter's type 41 gives as left and right. Which side is which not yet checked with a wall.
     */
    var parkCm: IntArray? = null
    var parkActive: Boolean? = null        // 2C6 byte 3 bit 1: the sensors measure (on entering R or D, off above ~11 km/h and at switch-off)
    // Found in the recordings of 17-18 Dec 2026 (by search tools that are not included),
    // CANDIDATES not yet tried on purpose; units where known are rough. Told on the screen, and for the
    // ones that change all the time not as changes (they would fill the list).
    var pedal: Int? = null                 // 106 byte 3: accelerator pedal, 0 released to 200 pressed to the floor (two full presses in N, 18 Dec 2026): half of it is the percent
    var torque: Int? = null                // 113 bytes 2-3 big-endian minus 32768: motor torque, + driving, - taking back; about 1.9 N at the wheels a step
    var drawnRaw: Int? = null              // 248 (byte 0 << 4 | byte 1 >> 4): current drawn by the drive, about 33 W a step (0 standing; the A/C is not in it)
    var regenRaw: Int? = null              // 243 (byte 3 << 2 | byte 4 >> 6): power taken back, about 115 W a step (0.3-0.4 A), top seen 93
    var acRunning: Boolean? = null         // 244 byte 2 bit 7: the A/C compressor runs
    var acLoadRaw: Int? = null             // 248 (byte 4 << 4 | byte 5 >> 4): the A/C compressor's power, roughly 5 W a step (10 not ruled out)
    var cabinC: Float? = null              // 2CB byte 0 / 2 - 40: cabin temperature? (fell with the A/C on, rose with it off)
    var evaporatorC: Float? = null         // 2CB byte 4 / 2 - 40: evaporator? (8.5 °C with the compressor running, ~29.5 off)
    /**
     * 2D4 byte 6: a temperature on the A/C's side, not identified. Taken for the motor's or the coolant's until
     * 19 Dec 2026 ("rises driving, falls standing"); over all the recordings it follows the A/C, not the drive:
     * standing with the A/C off 66-68, down to 53 within three minutes of the A/C starting; its nearest twin on the
     * bus is the evaporator (2CB byte 4).
     */
    var acSideRaw: Int? = null
    /**
     * 269 byte 4: the gear really engaged, 'N' (00), 'D' (04) or 'R' (0C); '?' for any other value (S was never
     * selected in the recordings). Found 19 Dec 2026 by comparing all the recordings with the selector: the same but
     * for 13 s of two hours, at the changes. Not tried on purpose; the reversing view still goes by `reverseEngaged`.
     */
    var gearEngaged: Char? = null
    /**
     * The low beam: 2E2 byte 0 bit 7, lit by the knob's AUTO position or by hand. Until 0.25.0 this was read from 2D0
     * byte 3 bit 7, which is set only while AUTO has lit the lamps (the owner, 19 Dec 2026: "we actually detected the
     * position of the twisting knob"; their turn through the positions, each held: AUTO 2D0 b3 = 82 and 2E2 b0 = 86;
     * park 2D0 b3 = 02, 2E2 b0 = 06; headlamps by hand 2D0 b3 = 02, 2E2 b0 = 86). [lights] is the park lamps, on with all three.
     */
    var headlamps: Boolean? = null
    var lampsByAuto: Boolean? = null       // 2D0 byte 3 bit 7: the lamps are lit by the knob's AUTO position
    /**
     * The high beam, by the stalk (2D2 byte 5 bit 4: pushed for main beam or pulled for a flash) and by the lamp
     * (3B2 byte 4 bit 1, a quarter of a second later); found in the same test: on 3.5 s at the push, 1.1 s at the pull,
     * no change anywhere else. A flash works with the lamps off too.
     */
    var highBeamAsked: Boolean? = null; var highBeamLit: Boolean? = null
    val highBeam get() = highBeamAsked == true || highBeamLit == true
    var rearDemist: Boolean? = null        // 2D2 byte 1 bit 1
    var standstill: Boolean? = null        // 295 byte 4 bit 7: on below about 1 km/h, off above about 3
    var driveEngaged: Boolean? = null      // 244 byte 0 bit 6 while ready (byte 1 bit 5): on in D or R
    /** 2B7 (byte 4 << 2 | byte 5 >> 6): the range left in km, as the cluster shows it (32 = 32 on 18 Dec 2026; found as a candidate in the night's catalogue). */
    var rangeKm: Int? = null
    var carClock: String? = null           // 3C0: the car's own clock, "HH:MM:SS dd/mm" (fits real time within about 1 s)
    var verticalMg: Int? = null            // 2DA bytes 4-5 big-endian: vertical acceleration, about 1 mg a step (960 at rest)
    /** Metres driven since CAN Link started (176 bytes 0-1 count metres, 1.01 a step; they run on across switch-off and are reset by something now and then). */
    var tripMetres = 0L; private set
    private var tripLast = -1
    var ready: Boolean? = null             // 106 bytes 0-1 = 0x0C80 while the car is ready to drive, 0 when switched off and also
                                           // with the ignition on while charging (seen 17 Dec 2026): "READY", not "ignition"

    // --- from the adapter's own messages
    var ownFlags: Int? = null              // type 11 byte 0: 1 ignition, 2 lights, 4 reverse
    var ownDoors: Int? = null              // type 12 byte 2: bits as `doors`
    var ownIndicators: Int? = null         // type 1A byte 2: 1 right, 2 left, 4 hazard
    var ownSteering: Int? = null           // type 11 / 1A bytes 6-7, high byte first, signed
    var parkRear: IntArray? = null         // type 41 bytes 0-3: steps 1..6, 0xFF nothing in reach
    var parkOn: Boolean? = null            // type 41 byte 10
    var adapterVersion: String? = null     // type F0
    var climate: Climate? = null           // type 31 (the adapter builds it from the car's messages 1F8, 1F9, 1C0 and 23B)

    /**
     * The climate control as the adapter reports it (type 31). Where the bits sit is read from the stereo's own Car
     * app, which showed the same message; the air directions are from the adapter's program and not yet checked
     * against the car's display.
     */
    data class Climate(val on: Boolean, val auto: Boolean, val ac: Boolean, val econ: Boolean, val recirculation: Boolean,
                       val frontDemist: Boolean, val rearDemist: Boolean, val airTo: Int, val fan: Int, val tempRaw: Int) {
        /** Half degrees; 0xFE is the lowest setting, 0xFF the highest, 0 none. */
        val temperature: String get() = when (tempRaw) { 0 -> ""; 0xFE -> "LO"; 0xFF -> "HI"; else -> "%.1f °C".format(tempRaw / 2f) }
        val air: String get() = when (airTo) { 6 -> "face"; 5 -> "face and feet"; 3 -> "feet"; 0x0C -> "feet and windscreen"; 0x0B -> "windscreen"; else -> "" }
        fun text(): String {
            if (!on) return "CLIMATE OFF"
            return listOf(temperature, "fan $fan", air, if (ac) "AC" else "AC off", if (recirculation) "recirculation" else "fresh air",
                if (auto) "auto" else "", if (econ) "econ" else "", if (frontDemist) "front demist" else "", if (rearDemist) "rear demist" else "")
                .filter { it.isNotEmpty() }.joinToString("  ·  ")
        }
    }

    /** The adapter's clock in milliseconds, carried on across its 16-bit turn-overs; -1 before the first raw message. */
    var clockMs = -1L; private set
    private var lastStamp = -1
    var rawSeen = 0L; private set
    var snifferMode: Int? = null           // from the sniffer's answer to a command
    var snifferVersion: Int? = null        // 1: the first added program; 2: the second (notes every message, motion message, wanted list)
    var listCount = 0; var listSum = 0     // the second's wanted list as the adapter holds it: how many numbers, and their sum
    var tableFull = 0                      // messages the second had no room to note (never seen above 0)
    var d2Count = 0; var d2Result = 0      // version 3: messages put on the car's bus, and the word on the last (ClimateRequest.result)
    /** The climate's status 23B as last seen (its bytes are the setting the panel asks for, ClimateRequest). */
    @Volatile var climateStatus: ByteArray? = null
    var motionSeen = 0L; private set       // motion messages of the second
    var motionMissed = 0L; private set     // gaps in their running count
    private var motionCount = -1
    @Volatile var bundling = false; private set      // inside a motion message: the single values are being told, "motion" follows
    var turnRateRaw: Int? = null           // 2DB bytes 5-6, high byte first, signed: about 0.021 degrees a second each, left positive, about -15 at rest

    /** Called after every answer of the sniffer to a command. */
    var onAnswer: (() -> Unit)? = null

    /** Called with (name) after a signal changed; set by whoever wants to follow the car. */
    var onChange: ((String) -> Unit)? = null

    /** One message from the adapter's line (as FrameReader hands it over). */
    fun frame(type: Int, d: ByteArray) {
        when {
            type == 0xF0 && d.size == 17 && u(d, 0) == 0x02 -> sniffed(d)
            type == 0xF0 && d.size == 17 && u(d, 0) == 0x03 -> {
                snifferVersion = u(d, 4); listCount = u(d, 7); listSum = (u(d, 8) shl 8) or u(d, 9); tableFull = (u(d, 10) shl 8) or u(d, 11)
                // version 3: how many messages it has put on the bus, and what became of the last asked for
                if (u(d, 4) >= 3) { val n = u(d, 14); val r = u(d, 15); if (n != d2Count || r != d2Result) { d2Count = n; d2Result = r; onChange?.invoke("d2") } }
                set("snifferMode", snifferMode, u(d, 1)) { snifferMode = it }
                onAnswer?.invoke()
            }
            type == 0xF0 && d.size == 17 && u(d, 0) == 0x04 -> moved(d)
            type == 0xF0 -> set("adapterVersion", adapterVersion, String(d, Charsets.US_ASCII).trim { it <= ' ' }) { adapterVersion = it }
            type == 0x11 && d.size >= 8 -> {
                set("ownFlags", ownFlags, u(d, 0)) { ownFlags = it }
                set("ownSteering", ownSteering, s16(d, 6)) { ownSteering = it }
            }
            type == 0x1A && d.size >= 8 -> {
                set("ownIndicators", ownIndicators, u(d, 2)) { ownIndicators = it }
                set("ownSteering", ownSteering, s16(d, 6)) { ownSteering = it }
            }
            type == 0x12 && d.size >= 3 -> set("ownDoors", ownDoors, u(d, 2)) { ownDoors = it }
            type == 0x31 && d.size >= 7 -> set("climate", climate, Climate(
                on = u(d, 0) and 0x40 != 0, auto = u(d, 0) and 0x08 != 0, ac = u(d, 1) and 0x40 != 0, econ = u(d, 1) and 0x80 != 0,
                recirculation = (u(d, 1) shr 3) and 0x03 == 1, frontDemist = u(d, 2) and 0x10 != 0, rearDemist = u(d, 2) and 0x20 != 0,
                airTo = u(d, 4), fan = u(d, 5), tempRaw = u(d, 6))) { climate = it }
            type == 0x41 && d.size >= 11 -> {
                val p = intArrayOf(u(d, 0), u(d, 1), u(d, 2), u(d, 3))
                if (parkRear == null || !parkRear!!.contentEquals(p)) { parkRear = p; onChange?.invoke("parkRear") }
                set("parkOn", parkOn, u(d, 10) == 1) { parkOn = it }
            }
        }
    }

    /**
     * The second sniffer's motion message: the four messages that tell how the car moves, in one, sent whenever one of
     * them has changed (up to 125 times a second). [1..5] message 290's first five bytes, [6..11] message 174's first
     * six, [12..13] message 0C0's first two, [14..15] message 2DB's bytes 5-6 (80 00 = not seen yet), [16] low four
     * bits message 286's byte 4 (F = not seen yet), bit 4 "reverse engaged" of message 2D0, top three bits a running count.
     * One "motion" is told for the lot, after the single values.
     */
    private fun moved(p: ByteArray) {
        val n = u(p, 16) shr 5
        if (motionCount >= 0 && n != ((motionCount + 1) and 7)) motionMissed++
        motionCount = n; motionSeen++
        bundling = true
        try { can(0x290, p.copyOfRange(1, 6)); can(0x174, p.copyOfRange(6, 12)); can(0x0C0, p.copyOfRange(12, 14)) } finally { bundling = false }
        val turn = s16(p, 14); if (turn != -0x8000) turnRateRaw = turn
        when (u(p, 16) and 0x0F) { 8 -> 'R'; 1 -> 'N'; 2 -> 'D'; 7 -> 'S'; else -> null }?.let { g -> set("selector", selector, g) { selector = it } }
        val engaged = u(p, 16) and 0x10 != 0
        if (engaged || reverseEngaged != null) set("reverseEngaged", reverseEngaged, engaged) { reverseEngaged = it }
        onChange?.invoke("motion")
    }

    /** A raw CAN message inside the sniffer's wrapping: [1..2] number, [3] length, [4..11] bytes, [14..15] clock. */
    private fun sniffed(p: ByteArray) {
        val stamp = (u(p, 14) shl 8) or u(p, 15)
        clockMs = if (lastStamp < 0) 0 else clockMs + ((stamp - lastStamp) and 0xFFFF)
        lastStamp = stamp
        rawSeen++
        if (u(p, 3) and 0x80 != 0) return                    // 29-bit numbers: none known on this car
        val len = u(p, 3) and 0x7F
        val d = p.copyOfRange(4, 4 + minOf(len, 8))
        can((u(p, 1) shl 8) or u(p, 2), d)
    }

    /** One raw CAN message of the car. */
    fun can(id: Int, d: ByteArray) {
        when (id) {
            0x23B -> if (d.size >= 4) climateStatus = d.copyOf()
            0x2D2 -> if (d.size >= 7) {
                set("lights", lights, u(d, 1) and 0x01 != 0) { lights = it }
                set("rearDemist", rearDemist, u(d, 1) and 0x02 != 0) { rearDemist = it }
                set("indicators", indicators, u(d, 1) and 0x90) { indicators = it }
                // (the bits follow each flash: when each side last came on, for the lamps on the car's picture, CarLamps)
                if (u(d, 1) and 0x80 != 0) leftLitAt = CarLamps.steadyMs()
                if (u(d, 1) and 0x10 != 0) rightLitAt = CarLamps.steadyMs()
                set("brake", brake, u(d, 2) and 0x80 != 0) { brake = it }
                set("highBeamAsked", highBeamAsked, u(d, 5) and 0x10 != 0) { highBeamAsked = it }
                set("locked", locked, u(d, 6) and 0x20 == 0) { locked = it }
            }
            0x2D0 -> if (d.size >= 2) {
                set("reverseEngaged", reverseEngaged, u(d, 1) and 0x40 != 0) { reverseEngaged = it }
                set("volts12", volts12, u(d, 0) / 10f) { volts12 = it }
                if (d.size >= 4) set("lampsByAuto", lampsByAuto, u(d, 3) and 0x80 != 0) { lampsByAuto = it }
            }
            0x2E2 -> if (d.size >= 1) set("headlamps", headlamps, u(d, 0) and 0x80 != 0) { headlamps = it }
            0x113 -> if (d.size >= 4) torque = ((u(d, 2) shl 8) or u(d, 3)) - 32768
            // 111 byte 0 bit 5: on while the charging gun is in; it went off for 3 s each time the key was pushed to
            // start with the gun in (the cluster then says to unplug the charger; twice on 20 Dec 2026, matched by
            // their times only). After the gun is pulled it flickers too: only counted while the gun is in.
            0x111 -> if (d.size >= 1) {
                val on = u(d, 0) and 0x20 != 0
                if (gunIn == true && driveBit == true && !on) { startRefusedAt = CarLamps.steadyMs(); onChange?.invoke("startRefused") }
                driveBit = on
            }
            0x248 -> if (d.size >= 6) { drawnRaw = (u(d, 0) shl 4) or (u(d, 1) shr 4); acLoadRaw = (u(d, 4) shl 4) or (u(d, 5) shr 4) }
            0x2CB -> if (d.size >= 5) {
                set("cabinC", cabinC, u(d, 0) / 2f - 40f) { cabinC = it }
                set("evaporatorC", evaporatorC, u(d, 4) / 2f - 40f) { evaporatorC = it }
            }
            0x2D4 -> if (d.size >= 7) set("acSideRaw", acSideRaw, u(d, 6)) { acSideRaw = it }
            0x269 -> if (d.size >= 5) set("gearEngaged", gearEngaged, when (u(d, 4)) { 0x00 -> 'N'; 0x04 -> 'D'; 0x0C -> 'R'; else -> '?' }) { gearEngaged = it }
            0x295 -> if (d.size >= 5) set("standstill", standstill, u(d, 4) and 0x80 != 0) { standstill = it }
            0x3C0 -> if (d.size >= 6) {
                val sec = ((u(d, 1) and 7) shl 3) or (u(d, 2) shr 5); val min = ((u(d, 2) and 0x1F) shl 1) or (u(d, 3) shr 7)
                val hour = (u(d, 3) shr 2) and 0x1F; val day = ((u(d, 3) and 3) shl 3) or (u(d, 4) shr 5); val month = (u(d, 4) shr 1) and 0xF
                carClock = "%02d:%02d:%02d %02d/%02d".format(hour, min, sec, day, month)
            }
            0x2DA -> if (d.size >= 6) verticalMg = s16(d, 4)
            0x2B7 -> if (d.size >= 6) set("rangeKm", rangeKm, (u(d, 4) shl 2) or (u(d, 5) shr 6)) { rangeKm = it }
            0x176 -> if (d.size >= 2) {
                val m = (u(d, 0) shl 8) or u(d, 1)
                if (tripLast >= 0) { val step = (m - tripLast) and 0xFFFF; if (step in 1..1000) tripMetres += step }   // a reset or a jump is not counted
                tripLast = m
            }
            0x244 -> if (d.size >= 6) {
                set("brakePressure", brakePressure, (u(d, 4) shl 8) or u(d, 5)) { brakePressure = it }
                // Bytes 0-1, as recorded on 20 Dec 2026: 40 30 driving, 00 30 ready and not driving, 40 40 taking power
                // back on a drive, 20 50 with the charging gun in (seen pulled and put back; also with the charge stopped
                // at the charger and after its lock was released), 60 00 / 40 00 with the key at ACC and the gun out.
                // So byte 1's upper half is the drive's state: 3 ready, 4 taking power back, 5 the gun in, 0 off.
                // (0.31.0 took byte 1 bit 6 alone for the gun: it then showed on the home's car at every lift of the
                // pedal. The owner doubted that the two were one signal: they are not.)
                set("driveEngaged", driveEngaged, u(d, 0) and 0x40 != 0 && u(d, 1) and 0x20 != 0) { driveEngaged = it }
                set("takingBack", takingBack, u(d, 1) shr 4 == 4) { takingBack = it }
                chargeMode = u(d, 1) shr 4 == 5
                plug()
                set("acRunning", acRunning, u(d, 2) and 0x80 != 0) { acRunning = it }
            }
            0x286 -> if (d.size >= 5) set("selector", selector, when (u(d, 4)) { 8 -> 'R'; 1 -> 'N'; 2 -> 'D'; 7 -> 'S'; else -> '?' }) { selector = it }
            0x2B5 -> if (d.size >= 3) set("handbrake", handbrake, u(d, 2) and 0x08 != 0) { handbrake = it }
            0x103 -> if (d.size >= 4) {
                set("driverBelt", driverBelt, u(d, 3) and 0x03 == 0) { driverBelt = it }
                set("passengerUnbelted", passengerUnbelted, u(d, 3) and 0x04 != 0) { passengerUnbelted = it }
            }
            0x3B2 -> if (d.size >= 2) {
                val a = u(d, 0); val b = u(d, 1)
                val v = (if (a and 0x10 != 0) 0x80 else 0) or (if (a and 0x80 != 0) 0x40 else 0) or
                    (if (b and 0x08 != 0) 0x20 else 0) or (if (b and 0x01 != 0) 0x10 else 0) or (if (b and 0x80 != 0) 0x08 else 0)
                set("doors", doors, v) { doors = it }
                if (d.size >= 5) set("drlOn", drlOn, u(d, 4) and 0x10 != 0) { drlOn = it }
                if (d.size >= 5) set("highBeamLit", highBeamLit, u(d, 4) and 0x02 != 0) { highBeamLit = it }
            }
            0x0C0 -> if (d.size >= 2) {
                val v = u(d, 0) or (u(d, 1) shl 8)
                set("steeringRaw", steeringRaw, if (v >= 0x8000) v - 0x10000 else v) { steeringRaw = it }
            }
            0x174 -> if (d.size >= 6) {
                val w = intArrayOf((u(d, 0) shl 4) or (u(d, 1) shr 4), ((u(d, 1) and 0x0F) shl 8) or u(d, 2),
                    (u(d, 3) shl 4) or (u(d, 4) shr 4), ((u(d, 4) and 0x0F) shl 8) or u(d, 5))
                if (wheels == null || !wheels!!.contentEquals(w)) { wheels = w; onChange?.invoke("wheels") }
            }
            0x290 -> if (d.size >= 5) {
                val all = (u(d, 0).toLong() shl 32) or (u(d, 1).toLong() shl 24) or (u(d, 2).toLong() shl 16) or (u(d, 3).toLong() shl 8) or u(d, 4).toLong()
                val now = IntArray(4) { k -> ((all shr (10 * k)) and 0x3FF).toInt() }      // k = 0 is the last field: front left
                val last = pulsesLast; val sum = wheelPulses ?: LongArray(4)
                var moved = last == null
                if (last != null) for (k in 0 until 4) { val step = (now[k] - last[k]) and 0x3FF; if (step != 0) { sum[k] += step; moved = true } }
                pulsesLast = now; wheelPulses = sum
                if (moved) onChange?.invoke("wheelPulses")
            }
            0x4FA -> if (d.size >= 6) set("odometerKm", odometerKm, (u(d, 3) shl 16) or (u(d, 4) shl 8) or u(d, 5)) { odometerKm = it }
            0x4FC -> if (d.size >= 6) set("outsideC", outsideC, u(d, 5) - 40) { outsideC = it }
            0x243 -> if (d.size >= 6) {
                set("packVolts", packVolts, (((u(d, 4) and 0x3F) shl 8) or u(d, 5)) * 0.05f) { packVolts = it }
                set("batteryC", batteryC, u(d, 1) - 40) { batteryC = it }
                regenRaw = (u(d, 3) shl 2) or (u(d, 4) shr 6)
            }
            0x245 -> if (d.size >= 6) {
                // FF: not valid (seen 3 s after the charging gun was pulled with the key at ACC, 20 Dec 2026: the home
                // screen then showed 100 %); the last real reading stays
                val r = u(d, 5); val told = chargeTold
                if (r != 0xFF) { chargeRaw = r; if (told == null || r - told >= 2 || told - r >= 2) { chargeTold = r; onChange?.invoke("chargeRaw") } }
                set("chargeState", chargeState, u(d, 3)) { chargeState = it }
                // The time left, as the cluster and the car's phone app show it: counts to the charge limit set there,
                // in quarter hours. Near each step it flickers between the two for minutes: the time between the two is
                // shown then (the owner, 20 Dec 2026: "show mid time of the charging when it flickers"), and the
                // car's own figure again once it has stood for a minute.
                val min = ((u(d, 1) and 7) shl 8 or u(d, 2)) / 4
                val left = if (charging && min < 60) (u(d, 1) shr 3) * 60 + min else null
                val last = leftTold; val nowMs = CarLamps.steadyMs()
                val show = when {
                    left == null -> null
                    last == null -> left
                    left != last -> if (Math.abs(left - last) == 15) (left + last) / 2 else left
                    nowMs - leftAt > 60_000 -> left
                    else -> chargeLeftMin
                }
                if (left != last) { leftTold = left; leftAt = nowMs }
                set("chargeLeftMin", chargeLeftMin, show) { chargeLeftMin = it }
            }
            0x246 -> if (d.size >= 8) {
                set("whPerKmA", whPerKmA, u(d, 3)) { whPerKmA = it }
                set("whPerKmB", whPerKmB, u(d, 7)) { whPerKmB = it }
            }
            0x2C8 -> if (d.size >= 2) {
                val cm = intArrayOf(cm(u(d, 0)), cm(u(d, 1)))
                if (parkCm == null || !parkCm!!.contentEquals(cm)) { parkCm = cm; onChange?.invoke("parkCm") }
            }
            0x2C6 -> if (d.size >= 4) set("parkActive", parkActive, u(d, 3) and 0x02 != 0) { parkActive = it }
            0x106 -> if (d.size >= 2) {
                set("ready", ready, u(d, 0) != 0 || u(d, 1) != 0) { ready = it }
                plug()
                if (d.size >= 4) pedal = u(d, 3)
            }
        }
    }

    private inline fun <T> set(name: String, old: T?, new: T, store: (T) -> Unit) {
        if (old != new) { store(new); onChange?.invoke(name) }
    }

    private fun u(d: ByteArray, i: Int) = d[i].toInt() and 0xFF
    private fun cm(v: Int) = if (v in 1..250) v else 0

    companion object {
        /** The car not ready and its battery taking charge for this long: the charging gun is in. */
        var PLUG_MS = 1500L
        /** The cluster's percent for a 245 byte 5 value (see [chargeRaw]). */
        fun chargePercentOf(raw: Int): Float {
            fun curve(x: Double) = 0.0010977 * x * x + 0.578379 * x - 1.815005
            val x = raw.toDouble()
            val p = when {
                x < 45.0 -> curve(45.0) + (x - 45.0) * 0.750         // the straight line's slope through the five
                // above the five, a straight line to the cluster's 97 % at 140 (19 Dec 2026, standing after a drive;
                // the curve's own slope carried on had shown 100 %)
                x > 111.0 -> curve(111.0) + (x - 111.0) * (97.0 - curve(111.0)) / (140.0 - 111.0)
                else -> curve(x)
            }
            return p.toFloat().coerceIn(0f, 100f)
        }
        /**
         * The message numbers read in [can], less the three the motion message carries whole (290, 174, 0C0): what the
         * second sniffer is asked to pass on. 286 and 2D0 stay on it: the motion message has only a part of each.
         */
        val WANTED = intArrayOf(0x2D2, 0x2D0, 0x244, 0x286, 0x2B5, 0x103, 0x3B2, 0x4FA, 0x4FC, 0x243, 0x245, 0x246, 0x106, 0x2C8, 0x2C6,
            // 18 Dec 2026: torque, power drawn and A/C load, temperatures, the A/C-side temperature (2D4), standstill, the car's clock,
            // the accelerometer, the trip metres (each changes 0.1-3 times a second while driving: about 15 a second together)
            0x113, 0x248, 0x2CB, 0x2D4, 0x295, 0x3C0, 0x2DA, 0x176,
            0x2B7,                                            // the range left (18 Dec 2026)
            0x2E2,                                            // the low beam (19 Dec 2026)
            0x269,                                            // the gear really engaged (19 Dec 2026)
            0x23B)                                            // the climate's status, for asking it for a setting (20 Dec 2026)
            // (111, for "a start refused with the gun in", is not on the list: it carries the motor's torque and changes
            // all the time on a drive. That notice needs "Record the line" on, which brings every message.)
    }
    private fun s16(d: ByteArray, i: Int): Int { val v = (u(d, i) shl 8) or u(d, i + 1); return if (v >= 0x8000) v - 0x10000 else v }
}
