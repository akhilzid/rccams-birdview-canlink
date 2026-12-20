package com.rcc.birdview

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import java.io.File

/**
 * The car's signals from the stereo's own car service (com.flyaudio.carservice), which reads the CAN decoder box.
 * The service is open to any app. Its interface is spoken by hand here (the numbers of its calls were read from
 * the stereo's apps): 1 steering listener, 5 raw message listener, 9 speed listener.
 *
 * Raw message type 0x11: byte 4 = park 8, reverse 4, lights 2, ignition 1; bytes 10-11 = steering, signed, big-endian,
 * positive to the right (measured: +623 full right, -634 full left). Type 0x1A: byte 6 = indicators (1 right, 2 left,
 * 4 hazard lights), bytes 10-11 = steering. Type 0x12: byte 6 = doors and boot. Type 0x41: the parking sensors.
 */
class CarSignals(private val ctx: Context) {
    @Volatile var steeringRaw = Double.NaN      // from raw messages, else from the service's own steering value
    @Volatile var steeringAt = 0L
    @Volatile var flags = -1
    @Volatile var indicator = 0                 // 1 right, 2 left, 4 hazard lights (measured on the car, 15 Dec 2026)
    @Volatile var indicatorAt = 0L
    @Volatile var doors = 0                     // one bit each: 0x40 front right, 0x80 front left, 0x10 rear right, 0x20 rear left, 0x08 boot
    // The parking sensors (type 0x41; read from the recorded drives of 16 Dec 2026). Bytes 4-7 are four places
    // across the rear, left to right; this car has the two outer ones and sends 0xFF for the inner two. Each is a
    // step: 6 when something first comes into reach, counting down to 1 as it nears; 0xFF = nothing in reach.
    // Byte 14 = 1 while they measure: from the first reverse on, and the car keeps them on after reverse is left
    // (for 6 to 18 s when it then drove off, for the whole eight minutes it stood parked in N). While they
    // measure, a message comes at every change (0.4 s apart at most) and otherwise only about once a minute: so the
    // last values hold until the next message, and there is no "too old" within a minute.
    // Kept here as four half-bytes, left to right, 0 = nothing: 0x4003 is "left 4, right 3".
    @Volatile var parkRear = 0
    @Volatile var parkOn = false
    @Volatile var parkAt = 0L
    /**
     * The same two sensors' distances in cm (left, right; 0 = nothing in reach), as the car's own message 2C8 says them,
     * through CAN Link (0.8.0 on), with whether the sensors measure (2C6) and when it was last told. Finer than the
     * steps: they come in whole cm, 25 to 120 cm seen (recordings of 17 Dec 2026).
     */
    @Volatile var parkCm: IntArray? = null
    @Volatile var parkCmActive = false
    @Volatile var parkCmAt = 0L
    @Volatile var speed = Int.MIN_VALUE          // from the car service's speed listener: never arrives on this car (see below)
    // The car's speed, from the stereo's GPS (km/h), with the time it was told. The adapter box sends no speed
    // message for this car (the stereo's own decoder expects type 0x32, bytes 8-9, which never comes), and the
    // stereo's own "speed" is the GPS speed too (its car service writes it to persist.vendor.cem.speed as whole
    // km/h). The GPS is kept running by that service anyway. Only the speed is taken: the position is not kept.
    @Volatile var gpsKmh = Float.NaN
    @Volatile var gpsAt = 0L
    /**
     * The speed in km/h: by the car's wheels while CAN Link is heard (the GPS read half the true speed at walking pace and
     * nothing at all on a roll of three metres, 17 Dec 2026), else by the GPS; NaN when neither has spoken for 3 s.
     */
    val kmh: Float get() {
        if (!kmhPretend.isNaN()) return kmhPretend
        val w = wheelKmh
        return if (!w.isNaN()) w else if (gpsAt != 0L && SystemClock.elapsedRealtime() - gpsAt < 3000) gpsKmh else Float.NaN
    }
    /** For trying things without driving: a speed that stands in for the GPS's until set back to NaN (EngineService's PRETEND, --ef kmh). */
    @Volatile var kmhPretend = Float.NaN
    /**
     * While a recording is played, the screen shows the steering, gear, indicators and speed of the moment being
     * played, not the car's of now. The player puts them here; everything that draws reads the `v...` values below.
     * What the app does by itself (opening in reverse, the clock, the ground memory's rest) goes by the real ones.
     */
    class Replay(val steering: Double, val flags: Int, val indicator: Int, val kmh: Float, val park: Int = 0)
    @Volatile var replay: Replay? = null
    val vSteering: Double get() = replay?.steering ?: steeringRaw
    val vFlags: Int get() = replay?.flags ?: flags
    val vIndicator: Int get() = replay?.indicator ?: indicator
    val vKmh: Float get() = replay?.kmh ?: (if (handbrake) 0f else kmh)      // with the handbrake on the car stands, whatever the GPS says indoors
    /**
     * The handbrake, as the stereo's own Car app reads it (message 11, byte 4, bit 8). Never seen set on this car up
     * to 16 Dec 2026 (the flags were only ever 01, 03 and 05): whether the car reports it at all is still to be
     * tried. It is only ever taken as "the car stands" when set; not set says nothing.
     */
    val handbrake: Boolean get() = flags >= 0 && (flags and 8) != 0
    /** The car's lights are on (bit 2; it also pulses when the headlamps are flashed). */
    val lights: Boolean get() = flags >= 0 && (flags and 2) != 0
    /**
     * The lamps one by one, as CAN Link reads them from the car's bus and tells them (its CAR broadcast, at each change
     * and every 5 s, from CAN Link 0.27.0): park lamps, low beam, high beam, daytime lamps, brake. The stereo's own car
     * service knows only one "lights on" for park lamps and headlamps alike, and nothing of the brake. Null until
     * told, and while CAN Link is not heard: the 3D car then lights head and tail lamps together as before.
     */
    class Lamps(val park: Boolean, val head: Boolean, val high: Boolean, val drl: Boolean, val brake: Boolean)
    @Volatile var lampsPretended: Lamps? = null        // for trying the drawing (PRETEND --es lamps park,head,brake)
    @Volatile private var lampsTold: Lamps? = null
    val lamps: Lamps? get() = lampsPretended ?: if (wheelKmh.isNaN()) null else lampsTold
    private val carState = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (!i.hasExtra("headlamps") || !i.hasExtra("lights")) return        // (an older CAN Link, or the bus not read yet)
            lampsTold = Lamps(i.getBooleanExtra("lights", false), i.getBooleanExtra("headlamps", false), i.getBooleanExtra("highBeam", false),
                i.getBooleanExtra("drlOn", false), i.getBooleanExtra("brake", false))
        }
    }
    /**
     * Is the sun up where the car is? Worked out from the GPS reading as it comes in (the sun's height from the
     * place and the time; above -4 degrees counts as day) and kept only as this yes or no: the place itself is not
     * kept or written anywhere. Null until the GPS has given a place. The pictures cannot tell day from night: the
     * cameras' exposure makes a lamp-lit garage as bright as a sunlit one (measured 16 Dec 2026).
     */
    @Volatile var sunUp: Boolean? = null
    val vDoors: Int get() = if (replay != null) 0 else doors
    val vReverse: Boolean get() = vFlags >= 0 && (vFlags and 4) != 0
    /**
     * The parking sensors' readings are wanted on the screen: from the moment reverse is engaged until the car has
     * left reverse and is moving forwards (set by EngineService). The car goes on sending readings for minutes
     * after reverse is out (seen 16 Dec 2026: arcs stayed on the screen), which says nothing once
     * the car drives away from what was behind it.
     */
    @Volatile var parkWanted = false
    /** The parking sensors' steps while they measure and are wanted (see `parkRear`), else 0; nothing with the ignition off or 100 s without a message. */
    val vPark: Int get() = replay?.park ?: (if (parkWanted && parkOn && flags >= 0 && (flags and 1) != 0 && SystemClock.elapsedRealtime() - parkAt < 100_000) parkRear else 0)
    /**
     * The sensors' distances in cm (left, right) while wanted on the screen and CAN Link tells them (within 2 s: it tells
     * at every change and every half second), else null; null while a recording is played (the recordings keep the steps).
     */
    val vParkCm: IntArray? get() {
        if (replay != null || !parkWanted || !parkCmActive) return null
        val cm = parkCm ?: return null
        if (SystemClock.elapsedRealtime() - parkCmAt > 2000 || (cm[0] == 0 && cm[1] == 0)) return null
        return cm
    }

    /** Every raw message as hex text, for whoever wants to keep them (the recorder). Called on a binder thread. */
    @Volatile var onFrame: ((String) -> Unit)? = null
    @Volatile var bound = false
    @Volatile var csv: File? = null             // when set, every value is written here with its time
    val seenTypes = java.util.TreeMap<Int, Int>()
    private var service: IBinder? = null

    /**
     * In reverse. While CAN Link is heard its word is taken: it follows the selector's own message within a tenth of a
     * second. The adapter's own flag (bit 4 of `flags`) is the fallback: the adapter's program misses bus messages and
     * its flag came 3.3 s after the selector on 18 Dec 2026, which kept the rear view up that long.
     */
    val reverse: Boolean get() {
        val heard = linkReverseAt
        if (heard != 0L && SystemClock.elapsedRealtime() - heard < 2500) return linkReverse
        return flags >= 0 && (flags and 4) != 0
    }
    /** CAN Link is saying whether the car is in reverse (see `reverse`). */
    val linkHeard: Boolean get() { val heard = linkReverseAt; return heard != 0L && SystemClock.elapsedRealtime() - heard < 2500 }
    @Volatile private var linkReverse = false
    @Volatile private var linkReverseAt = 0L          // when CAN Link last said whether the car is in reverse (it says so every half second)

    private fun note(kind: String, value: String) {
        val f = csv ?: return
        try { f.appendText("${System.currentTimeMillis()},$kind,$value\n") } catch (_: Exception) {}
    }

    private val carData = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != 1) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(D_CAR)
            val f = data.createCharArray()
            reply?.writeNoException()
            if (f != null) frame(f)
            return true
        }
    }
    private val esp = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != 1) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(D_ESP)
            val v = data.readFloat()
            reply?.writeNoException()
            // the service gives -raw/540
            steeringRaw = (-v * 540.0)
            steeringAt = SystemClock.elapsedRealtime()
            note("esp", v.toString())
            return true
        }
    }
    private val speedCb = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != 1) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(D_SPEED)
            speed = data.readInt()
            reply?.writeNoException()
            note("speed", speed.toString())
            return true
        }
    }

    private fun frame(f: CharArray) {
        if (f.size < 5 || f[0].code != 0x5A || f[1].code != 0xA5) return
        val type = f[3].code and 0xFF
        synchronized(seenTypes) { seenTypes[type] = (seenTypes[type] ?: 0) + 1 }
        val keep = onFrame
        if (csv != null || keep != null) {
            val hex = f.joinToString("") { "%02x".format(it.code and 0xFF) }
            if (csv != null) note("frame", hex)
            try { keep?.invoke(hex) } catch (_: Exception) {}
        }
        // Type 0x1A: byte 6 = the indicators, steady while they are on, about a second after the first flash;
        // bytes 10-11 the steering again.
        if (type == 0x1A && f.size >= 13) {
            indicator = f[6].code and 0xFF
            indicatorAt = SystemClock.elapsedRealtime()
            val v = ((f[10].code and 0xFF) shl 8) or (f[11].code and 0xFF)
            steeringRaw = (if (v >= 0x8000) v - 0x10000 else v).toDouble()
            steeringAt = indicatorAt
        }
        // Type 0x12: byte 6 = the doors and the boot, at once on a change and held while open.
        if (type == 0x12 && f.size >= 8) doors = f[6].code and 0xFF
        if (type == 0x41 && f.size >= 15) {
            parkRear = parkPacked(f[4].code, f[5].code, f[6].code, f[7].code)
            parkOn = (f[14].code and 0xFF) == 1
            parkAt = SystemClock.elapsedRealtime()
        }
        if (type == 0x11 && f.size >= 13) {
            flags = f[4].code and 0xFF
            val v = ((f[10].code and 0xFF) shl 8) or (f[11].code and 0xFF)
            steeringRaw = (if (v >= 0x8000) v - 0x10000 else v).toDouble()
            steeringAt = SystemClock.elapsedRealtime()
        }
    }

    /**
     * Hands a whole message (5A A5 length type data checksum) to the car service to send to the adapter box, the way
     * the stereo's own Car app does (its interface's `sendDataToRemote`). For trying things only, on the owner's word:
     * what is sent goes on to the car. Returns what happened, for the log.
     */
    fun send(frame: ByteArray): String {
        val s = service ?: return "the car service is not connected"
        if (frame.size < 5 || (frame[0].toInt() and 0xFF) != 0x5A || (frame[1].toInt() and 0xFF) != 0xA5) return "not a message for the adapter"
        var sum = 0
        for (i in 2 until frame.size - 1) sum += frame[i].toInt() and 0xFF
        if (((sum - 1) and 0xFF) != (frame[frame.size - 1].toInt() and 0xFF)) return "the checksum does not fit: not sent"
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(D_SERVICE)
            data.writeCharArray(CharArray(frame.size) { (frame[it].toInt() and 0xFF).toChar() })
            s.transact(7, data, reply, 0)
            reply.readException()
            "handed to the car service"
        } catch (e: Exception) { "not sent: ${e.javaClass.simpleName} ${e.message}" } finally { data.recycle(); reply.recycle() }
    }

    private fun call(code: Int, desc: String, cb: IBinder) {
        val s = service ?: return
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(D_SERVICE)
            data.writeStrongBinder(cb)
            s.transact(code, data, reply, 0)
            reply.readException()
        } catch (e: Exception) {
            L.e("car service call $code ($desc)", e)
        } finally { data.recycle(); reply.recycle() }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, b: IBinder) {
            service = b; bound = true
            L.i("car service connected: ${b.interfaceDescriptor}")
            carData.attachInterface(null, D_CAR); esp.attachInterface(null, D_ESP); speedCb.attachInterface(null, D_SPEED)
            call(1, "steering", esp)
            call(5, "raw messages", carData)
            call(9, "speed", speedCb)
        }
        override fun onServiceDisconnected(name: ComponentName) { bound = false; service = null; L.i("car service gone") }
    }

    /**
     * CAN Link (com.rcc.canlink), the app that reads the adapter's line itself in place of the stereo's car service,
     * hands on each of the adapter's own messages as a broadcast; they are taken exactly like the car service's.
     * On the stereo only a system app may send them.
     */
    private var linkSaid = false
    private val link = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val hex = i.getStringExtra("hex") ?: return
            if (hex.length < 10 || hex.length % 2 != 0) return
            try {
                frame(CharArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toChar() })
                if (!linkSaid) { linkSaid = true; L.i("car signals: coming from CAN Link") }
            } catch (_: Exception) {}
        }
    }

    /**
     * The car's movement by its wheels and steering wheel (see WheelOdo), fed by CAN Link's MOTION broadcasts; made
     * by the engine once the car's measurements are known. The ground memory goes by it while CAN Link is heard.
     */
    @Volatile var odo: WheelOdo? = null
    /** As last told by CAN Link, for the recording: turns a minute of the four wheels (front left, front right, rear left, rear right), steering in tenths of a degree (left positive), selector in R. */
    @Volatile var wheelRpm: IntArray? = null
    @Volatile var steeringTenths = Int.MIN_VALUE
    @Volatile var selectorReverse = false
    /** The selector's letter (R, N, D, S) as CAN Link last told it, '?' while CAN Link is not heard. It can be seconds late. */
    @Volatile private var selectorTold = '?'
    val selector: Char get() = if (wheelKmh.isNaN()) '?' else selectorTold
    private var motionThread: android.os.HandlerThread? = null
    private var pulsesSeenAt = 0L; private var pulsesSaid = false; private var turnSaid = false
    private var wheelsSeenAt = 0L; private var steeringSeenAt = 0L; private var gearSeenAt = 0L; private var motionSaid = false
    private val motion = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            // "in reverse" is wanted wherever this class is used, also where nothing follows the wheels (the reverse watcher)
            if (i.hasExtra("reverse") && i.getLongExtra("at", 0L) != 0L) {
                val r = i.getBooleanExtra("reverse", false)
                if (linkReverseAt == 0L) L.i("reverse gear: taken from CAN Link while it is heard (now: ${if (r) "in reverse" else "not in reverse"})")
                linkReverse = r; linkReverseAt = SystemClock.elapsedRealtime()
            }
            i.getIntArrayExtra("parkCm")?.let { cm ->
                if (cm.size >= 2) {
                    if (parkCmAt == 0L) L.i("parking sensors: distances in cm coming from CAN Link")
                    parkCm = cm; parkCmActive = i.getBooleanExtra("parkActive", false); parkCmAt = SystemClock.elapsedRealtime()
                }
            }
            val o = odo ?: return
            val at = i.getLongExtra("at", 0L)
            if (at == 0L) return
            try {
                // how far the values are behind the pictures depends on the adapter's added program; CAN Link (0.7.0 on) says it
                if (i.hasExtra("lagMs")) {
                    val lag = i.getIntExtra("lagMs", WheelOdo.LAG_MS.toInt()).coerceIn(0, 1000).toDouble()
                    if (lag != o.lagMs) { o.lagMs = lag; L.i("wheel values are now taken as %.0f ms behind the pictures, as CAN Link says".format(lag)) }
                }
                val w = i.getIntArrayExtra("wheels"); val wa = i.getLongExtra("wheelsAt", 0L)
                if (w != null && w.size >= 4 && wa != wheelsSeenAt) { wheelsSeenAt = wa; o.wheels(if (wa != 0L) wa else at, w[2], w[3]); wheelRpm = w }
                // the rear wheels' pulse counters (front left, front right, rear left, rear right), when they changed
                val pl = i.getLongArrayExtra("pulses"); val pa = i.getLongExtra("pulsesAt", 0L)
                if (pl != null && pl.size >= 4) o.pulsesHeard(at)
                if (pl != null && pl.size >= 4 && pa != 0L && pa != pulsesSeenAt) {
                    pulsesSeenAt = pa; o.pulses(pa, pl[2], pl[3])
                    if (!pulsesSaid) { pulsesSaid = true; L.i("car's movement: distance from the wheels' pulse counters") }
                }
                val sa = i.getLongExtra("steeringAt", 0L)
                if (i.hasExtra("steering") && sa != steeringSeenAt) { steeringSeenAt = sa; steeringTenths = i.getIntExtra("steering", 0); o.steering(if (sa != 0L) sa else at, steeringTenths) }
                i.getStringExtra("selector")?.firstOrNull()?.let { selectorTold = it }
                // the turning sensor: with the steering wheel it shows which way the car rolls (see WheelOdo)
                if (i.hasExtra("turnRate")) {
                    o.turnRate(at, i.getIntExtra("turnRate", 0))
                    if (!turnSaid) { turnSaid = true; L.i("car's movement: the turning sensor is heard (with the steering wheel it shows which way the car rolls)") }
                }
                val ga = i.getLongExtra("gearAt", 0L)
                if (i.hasExtra("reverse") && (ga != gearSeenAt || !motionSaid)) { gearSeenAt = ga; selectorReverse = i.getBooleanExtra("reverse", false); o.reverse(if (ga != 0L) ga else at, selectorReverse) }
                // only once the wheels and the steering are both known is CAN Link taken as heard
                if (wheelRpm != null && steeringTenths != Int.MIN_VALUE) {
                    o.alive(at)
                    if (!motionSaid) { motionSaid = true; L.i("car's movement: wheels and steering coming from CAN Link") }
                }
            } catch (e: Exception) { L.e("movement from CAN Link", e) }
        }
    }
    /** The car's speed by its rear wheels (km/h), or NaN while CAN Link is not heard. */
    val wheelKmh: Float get() = odo?.let { if (it.fresh(SystemClock.elapsedRealtime())) it.kmh else Float.NaN } ?: Float.NaN

    fun start() {
        try {
            val system = android.os.Process.myUid() == android.os.Process.SYSTEM_UID
            ctx.registerReceiver(link, android.content.IntentFilter("com.rcc.canlink.OWN"), if (system) "android.permission.WRITE_SECURE_SETTINGS" else null, null)
            ctx.registerReceiver(carState, android.content.IntentFilter("com.rcc.canlink.CAR"), if (system) "android.permission.WRITE_SECURE_SETTINGS" else null, null)
            // on a thread of its own: taken on the app's main thread, the values waited whenever that was busy (opening
            // the screen held them up for over 1.5 s on the stereo, 17 Dec 2026, and CAN Link counted as silent)
            val t = android.os.HandlerThread("movement in").apply { start() }
            motionThread = t
            ctx.registerReceiver(motion, android.content.IntentFilter("com.rcc.canlink.MOTION"), if (system) "android.permission.WRITE_SECURE_SETTINGS" else null, android.os.Handler(t.looper))
        } catch (e: Exception) { L.e("CAN Link listener", e) }
        val i = Intent("flyaudio.intent.action.CAR_DATA_SERVICE").setPackage("com.flyaudio.carservice")
        val ok = try { ctx.bindService(i, conn, Context.BIND_AUTO_CREATE) } catch (e: Exception) { L.e("car service bind", e); false }
        if (!ok) L.i("car service not found (not on the stereo?)")
        try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager
            lm.requestLocationUpdates(android.location.LocationManager.GPS_PROVIDER, 1000L, 0f, gps, android.os.Looper.getMainLooper())
            L.i("speed: asked from the GPS")
        } catch (e: Throwable) { L.i("speed: the GPS cannot be asked (${e.message})") }
    }

    private val gps = object : android.location.LocationListener {
        override fun onLocationChanged(l: android.location.Location) {
            try { sunUp = sunHeight(l.latitude, l.longitude, if (l.time > 0) l.time else System.currentTimeMillis()) > -4.0 } catch (_: Throwable) {}
            // a reading with no speed in it, or a position wrong by more than 30 m (indoors), says nothing
            if (!l.hasSpeed() || (l.hasAccuracy() && l.accuracy > 30f)) return
            gpsKmh = l.speed * 3.6f
            gpsAt = SystemClock.elapsedRealtime()
            note("gps_kmh", "%.1f".format(gpsKmh))
        }
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun stop() {
        if (service != null) { call(2, "steering off", esp); call(6, "raw messages off", carData); call(10, "speed off", speedCb) }
        try { ctx.unbindService(conn) } catch (_: Exception) {}
        try { ctx.unregisterReceiver(link) } catch (_: Exception) {}
        try { ctx.unregisterReceiver(carState) } catch (_: Exception) {}
        try { ctx.unregisterReceiver(motion) } catch (_: Exception) {}
        try { motionThread?.quitSafely() } catch (_: Exception) {}
        motionThread = null
        try { (ctx.getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager).removeUpdates(gps) } catch (_: Throwable) {}
        bound = false; service = null
    }

    companion object {
        /** The sun's height above the horizon in degrees, at a place and a time (the usual short formulas; good to a fraction of a degree). */
        fun sunHeight(lat: Double, lon: Double, timeMs: Long): Double {
            val c = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply { timeInMillis = timeMs }
            val hours = c.get(java.util.Calendar.HOUR_OF_DAY) + c.get(java.util.Calendar.MINUTE) / 60.0 + c.get(java.util.Calendar.SECOND) / 3600.0
            val g = 2 * Math.PI / 365.0 * (c.get(java.util.Calendar.DAY_OF_YEAR) - 1 + (hours - 12) / 24)
            val eq = 229.18 * (0.000075 + 0.001868 * Math.cos(g) - 0.032077 * Math.sin(g) - 0.014615 * Math.cos(2 * g) - 0.040849 * Math.sin(2 * g))
            val decl = 0.006918 - 0.399912 * Math.cos(g) + 0.070257 * Math.sin(g) - 0.006758 * Math.cos(2 * g) + 0.000907 * Math.sin(2 * g) - 0.002697 * Math.cos(3 * g) + 0.00148 * Math.sin(3 * g)
            val sunTime = hours * 60 + eq + 4 * lon                      // minutes, by the sun
            val hourAngle = Math.toRadians(sunTime / 4 - 180)
            val la = Math.toRadians(lat)
            return Math.toDegrees(Math.asin((Math.sin(la) * Math.sin(decl) + Math.cos(la) * Math.cos(decl) * Math.cos(hourAngle)).coerceIn(-1.0, 1.0)))
        }
        /** Four sensor bytes of the car's message as four half-bytes, left to right; anything but a step 1..6 is "nothing". */
        fun parkPacked(a: Int, b: Int, c: Int, d: Int): Int {
            var out = 0
            for (v in intArrayOf(a, b, c, d)) out = (out shl 4) or (if ((v and 0xFF) in 1..6) v and 0xFF else 0)
            return out
        }
        /** The step of place 0..3 (left to right), 0 = nothing. */
        fun parkStep(packed: Int, place: Int) = (packed shr ((3 - place) * 4)) and 15
        /** "L4 R3", for the status line. */
        fun parkText(packed: Int): String {
            val names = arrayOf("L", "l", "r", "R")
            return (0..3).filter { parkStep(packed, it) != 0 }.joinToString(" ") { names[it] + parkStep(packed, it) }
        }
        const val D_SERVICE = "com.flyaudio.carserviceinterface.ICarServiceInterface"
        const val D_CAR = "com.flyaudio.carserviceinterface.ICarDataCallback"
        const val D_ESP = "com.flyaudio.carserviceinterface.IEspDataCallback"
        const val D_SPEED = "com.flyaudio.carserviceinterface.ISpeedDataCallback"
    }
}
