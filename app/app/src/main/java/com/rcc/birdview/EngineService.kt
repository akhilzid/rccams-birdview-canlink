package com.rcc.birdview

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import java.io.File

/**
 * Keeps the engine (Engine.kt) and decides, ten times a second, what it should be doing:
 *  - cameras open while our screen shows, while reversing (and a few seconds after), or all the time ("always on");
 *  - reverse engaged: our screen is opened; if it is then left (home pressed, another app opened) while still
 *    reversing, the rear view carries on in a small floating window, which a tap turns back into the full screen;
 *  - an indicator on while our screen is not showing and the cameras are open anyway: that side in the floating window;
 *  - doors and boot: a camera on an open front door is taken out of the pictures;
 *  - always on: recording runs while the ignition is on, and the movement measuring and ground memory run without
 *    any screen, so the fill under the car is there the moment a view opens.
 *
 * "Always on" is the final stage the owner described (15 Dec 2026): this app has the cameras in place of the stock
 * 360 app, which stays switched off for as long as the setting is on.
 */
class EngineService : Service() {
    companion object {
        /** The cameras are left alone this long after the stereo's word on the ignition has come back on (see accOff). */
        const val ACC_SETTLE_MS = 4000L
        @Volatile var visible = false              // a screen of ours is showing (the main one, or the settings)
        @Volatile var mainVisible = false          // the main screen itself
        private val screens = java.util.concurrent.atomic.AtomicInteger()
        /** Each screen of ours says when it comes and goes (one may come before the other has gone). */
        fun screen(shown: Boolean) {
            val n = if (shown) screens.incrementAndGet() else screens.decrementAndGet()
            if (n < 0) screens.set(0)
            visible = n > 0
        }
        @Volatile var reverse = false              // reversing, by the stereo's notice or the car's flag
        @Volatile var noticed = false              // the stereo's reverse notice is on
        @Volatile var recordOverride: Boolean? = null   // a start option of the screen, for trying things
        /**
         * The stereo's processor, as its own sensor reads it (degrees C; NaN if it cannot be read), and whether the bird
         * view stands down for the heat: the cameras and the recording off, the screen closed, until it has cooled by
         * ten degrees. Never in reverse (the owner's idea, 17 Dec 2026). The stereo holds its own processor back from
         * 55 degrees on and resets itself at 125; it read 66 on a mild evening with the bird view nearly idle.
         */
        @Volatile var cpuC = Float.NaN
        @Volatile var hot = false
        @Volatile var standDown = false
        const val HEAT_LIMIT_DEFAULT = 85
        /** For trying the heat guard without heat: a temperature in place of the sensor's until set back to NaN (PRETEND, --ef heat 90; --ef heat -1 gives the sensor back). */
        @Volatile var heatPretend = Float.NaN
        const val MINI_LINGER_MS = 3000L           // the floating rear view stays this long after reverse is left

        private fun flag(ctx: Context, name: String) = File(ctx.filesDir, name)
        /** "Always on": files, not preferences, because the guard's process reads them too. */
        fun always(ctx: Context) = try { flag(ctx, "always_on").readText().trim() == "1" } catch (_: Exception) { false }
        fun setAlways(ctx: Context, on: Boolean) { try { flag(ctx, "always_on").writeText(if (on) "1" else "0") } catch (_: Exception) {} }
        /** Show a side in the floating window when an indicator is on and the cameras are open anyway (on unless switched off). */
        fun floatSides(ctx: Context) = try { Engine.prefs.getBoolean("sides", true) } catch (_: Throwable) { true }
    }

    private val ui = Handler(Looper.getMainLooper())
    private var lastRev = false
    private var lastRevAt = 0L
    private var invisibleSince = 0L
    private var suspended = false
    private var accHeld = false                    // the cameras are left alone for the stereo's word that the ignition is off
    private var heatFile: java.io.File? = null; private var heatLooked = false
    private var foregroundHot = false
    private var heatTicks = 0; private var hotReads = 0; private var coolReads = 0; private var heatSaid = 0L

    /** The processor's temperature from the stereo's own sensor ("mtktscpu" among /sys/class/thermal), every five seconds. */
    private fun heat() {
        if (++heatTicks % 50 != 1) return
        if (!heatLooked) {
            heatLooked = true
            try {
                val zones = java.io.File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") } ?: emptyArray()
                heatFile = zones.firstOrNull { try { java.io.File(it, "type").readText().trim() == "mtktscpu" } catch (_: Exception) { false } }?.let { java.io.File(it, "temp") }
                L.i(if (heatFile != null) "heat: the processor's sensor is ${heatFile!!.parentFile?.name}" else "heat: no processor sensor found, the heat guard is off")
            } catch (e: Throwable) { L.e("heat sensor", e) }
        }
        val f = heatFile
        if (f == null && heatPretend.isNaN()) return
        val c = if (!heatPretend.isNaN()) heatPretend else try { f!!.readText().trim().toInt() / 1000f } catch (_: Exception) { Float.NaN }
        cpuC = c
        val limit = Engine.prefs.getInt("heat_limit", HEAT_LIMIT_DEFAULT)
        if (limit <= 0 || c.isNaN()) { if (hot) { hot = false; L.i("heat guard off") }; hotReads = 0; coolReads = 0; return }
        // three readings in a row (fifteen seconds) either way: one hot reading is not a hot stereo
        hotReads = if (c >= limit) hotReads + 1 else 0
        coolReads = if (c <= limit - 10) coolReads + 1 else 0
        if (!hot && hotReads >= 3) { hot = true; L.i("heat: the processor is at %.0f °C (limit $limit): the bird view rests, except in reverse, until it is at ${limit - 10}".format(c)) }
        else if (hot && coolReads >= 3) { hot = false; L.i("heat: cooled to %.0f °C: the bird view is back at work".format(c)) }
    }
    private var ignitionOff = false                // by the stereo's own notice
    // The stereo's own word on the ignition, its property fly.sys.acc_state ("on" with the ignition on; taken as off
    // only when it says "off"; not there on other units). With it off the cameras are not opened: the stereo ends
    // this app at ignition-off and starts it again seconds before it goes to sleep, without its going-to-sleep
    // notice, and the new start opened the camera and left it running through the sleep (20 Dec 2026, see
    // Engine.stallCheck). Looked up once a second; every change goes to the log.
    private var accWord: String? = null; private var accAt = 0L; private var accOnAt = 0L
    private fun accOff(now: Long): Boolean {
        if (accWord == null || now - accAt >= 1000) {
            accAt = now
            val v = try { Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "fly.sys.acc_state") as? String ?: "" } catch (_: Throwable) { "" }
            if (v != accWord) {
                if (accWord != null || v.isNotEmpty()) L.i("the stereo's word on the ignition (fly.sys.acc_state): \"$v\"" + (if (accWord.isNullOrEmpty()) "" else ", was \"$accWord\""))
                if (accWord == "off" && v != "off") accOnAt = now
                accWord = v
            }
        }
        // Back on after off: not taken at once. At the wake of 20 Dec 2026 the word went on, off after a second and
        // on again five seconds later, and three seconds after that the stereo started this app anew, as it does at
        // every wake: the camera was opened three times in 17 s. Held for ACC_SETTLE_MS, this start opens nothing
        // more and the new one opens them once.
        return accWord == "off" || (accOnAt != 0L && now - accOnAt < ACC_SETTLE_MS)
    }
    private var lastIgnition = true
    private var lastDoors = -1
    private var quiet = 0
    private var foreground = false
    private var lastSide: String? = null; private var sideUntil = 0L
    private var lastGpsAt = 0L; private var fastReadings = 0
    private var lightsNow = false; private var lightsSince = 0L
    private val noTyre = floatArrayOf(0f, 0f); private val tyreLeft = floatArrayOf(1f, 0f); private val tyreRight = floatArrayOf(0f, 1f)
    private var miniRoot: View? = null
    private var warnView: android.widget.TextView? = null
    private var movingTicks = 0; private var calmTicks = 0; private var forwardTicks = 0
    private var miniOverlay: OverlayView? = null

    private val notices = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { noticed = i.action != "android.backcar.action.FINISH" }
    }
    /**
     * The car's own clock in the afternoon. The stereo's Car app sends the time to the adapter box at the start of
     * every minute (message CB: 00, hour, minute, 00, 00, 1 for a 24-hour clock). With the stereo on a 12-hour
     * clock it takes 12 off an afternoon hour and has nothing to say "PM" with, so the car showed AM all day (the
     * user, 16 Dec 2026). Tried on the car the same day: sent the hour as 15 with the 12-hour mark, the car showed
     * 3:30 PM, so the adapter wants the whole hour and works out PM itself. Here the right message is sent just
     * after the stereo's wrong one (the stereo's goes out within 20 ms of the minute; ours 0.4 s and again 1.5 s
     * after it), only on a 12-hour clock and only from 13:00 on: before that the stereo's own is right.
     * Switched off by a file "clock_fix" holding 0 in the app's files folder.
     */
    private val clockTick = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { ui.postDelayed({ sendClock() }, 400); ui.postDelayed({ sendClock() }, 1500) }
    }
    private var clockSaid = ""
    private fun sendClock() {
        try {
            if (android.text.format.DateFormat.is24HourFormat(this)) return
            if (try { File(filesDir, "clock_fix").readText().trim() == "0" } catch (_: Exception) { false }) return
            val cal = java.util.Calendar.getInstance()
            val h = cal.get(java.util.Calendar.HOUR_OF_DAY); val m = cal.get(java.util.Calendar.MINUTE)
            if (h <= 12) return
            val f = ByteArray(15)
            f[0] = 0x5A; f[1] = 0xA5.toByte(); f[2] = 0x0A; f[3] = 0xCB.toByte(); f[5] = h.toByte(); f[6] = m.toByte()
            var sum = 0
            for (k in 2 until 14) sum += f[k].toInt() and 0xFF
            f[14] = ((sum - 1) and 0xFF).toByte()
            val r = Engine.signals.send(f)
            // one line when it starts working or stops, not one a minute
            if (r != clockSaid) { clockSaid = r; L.i("car's clock: the afternoon hour sent after the stereo's own message (%d:%02d): %s".format(h, m, r)) }
        } catch (e: Throwable) { L.e("car's clock", e) }
    }

    /** For trying things: `am broadcast -a com.rcc.birdview.SEND --es hex 5aa5...` sends one message to the adapter box. */
    private val sendToCar = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val hex = i.getStringExtra("hex")?.trim()?.lowercase() ?: return
            val bytes = try { ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() } } catch (_: Exception) { L.i("to the adapter: not hex: $hex"); return }
            L.i("to the adapter: $hex: " + Engine.signals.send(bytes))
        }
    }
    private val power = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                "autochips.intent.action.QB_POWEROFF", Intent.ACTION_SHUTDOWN -> {
                    L.i("${i.action}: the stereo is going down")
                    suspended = true
                    Engine.stop("the stereo is going to sleep", giveBack = !always(this@EngineService))
                }
                "autochips.intent.action.QB_POWERON" -> { L.i("${i.action}: the stereo is awake"); suspended = false; ignitionOff = false }
                "flyaudio.intent.action.ACC_OFF" -> ignitionOff = true
                "flyaudio.intent.action.ACC_ON" -> ignitionOff = false
            }
        }
    }
    // For trying things without the car: am broadcast -a com.rcc.birdview.PRETEND -p <package> --ei indicator 1 | --es doors 40 | --ei reverse 1 | --ei ignition 0 | --es park 4003 | --ei wire 1
    private val pretend = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.hasExtra("indicator")) Engine.signals.indicator = i.getIntExtra("indicator", 0)
            i.getStringExtra("doors")?.let { Engine.signals.doors = it.toIntOrNull(16) ?: 0 }
            if (i.hasExtra("reverse")) noticed = i.getIntExtra("reverse", 0) != 0
            if (i.hasExtra("steering")) Engine.signals.steeringRaw = i.getIntExtra("steering", 0).toDouble()
            // --es park 4003: the parking sensors say "left 4, right 3" until told otherwise (0: nothing)
            i.getStringExtra("park")?.let { val v = it.toIntOrNull(16) ?: 0; Engine.signals.parkRear = v; Engine.signals.parkOn = v != 0; Engine.signals.parkAt = Long.MAX_VALUE / 2
                if (Engine.signals.flags < 0) Engine.signals.flags = 1 }
            if (i.hasExtra("ignition")) ignitionOff = i.getIntExtra("ignition", 1) == 0
            // the 3D car's lamps as if CAN Link had told them: --es lamps park,head,high,drl,brake (--es lamps off: as told again)
            i.getStringExtra("lamps")?.let { w -> val p = w.split(',').map { it.trim() }
                Engine.signals.lampsPretended = if ("off" in p) null else CarSignals.Lamps("park" in p || "head" in p, "head" in p, "high" in p, "drl" in p, "brake" in p) }
            // the fold motors' wires: 1 = left input on (folding), 2 = right input on (unfolding), 0 = both off
            if (i.hasExtra("wire")) { val v = i.getIntExtra("wire", 0); Engine.renderer.wires?.let { w -> android.os.Handler(android.os.Looper.getMainLooper()).post { w.changed(v and 1 != 0, v and 2 != 0) } } }
            // how near the car the ground memory paints (mm), for trying it on the car: --ei reach 600; 0 = back to the default
            if (i.hasExtra("reach")) Engine.renderer.fill?.let { f -> val r = i.getIntExtra("reach", 0); f.reachMm = if (r > 0) r.toFloat() else GroundFill.PAINT_REACH_MM; L.i("ground memory: paints ground up to %.0f mm from the car from now".format(f.reachMm)) }
            // how far from the edge of the cameras' view nothing is painted (mm): --ei edge 90; 0 = back to the default
            if (i.hasExtra("edge")) Engine.renderer.fill?.let { f -> val e = i.getIntExtra("edge", 0); f.edgeMm = if (e > 0) e.toFloat() else GroundFill.EDGE_MM; L.i("ground memory: paints nothing within %.0f mm of the edge of the cameras' view from now".format(f.edgeMm)) }
            // the picture's moment by the camera's own time (1, the default) or by when it is worked on (0, as before 0.41.2)
            if (i.hasExtra("camtime")) Engine.renderer.fill?.let { f -> f.useCameraTime = i.getIntExtra("camtime", 1) != 0; L.i(if (f.useCameraTime) "ground memory: a picture's moment is the camera's own time from now" else "ground memory: a picture's moment is when it is worked on, from now (as before 0.41.2)") }
            // painting at the settled place (1, the default) or at once at the place carried on (0, as before 0.41.0): --ei settled 0
            if (i.hasExtra("settled")) Engine.renderer.fill?.let { f -> f.bySettled = i.getIntExtra("settled", 1) != 0; L.i(if (f.bySettled) "ground memory: paints each picture at its settled place from now" else "ground memory: paints each picture at once, at the place carried on to now (as before 0.41.0)") }
            // how much later than the other values the pulse counters' speed is read (ms): --ei pulselate 90; -1 = back to the default
            if (i.hasExtra("pulselate")) Engine.signals.odo?.let { o -> val v = i.getIntExtra("pulselate", -1); o.pulseLateMs = if (v < 0) WheelOdo.PULSE_LATE_MS else v.coerceAtMost(500).toDouble(); L.i("wheels: the pulse counters are taken as %.0f ms later than the other values from now (%.0f ms behind the pictures in all)".format(o.pulseLateMs, o.lagMs + o.pulseLateMs)) }
            // the wheels' speed carried on evened over this many ms (0 = the last gap's alone): --ei smooth 0
            if (i.hasExtra("smooth")) Engine.signals.odo?.let { o -> o.smoothMs = i.getIntExtra("smooth", WheelOdo.SMOOTH_MS.toInt()).coerceIn(0, 1000).toDouble(); L.i("wheels: the speed carried on is evened over %.0f ms from now".format(o.smoothMs)) }
            if (i.hasExtra("heat")) heatPretend = i.getFloatExtra("heat", Float.NaN).let { if (it < 0f) Float.NaN else it }
            if (i.hasExtra("kmh")) Engine.signals.kmhPretend = i.getFloatExtra("kmh", Float.NaN).let { if (it < 0f) Float.NaN else it }      // a speed in place of the GPS's (--ef kmh 12; --ef kmh -1 gives the GPS back)
            if (i.hasExtra("flags")) Engine.signals.flags = i.getIntExtra("flags", 1)          // the car's flag byte: 1 ignition, 2 lights, 4 reverse, 8 handbrake
            L.i("pretending: ${i.extras?.keySet()?.joinToString { k -> "$k=${i.extras?.get(k)}" }}")
        }
    }

    override fun onCreate() {
        super.onCreate()
        Engine.init(this)
        registerReceiver(notices, Reverse.filter)
        registerReceiver(power, IntentFilter().apply {
            addAction("autochips.intent.action.QB_POWEROFF"); addAction("autochips.intent.action.QB_POWERON"); addAction(Intent.ACTION_SHUTDOWN)
            addAction("flyaudio.intent.action.ACC_OFF"); addAction("flyaudio.intent.action.ACC_ON")
        })
        // (as part of the system only from senders that may change system settings, adb's shell among them: an ordinary
        // app on the stereo must not be able to pretend reverse, doors, steering or the ignition)
        registerReceiver(pretend, IntentFilter("com.rcc.birdview.PRETEND"),
            if (android.os.Process.myUid() == android.os.Process.SYSTEM_UID) "android.permission.WRITE_SECURE_SETTINGS" else null, null)
        registerReceiver(clockTick, IntentFilter().apply { addAction(Intent.ACTION_TIME_TICK); addAction(Intent.ACTION_TIME_CHANGED); addAction(Intent.ACTION_TIMEZONE_CHANGED) })
        ui.postDelayed({ sendClock() }, 5000)
        // only for a sender that may change the system's own settings (the debugging shell may; ordinary apps may not)
        registerReceiver(sendToCar, IntentFilter("com.rcc.birdview.SEND"), "android.permission.WRITE_SECURE_SETTINGS", null)
        L.i("engine service up (always on: ${if (always(this)) "yes" else "no"})")
        ui.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra("reverse", false) == true) noticed = true      // the watcher saw reverse before this process was up
        return START_STICKY
    }

    private val tick = object : Runnable {
        override fun run() {
            try { decide() } catch (e: Throwable) { L.e("engine service", e) }
            ui.postDelayed(this, 100)
        }
    }

    /**
     * The mirrors' state for CAN Link (its "Mirrors folded" warning when the car is driven off with them in; the owner,
     * 19 Dec 2026), as a broadcast at every change and every 5 s. Told only while it is known for sure: the cameras'
     * pictures are being drawn, the mirrors setting is on automatic (a fixed choice is what is drawn, not what they
     * are), and a wire has spoken since the app started or the picture has said it clearly (BirdRenderer.foldSure).
     * What the wires said before the app started is not passed on: the first try on the car (19 Dec 2026) told
     * "folded" from a fold at parking, 3 s before the picture put it right.
     */
    private var mirrorsTold: Boolean? = null; private var mirrorsToldAt = 0L
    private var mirrorFrames = -1L; private var mirrorFramesAt = 0L
    private fun tellMirrors(now: Long) {
        val r = Engine.renderer
        if (r.frames != mirrorFrames) { mirrorFrames = r.frames; mirrorFramesAt = now }
        val drawing = now - mirrorFramesAt < 2000
        if (!drawing || Engine.pack?.hasFold != true || r.foldMode != 0 || !r.foldSure) { mirrorsTold = null; return }
        val folded = r.folded
        if (folded == mirrorsTold && now - mirrorsToldAt < 5000) return
        mirrorsTold = folded; mirrorsToldAt = now
        val wire = r.wires?.said ?: 0
        try { sendBroadcast(Intent("com.rcc.birdview.MIRRORS").putExtra("folded", folded).putExtra("by", if (wire != 0 && (wire > 0) == folded) "wires" else "picture")) } catch (_: Exception) {}
    }

    /**
     * The charging lid for CAN Link (its warning when the car is made ready with the lid open and the gun out), as a
     * broadcast at every change and every 5 s, while the left mirror camera has looked at it within the last 3 s.
     */
    private var lidTold: Boolean? = null; private var lidToldAt = 0L
    private fun tellLid(now: Long) {
        val r = Engine.renderer
        val open = r.lidOpen
        if (open == null || now - r.lidAt > 3000) { lidTold = null; return }
        if (open == lidTold && now - lidToldAt < 5000) return
        lidTold = open; lidToldAt = now
        try { sendBroadcast(Intent("com.rcc.birdview.LID").putExtra("open", open)) } catch (_: Exception) {}
    }

    private fun decide() {
        if (!Engine.ready) return
        val s = Engine.signals
        val now = SystemClock.elapsedRealtime()
        val always = always(this)
        val auto = Reverse.auto(this)
        // CAN Link's word alone while it is heard: the stereo's own notice follows the adapter's reverse wire, which let go
        // of reverse a full second after the selector on 18 Dec 2026 and held the rear view that long
        val rev = if (s.linkHeard) s.reverse else (s.reverse || noticed)
        reverse = rev

        // doors and boot: a camera on an open front door is out of use while it is open
        val db = s.doors
        if (db != lastDoors) {
            lastDoors = db
            val act = floatArrayOf(1f, 1f, 1f, 1f)
            val open = Engine.pack?.doors?.filter { db and it.bit != 0 } ?: emptyList()
            for (d in open) if (d.camera in 0..3) act[d.camera] = 0f
            Engine.renderer.active = act
            Engine.renderer.scene?.open = open.map { it.name }.toSet()         // the model's doors and boot lid swing open
            Engine.renderer.scene?.panels = if (open.isEmpty()) null else {
                val out = ArrayList<Float>()
                for (d in open) for (k in 0 until d.panel.size / 3) {
                    out.add(d.panel[k * 3]); out.add(d.panel[k * 3 + 1]); out.add(d.panel[k * 3 + 2])
                    out.add(((d.color shr 16) and 255) / 255f); out.add(((d.color shr 8) and 255) / 255f); out.add((d.color and 255) / 255f)
                }
                out.toFloatArray()
            }
            L.i(if (open.isEmpty()) "doors: all shut" else "doors: " + open.joinToString { it.name } + " open")
            Engine.requestRender()
        }

        // reverse engaged: our screen comes up (unless switched off)
        if (rev && !lastRev) {
            L.i("reverse engaged")
            if (auto && !mainVisible) try { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("reverse", true)) } catch (e: Exception) { L.e("opening the screen", e) }
        }
        if (rev) lastRevAt = now
        lastRev = rev
        val sinceRev = if (lastRevAt == 0L) Long.MAX_VALUE else now - lastRevAt

        // should the cameras be open?
        heat()
        // too hot: nothing of ours runs, whatever is asked for; but reverse, and the seconds after it, always do
        val down = hot && !rev && sinceRev >= Reverse.LINGER_MS
        if (down != standDown) { standDown = down; if (down && Engine.running) L.i("heat: standing down now (the processor at %.0f °C)".format(cpuC)) else if (!down && hot) L.i("heat: reverse engaged, at work for it though the processor is at %.0f °C".format(cpuC)) }
        if (down && now - heatSaid > 60_000) { heatSaid = now; L.i("resting for the heat: the processor at %.0f °C".format(cpuC)) }
        var want = (visible || always || (auto && sinceRev < Reverse.LINGER_MS)) && !suspended && !down
        // the ignition is off by the stereo's own word: it is about to sleep (never while reversing, or just after)
        val accOff = accOff(now) && !rev && sinceRev >= Reverse.LINGER_MS
        if (accOff != accHeld) { accHeld = accOff; L.i(if (accOff) "the ignition is off by the stereo's word: the cameras are left alone until it is on" else "the ignition is on again by the stereo's word") }
        if (accOff) want = false
        if (!want && !accOff && Engine.waiting && Handover.busyFor(this) > 0) want = true        // a start that is still waiting for the stock app
        if (want && !Engine.running) Engine.start(if (visible) "our screen is showing" else if (always) "always on" else "reversing")
        else if (!want && Engine.running) { if (accOff) Engine.stop("the ignition is off", giveBack = !always) else Engine.stop("nothing needs them", giveBack = true) }

        // While the cameras are open this is a "foreground service", with its notice in the status bar. Without that,
        // Android moves the process to two of the stereo's processor cores as soon as neither our screen nor our
        // floating window is showing (cpuset "background" = cores 0-1), and the recording made in the background
        // (seen on the stereo: "foreground" = cores 0-3 with this on). It was not the main cause of the slow recording
        // in the background, though: that was the launcher's own load, see Engine's thread priorities.
        // (Also while it rests for the heat: this service must stay alive and awake to see the stereo cool down again.
        // On the virtual device, Android 16, the resting process was put to sleep within seconds and never woke.)
        val fg = Engine.running || down
        if (fg != foreground || (fg && down != foregroundHot)) {
            foreground = fg; foregroundHot = down
            try {
                if (foreground) {
                    val nm = getSystemService(android.app.NotificationManager::class.java)
                    nm.createNotificationChannel(android.app.NotificationChannel("engine", "Cameras running", android.app.NotificationManager.IMPORTANCE_LOW))
                    startForeground(1, android.app.Notification.Builder(this, "engine").setContentTitle("Bird view").setContentText(if (down) "Resting until the stereo has cooled" else "The cameras are running")
                        .setSmallIcon(android.R.drawable.ic_menu_camera).setOngoing(true).build())
                } else stopForeground(true)
            } catch (e: Throwable) { L.e("foreground service", e) }
        }

        // the car's model: its indicators flash, its lamps burn with the car's lights and in reverse, its front wheels stand as the steering has them
        Engine.renderer.scene?.let { sc ->
            sc.indicator = s.vIndicator
            val fl = s.vFlags
            sc.lights = fl >= 0 && (fl and 1) != 0 && (fl and 2) != 0; sc.reverse = fl >= 0 && (fl and 4) != 0       // only with the ignition on
            sc.lamps = s.lamps                                // each lamp by itself, when CAN Link tells them
            val st = s.vSteering
            sc.wheelDeg = if (st.isNaN()) 0f else Engine.pack?.let { p -> Math.toDegrees(Math.atan(p.wheelbase * p.curve(st))).toFloat() } ?: 0f
        }
        tellMirrors(now)
        tellLid(now)
        // a turned front tyre shows beside the car: its area is left out while the steering is turned that way
        Engine.pack?.let { p -> if (p.tyreOn > 0) { val sr = s.steeringRaw; Engine.renderer.tyre = if (sr.isNaN()) noTyre else if (sr < -p.tyreOn) tyreLeft else if (sr > p.tyreOn) tyreRight else noTyre } }

        // Night: the car's lights have been on for two seconds (a flash of the headlamps is not night), or the sun is
        // down where the car is. Then the remembered ground is shown without its colour: what the cameras saw of
        // it was lit by the car's own lamps, red from the brake lights and bluish from the reversing lamp (seen in
        // a garage, 16 Dec 2026: a teal and orange patch under the car after reversing).
        val lit = s.lights
        if (lit != lightsNow) { lightsNow = lit; lightsSince = now }
        val night = (lit && now - lightsSince > 2000) || s.sunUp == false
        if (night != Engine.renderer.night) {
            Engine.renderer.night = night
            L.i(if (night) "night (" + (if (s.sunUp == false) "the sun is down" else "the lights are on") + "): remembered ground without its colour" else "day: remembered ground in colour")
            Engine.requestRender()
        }

        // The ground memory rests above parking speeds: off when the GPS has said more than 15 km/h for two seconds,
        // on again under 10. (10 and 7 at first: the GPS read 10.8 for a moment while the car was being parked in
        // reverse, 16 Dec 2026, and emptied the memory just when it was wanted. Between 12 and 15 km/h the memory's
        // own judgement of the pictures still empties it.) With no GPS speed it goes by that judgement alone.
        val kmh = s.kmh
        val byWheel = s.wheelKmh
        if (!byWheel.isNaN() && s.kmhPretend.isNaN()) {
            // the car's own wheels are believed as they are (none of the GPS's wandering below applies)
            Engine.renderer.fill?.let { f -> if (byWheel > 15f) f.tooFast = true else if (byWheel < 10f) f.tooFast = false }
            fastReadings = 0
        } else if (!kmh.isNaN() && s.gpsAt != lastGpsAt) {
            lastGpsAt = s.gpsAt
            fastReadings = if (kmh > 15f) fastReadings + 1 else 0
            // The GPS alone is not believed: standing indoors it claimed 10 to 28 km/h for seconds at a time
            // and emptied the memory four times in two minutes (16 Dec 2026, steering and pictures
            // perfectly still). While the pictures have shown a standing car for a second, it is overruled.
            // (and not before the pictures have had a second to say so: just after a start, or after the player, a
            // wandering GPS emptied a memory that had only just been taken back, 16 Dec 2026)
            Engine.renderer.fill?.let { f -> if (fastReadings >= 2 && f.standing < 20 && f.measured >= 25 && !s.handbrake) f.tooFast = true else if (kmh < 10f || s.handbrake) f.tooFast = false }
        }

        // recording: as chosen in the settings; with "always on" only while the ignition is on
        Engine.recorder.diskKeepFree = Engine.prefs.getInt("keep_free_mb", 1536).toLong() shl 20
        Engine.recorder.bitrate = Engine.prefs.getInt("bitrate_mbit", 12) * 1_000_000
        val ignition = !ignitionOff && (s.flags < 0 || (s.flags and 1) != 0)

        // ---- what follows from "the car is really moving" ----
        // The GPS's speed is not believed by itself: it wanders indoors (10 to 28 km/h claimed while standing, see
        // above). While the ground memory is measuring the pictures, they must show the car moving as well: at
        // least 15 mm from one picture to the next (about 1.4 km/h; 5 km/h is 55 mm). The count of standing
        // measurements alone will not do here: one picture with somebody walking past sets it back to nothing
        // (seen on the virtual device, 16 Dec 2026). Above 15 km/h the memory rests and the GPS is taken at its word.
        val gps = s.kmh
        val gm = Engine.renderer.fill
        val watched = gm != null && Engine.renderer.fillOn && gm.ready && !gm.tooFast && gm.measured >= 25
        val still = s.handbrake || (watched && gm != null && (gm.standing >= 20 || gm.moved < 15f))
        // with the wheels heard there is nothing to weigh: the car moves when they turn (1 km/h is 9 turns a minute)
        val going = if (!byWheel.isNaN() && s.kmhPretend.isNaN()) ignition && byWheel >= 1f else ignition && !gps.isNaN() && !still
        // the model's wheels roll by it (a recording being played: by the speed of the moment played)
        Engine.renderer.scene?.rollKmh =
            if (s.replay != null) s.vKmh.let { if (it.isNaN()) 0f else if (s.vReverse) -it else it }
            else if (going && gps >= 1f) (if (s.reverse) -gps else gps) else 0f
        // the parking sensors' arcs: wanted from reverse on, no longer once the car is out of reverse and has moved
        // forwards for a second
        if (s.reverse) { s.parkWanted = true; forwardTicks = 0 }
        else if (going && gps >= 3f) { if (++forwardTicks >= 10 && s.parkWanted) { s.parkWanted = false; L.i("parking sensors: no longer shown, the car is out of reverse and moving") } }
        else forwardTicks = 0
        // a door or the boot open while the car moves (5 km/h for a second and a half): a notice over whatever is
        // on the screen, ours or another app's; gone a second after the door is shut or the car stands
        val openNow = Engine.pack?.doors?.filter { s.doors and it.bit != 0 } ?: emptyList()
        // (a second and a half without a gap before it comes: single pictures that seem to move, somebody walking
        // past, must not add up; once it shows, gaps of up to a second are passed over)
        if (going && gps >= 5f && openNow.isNotEmpty() && Engine.prefs.getBoolean("door_warn", true) && !Engine.playing) { movingTicks++; calmTicks = 0 }
        else if (warnView == null || ++calmTicks >= 10) movingTicks = 0
        if (movingTicks >= 15 && openNow.isNotEmpty()) showWarn(openNow.map { it.label }.distinct().joinToString("   ·   ")) else if (movingTicks == 0) hideWarn()
        warnView?.alpha = if ((now / 500) % 2 == 0L) 1f else 0.6f
        // (a recording played in place of the cameras is not recorded again, unless asked for when trying things)
        Engine.renderer.record = (recordOverride ?: (Engine.prefs.getBoolean("record", true) && Engine.play == null)) && Engine.running && (!always || ignition || visible)
        // with no screen showing, a line in the log every 10 s says what the engine is doing
        if (!visible && Engine.running && ++quiet % 100 == 0) {
            val r = Engine.renderer
            L.i("in the background: %.1f pictures/s, work %.1f ms a picture, processor %.0f °C%s%s".format(r.fps, r.drawMs, cpuC,
                if (Engine.recorder.active) ", recording ${Engine.recorder.fileName} (${Engine.recorder.written} pictures${if (Engine.renderer.recSlow) ", one in four" else ""})" else ", not recording",
                r.fill?.let { f -> if (f.ready && r.fillOn) ", ground memory ${if (f.resting) "resting while the car stands" else if (f.byWheels) "by the wheels (%.1f km/h)".format(Engine.signals.wheelKmh) else "by the pictures"}, agreement %.2f, %.0f mm a picture; of the work: recording %.1f ms, ground picture %.1f (drawing and asking %.1f), movement %.1f (%.1f on its own thread), painting %.1f".format(f.agree, f.moved, r.recMs, f.msSheet, f.msAsk, f.msEgo, f.msMeasure, f.msPaint) else "" } ?: ""))
        }
        if (!ignition && lastIgnition && Engine.running) { L.i("ignition off: keeping the ground memory"); Engine.onGl { Engine.renderer.saveFill() } }
        lastIgnition = ignition

        // the small floating window: the rear view when our screen has been left while reversing; a side when an
        // indicator is on and the cameras are open anyway
        if (visible) invisibleSince = 0L else if (invisibleSince == 0L) invisibleSince = now
        val away = !visible && now - invisibleSince > 700 && Engine.running
        val ind = s.indicator
        val side = if (rev) null else if (ind == 1) "right" else if (ind == 2) "left" else null
        // the side view stays a little after the indicator has gone off, if so chosen (settings: 0 to 5 s)
        if (side != null) { lastSide = side; sideUntil = now + Engine.prefs.getInt("side_linger_s", 0) * 1000L } else if (rev || now >= sideUntil) lastSide = null
        val name = when {
            Engine.playing || !Engine.prefs.getBoolean("float", true) -> null      // not while a recording is played; not when switched off
            away && auto && rev -> "rear"
            away && side != null && floatSides(this) -> side
            away && auto && sinceRev < MINI_LINGER_MS -> "rear"
            away && floatSides(this) && lastSide != null && now < sideUntil -> lastSide
            else -> null
        }
        if (name != null) showMini(name) else hideMini()
    }

    // ---- the floating window ----------------------------------------------------------------------------------

    private fun showMini(name: String) {
        Engine.miniView = name
        miniOverlay?.let { it.side = if (name == "rear") null else name; it.direction = -1 }
        if (miniRoot != null) return
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val root = FrameLayout(this)
            val sv = SurfaceView(this)
            sv.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) {}
                override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hh: Int) { Engine.setMini(h.surface, w, hh) }
                override fun surfaceDestroyed(h: SurfaceHolder) { Engine.setMini(null, 0, 0) }
            })
            val ov = OverlayView(this, Engine.pack, Engine.signals, mini = true)
            ov.side = if (name == "rear") null else name; ov.direction = -1; ov.showInfo = false
            root.addView(sv); root.addView(ov)
            root.setBackgroundColor(0xFF000000.toInt()); root.setPadding(3, 3, 3, 3)
            val lp = WindowManager.LayoutParams(566, 486, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON, PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.TOP or Gravity.END; lp.x = Engine.prefs.getInt("mini_x", 16); lp.y = Engine.prefs.getInt("mini_y", 56)
            // a tap opens the full screen; a drag moves the window
            var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
            root.setOnTouchListener { _, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - downX; val dy = e.rawY - downY
                        if (moved || Math.hypot(dx.toDouble(), dy.toDouble()) > 14) {
                            moved = true
                            lp.x = (startX - dx.toInt()).coerceAtLeast(0); lp.y = (startY + dy.toInt()).coerceAtLeast(0)
                            try { wm.updateViewLayout(root, lp) } catch (_: Exception) {}
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        if (moved) Engine.prefs.edit().putInt("mini_x", lp.x).putInt("mini_y", lp.y).apply()
                        else try { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                    }
                }
                true
            }
            wm.addView(root, lp)
            miniRoot = root; miniOverlay = ov
            L.i("floating window: $name view")
        } catch (e: Throwable) { L.e("floating window", e) }
    }

    // ---- the notice over the screen: a door open while the car moves ---------------------------------------------
    private fun showWarn(text: String) {
        warnView?.let { if (it.text.toString() != text) it.text = text; return }
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val tv = android.widget.TextView(this)
            tv.text = text
            tv.setTextColor(android.graphics.Color.WHITE); tv.textSize = 30f; tv.typeface = android.graphics.Typeface.DEFAULT_BOLD
            tv.setBackgroundColor(0xEBC81E1E.toInt()); tv.setPadding(44, 16, 44, 16); tv.gravity = android.view.Gravity.CENTER
            val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, android.graphics.PixelFormat.TRANSLUCENT)
            lp.gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL; lp.y = 84
            wm.addView(tv, lp)
            warnView = tv
            // (with what the pictures said, to tell a real drive from a wandering GPS afterwards)
            val gm = Engine.renderer.fill
            L.i("door open while the car moves (%.0f km/h): %s; ground memory %s".format(Engine.signals.kmh, text,
                if (gm == null || !Engine.renderer.fillOn) "off" else if (!gm.ready) "not ready" else if (gm.tooFast) "resting (too fast)" else "saw %.0f mm a picture".format(gm.moved)))
        } catch (e: Throwable) { L.e("door notice", e) }
    }

    private fun hideWarn() {
        val v = warnView ?: return
        warnView = null
        try { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Exception) {}
        L.i("door notice over")
    }

    private fun hideMini() {
        val r = miniRoot ?: return
        miniRoot = null; miniOverlay = null
        try { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(r) } catch (_: Exception) {}
        L.i("floating window closed")
    }

    override fun onDestroy() {
        ui.removeCallbacks(tick)
        hideWarn()
        hideMini()
        for (r in listOf(notices, power, pretend, sendToCar, clockTick)) try { unregisterReceiver(r) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
