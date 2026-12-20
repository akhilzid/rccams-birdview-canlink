package com.rcc.canlink

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * The heart of CAN Link. While "Read the adapter directly" is on, it keeps the stereo's own reader off the adapter's
 * serial line, reads the line itself, keeps the car's state ([Car]), and
 *  - hands the adapter's own messages and the car's state on to the bird view app (broadcasts, see [tell]),
 *  - shows the door alert, but not in front of the bird view (the owner's rule),
 *  - sends the clock to the car once a minute, as the stereo's Car app did,
 *  - keeps the adapter's sniffer on when the raw bus is wanted, and records the line to a file when asked.
 * With the switch off it does nothing and the stereo's own car service has the line.
 */
class LinkService : Service() {
    companion object {
        const val OWN = "com.rcc.canlink.OWN"          // extra "hex": one of the adapter's own messages, whole
        const val CAR = "com.rcc.canlink.CAR"          // extras: the car's state as read from the raw bus
        /**
         * What a ground memory needs to follow the car, as it arrives (some six times a second while the car moves) and
         * every half second besides, as a sign that the line is being read. Extras, each only when known:
         * "at" (this stereo's elapsedRealtime, ms, when sent); "wheels" (four whole numbers, turns a minute: front left,
         * front right, rear left, rear right) with "wheelsAt"; "steering" (tenths of a degree, left positive) with
         * "steeringAt"; "selector" (the letter R, N, D or S); "reverse" (the car is in reverse: whichever of the selector, the drive's own "reverse engaged"
         * and the adapter's reverse flag spoke last) with "gearAt". The ...At times say when that value came
         * off the line: the car did what it tells of a little earlier still.
         */
        /**
         * "Read the car's raw bus" as shipped: on only in a build that has the adapter tools, that is where the adapter
         * carries the added program that answers. Asking for raw messages means a command (type D0) every two seconds
         * for as long as none comes, and what an adapter as bought makes of that command is not known.
         */
        val RAW_AS_SHIPPED get() = AdapterTools.available
        const val CALL_CHANGED = "android.bluetooth.InCallService.AG_CALL_CHANGED"
        const val CALL_STATE = "android.bluetooth.InCallService.extra.CALL_STATE"
        const val CALL_NUM = "android.bluetooth.InCallService.extra.CALL_NUM"
        const val CALL_ID = "android.bluetooth.InCallService.extra.CALL_ID"
        /**
         * The picture shape the phone was told at its connection (see AaShape): the home shows Android Auto at that
         * shape. Kept on disk, so that a restart of this app in the middle of a connection still knows it.
         */
        @Volatile var aaSessionRatio = 1f
        /** A call is on for which Android Auto's full screen was refused: the home shows Android Auto for it. */
        const val MIRRORS = "com.rcc.birdview.MIRRORS"
        /** With the car not ready: asks into a silent bus before the adapter is left alone, the time between them, and how long messages must flow for the bus to count as awake. */
        const val QUIET_ASKS = 2
        const val QUIET_GAP_MS = 10_000L
        const val RAW_RUN_MS = 30_000L
        /** The adapter's own messages whose change while it is left alone tells the car is waking (doors, climate, lamps, ignition). */
        val WAKE_OWN = setOf(0x12, 0x31, 0x41, 0x61)
        const val LID = "com.rcc.birdview.LID"
        const val MIRRORS_STALE_MS = 20_000L
        @Volatile var callView = false
        /** Night, for the home's night look: the car's lamps on, or the sun down (Night.kt). */
        @Volatile var night = false
        const val MOTION = "com.rcc.canlink.MOTION"
        const val RAW_PER_SECOND = 2750                // bytes a second on the line while the sniffer runs
        const val MOTION_GAP = 40L                     // ms between two MOTION broadcasts
        const val LAG_FIRST = 375                      // ms the wheel values are behind the pictures with the adapter's first added program (measured)
        const val LAG_SECOND = 40                      // ... with the second's motion message (estimate, to be measured on the car)
        const val MAX_RECORDED = 500L * 1024 * 1024    // recording stops at this much; nothing is ever deleted here
        @Volatile var instance: LinkService? = null
        /**
         * Services of other apps that are started whenever this one starts: the bird view's reverse watcher and its
         * engine. The stereo force-stops every app when the car is switched off, and nothing of its own brings them
         * back (17 Dec 2026); this app, as the home screen, is brought back by Android, and takes them along.
         * Named here as plain text: nothing of those apps is built into this one.
         */
        val COMPANIONS = listOf("com.rcc.birdview" to "com.rcc.birdview.ReverseService", "com.rcc.birdview" to "com.rcc.birdview.EngineService",
            "com.rcc.birdview.sim" to "com.rcc.birdview.ReverseService", "com.rcc.birdview.sim" to "com.rcc.birdview.EngineService")
        fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("canlink", Context.MODE_PRIVATE)
    }

    val car = Car()
    /** Every km of driving, the four wheels' pulse counts against each other, into the log and tyres.csv (log only: no warning yet). */
    private var tyres: TyreWatch? = null
    private val nightWatch = Night()
    private var nightPretended: Boolean? = null         // for trying the night look: PRETEND `--es night on|off|auto`
    // Positions others have asked for (the bird view, Android Auto): only to tell whether the sun is down (Night.kt)
    private val places = object : android.location.LocationListener {
        override fun onLocationChanged(l: android.location.Location) { nightWatch.place(l.latitude, l.longitude) }
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }
    /** Today's distance and energy, for the home screen (TripToday). */
    val trip by lazy { TripToday(this) }
    @Volatile var port: Port? = null; private set
    @Volatile var status = "not reading"; private set
    @Volatile var rawPerSecond = 0; private set
    @Volatile var recordedBytes = 0L; private set
    @Volatile var recordingTo: String? = null; private set
    val changes = ArrayDeque<String>()                 // the last changes, for the screen
    private lateinit var reader: FrameReader
    private val ui = Handler(Looper.getMainLooper())
    private var lastRawAt = 0L
    private var listsGiven = 0                     // since the last minute's line
    private var rawAtLastLine = 0L; private var lineAt = 0L
    private var lastOnSentAt = 0L
    var keyLight: KeyLight? = null
    private var fresh = true                       // the line was just opened: ask the sniffer for everything once
    // The car asleep (20 Dec 2026: the key left in with the car off, the stereo on): the adapter goes quiet, and every
    // command to it woke it, and it the car: the cluster lit for a second and a relay clicked, over and over, as often as
    // this app asked again (every 1.5 s of silence). So with the car not ready, at most QUIET_ASKS asks into a silence;
    // then the adapter is left alone until the car shows it is awake: ready, or messages flowing for RAW_RUN_MS on end
    // (a wake of our own making lasted 5-10 s; a charge keeps the bus going for good).
    private var quietAsks = 0
    private var rawRunFrom = 0L
    private var quietSaid = false
    private val ownWhenLeft = HashMap<Int, String>()     // the adapter's own messages as they were when it was left alone
    private var lastBusAt = 0L                     // the last message from the car's bus itself (not an answer of the adapter's)
    private fun leftAlone(now: Long) = car.ready != true && quietAsks >= QUIET_ASKS && lastBusAt != 0L && now - lastBusAt > 1500
    private var rawAtLastTick = 0L
    private var rateAt = 0L
    private var replay: String? = null
    private var replaySpeed = 1
    private var alertView: android.view.View? = null
    private var alertWhich: TextView? = null; private var alertMove: TextView? = null
    private var alertCar: CarDoorsView? = null
    private var record: FileOutputStream? = null
    private var index: FileOutputStream? = null
    private var indexAt = 0L
    private var carDirty = false
    private val stamp = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val logFile = File(getExternalFilesDir(null), "log.txt")
        // the app's own log is kept to about 2 MB: the full one becomes "log.old.txt" (the one before that goes)
        try { if (logFile.length() > 2L * 1024 * 1024) logFile.renameTo(File(getExternalFilesDir(null), "log.old.txt")) } catch (_: Exception) {}
        L.file = logFile
        tyres = TyreWatch(File(getExternalFilesDir(null), "tyres.csv"))
        keyLight = KeyLight(prefs(this)).also { it.start() }
        L.i("CAN Link " + packageManager.getPackageInfo(packageName, 0).versionName + " started")
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("link", "CAN Link", NotificationManager.IMPORTANCE_MIN))
        startForeground(1, Notification.Builder(this, "link").setContentTitle("CAN Link").setSmallIcon(android.R.drawable.stat_notify_sync_noanim).build())
        reader = FrameReader { type, d -> onFrame(type, d) }
        car.onChange = { name -> onCarChange(name) }
        car.onAnswer = { onAnswer() }
        registerReceiver(minute, IntentFilter(Intent.ACTION_TIME_TICK))
        StallWatch.start()
        // As part of the system these take word only from senders that may change system settings (the bird view app and
        // the stereo's in-call service are the system's own user; adb's shell may too), and what this app tells of the
        // car goes only to such receivers: an ordinary app on the stereo can neither pretend a call nor read the car.
        guard = if (android.os.Process.myUid() == android.os.Process.SYSTEM_UID) "android.permission.WRITE_SECURE_SETTINGS" else null
        registerReceiver(birdView, IntentFilter("com.rcc.birdview.SHOWING"), guard, null)
        registerReceiver(mirrors, IntentFilter(MIRRORS), guard, null)
        registerReceiver(lid, IntentFilter(LID), guard, null)
        registerReceiver(callChanged, IntentFilter(CALL_CHANGED), guard, null)
        aaSessionRatio = prefs(this).getFloat("aa_session_ratio", 1f)
        // For trying things: `am broadcast -a com.rcc.canlink.PRETEND --es can 3b2:8000000000000000` makes the app
        // take that as a message from the car's bus. Only the system's own shell may send it on the stereo.
        val system = android.os.Process.myUid() == android.os.Process.SYSTEM_UID
        registerReceiver(pretend, IntentFilter("com.rcc.canlink.PRETEND"), if (system) "android.permission.WRITE_SECURE_SETTINGS" else null, null)
        ui.post(tick)
        apply()
        watchAaShape()
        try {
            (getSystemService(LOCATION_SERVICE) as android.location.LocationManager)
                .requestLocationUpdates(android.location.LocationManager.PASSIVE_PROVIDER, 60_000L, 0f, places, mainLooper)
        } catch (e: Throwable) { L.i("night look: no positions (${e.javaClass.simpleName}): by the car's lamps alone") }
        // The home was in front when the app was last stopped without its leave (an install, a crash): Android then shows
        // whatever lay under it (seen 19 Dec 2026: the stock Android Auto screen opened an hour before, and the bird
        // view). It is brought back, unless the cameras' picture is in front now.
        if (prefs(this).getBoolean("home_in_front", false) && HomeActivity.isOn(this)) ui.postDelayed({
            if (!HomeActivity.showing) {
                val front = appInFront()
                if (front != null && front in HomeActivity.BIRD_VIEW) L.i("home: it was in front when the app was stopped, but the cameras' picture is now: left alone")
                else { L.i("home: it was in front when the app was stopped (now: ${front ?: "?"}): brought back"); openHome() }
            }
        }, 2500)
    }

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i?.getBooleanExtra("woken", false) == true) L.i("started by the stereo at its wake")
        if (!wakeEntered) { wakeEntered = true; L.i(Wake.register(this)) }
        companions()
        val r = i?.getStringExtra("replay")
        if (r != null) { replay = r; replaySpeed = i.getIntExtra("speed", 1).coerceIn(1, 50); stopReading() }
        apply()
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        shapeWatched = false
        try { unregisterReceiver(minute) } catch (_: Exception) {}
        try { unregisterReceiver(pretend) } catch (_: Exception) {}
        try { unregisterReceiver(birdView) } catch (_: Exception) {}
        try { unregisterReceiver(mirrors) } catch (_: Exception) {}
        try { unregisterReceiver(lid) } catch (_: Exception) {}
        try { unregisterReceiver(callChanged) } catch (_: Exception) {}
        if (ScreenGate.registered) L.i(ScreenGate.unregister())
        callView = false; showOrHideCall()
        ui.removeCallbacks(tick); cmdThread.quitSafely()
        stopReading(); hideAlert(); ui.removeCallbacks(hideClimate); hideClimate.run()
        keyLight?.stop(); keyLight = null
        super.onDestroy()
    }

    /** Brings what runs into line with the switches. Called at start and whenever a switch is flipped. */
    fun apply() {
        val p = prefs(this)
        val direct = p.getBoolean("direct", false) || replay != null
        // never leave the stereo's own reader switched off behind us (after a crash, or a switch flipped while we were away)
        if (!direct && port == null && Stock.isOff(this)) L.i(Stock.on(this))
        if (direct && port == null) startReading() else if (!direct && port != null) { stopReading(); L.i(Stock.on(this)); status = "not reading" }
        if (port != null && !wantRaw()) send(FrameReader.sniffer(0))
        if (!p.getBoolean("record", false)) closeRecording()
        applyGate()
    }

    private fun wantRaw() = prefs(this).getBoolean("sniff", RAW_AS_SHIPPED) || prefs(this).getBoolean("record", false)

    private fun startReading() {
        val r = replay
        // the stereo's own reader is switched off on the line's thread, just before it opens: on the main thread it held up the
        // home for 2.3-2.8 s at every start and car wake (19 Dec 2026)
        val p = if (r != null) Port(r, RAW_PER_SECOND * replaySpeed) { b, n -> onBytes(b, n) }
            else Port(Port.TTY, before = { L.i(Stock.off(this)) }) { b, n -> onBytes(b, n) }
        port = p
        fresh = true
        p.start()
        status = if (r != null) "playing a recording" else "reading the adapter directly"
        ui.postDelayed({ sendClock() }, 3000)
        if (r == null) ui.postDelayed({ adapterTools?.carryOn() }, 1500)
    }

    private fun stopReading() {
        port?.stop(); port = null
        closeRecording()
    }

    /** Nothing of ours goes to the adapter while it is being given a program. */
    private fun send(b: ByteArray): Boolean = if (adapterTools?.busy == true) false else port?.write(b) ?: false

    // --- the line
    private fun onBytes(b: ByteArray, n: Int) {
        if (prefs(this).getBoolean("record", false)) recordBytes(b, n)
        val t = adapterTools
        if (t != null && t.busy) { t.bytes(b, n); return }
        reader.feed(b, 0, n)
    }

    // --- the adapter's added program: which one it is, and keeping it at what is wanted
    private val cmdThread = android.os.HandlerThread("adapter-commands").apply { start() }
    private val cmd = Handler(cmdThread.looper)
    private var listSentAt = 0L; private var modeFixAt = 0L; private var versionSaid = -1

    /**
     * What the adapter's added program should be doing. Its second version (17 Dec 2026) sends the car's movement
     * in one message of its own and, of the rest of the bus, only the message numbers on a list: 0x13. With "Record the
     * line" on it sends every number as well (0x11), for looking into the bus. The first version knows only 1: every
     * number. While the version is not known the second's mode is asked for; the first answers that with "off" and its
     * version, and is then asked for 1.
     */
    private fun wantedMode(): Int = when {
        !wantRaw() -> 0
        (car.snifferVersion ?: 2) < 2 -> 1
        prefs(this).getBoolean("record", false) -> 0x11
        else -> 0x13
    }
    private fun listRight() = car.listCount == Car.WANTED.size && car.listSum == (Car.WANTED.sum() and 0xFFFF)

    /** After every answer of the added program (the reader's thread). */
    /** One climate request (ClimateRequest) onto the car's bus, if nothing speaks against it; everything goes to the log. */
    private fun askClimate(what: String) {
        val st = car.climateStatus
        val why = ClimateRequest.refusal(st, car.climate?.fan, car.ready, car.snifferVersion)
        if (why != null) { L.i("climate request ($what) not sent: $why"); return }
        val req = when (what) { "fan_up" -> ClimateRequest.fanUp(st!!); "fan_down" -> ClimateRequest.fanDown(st!!); else -> { L.i("climate request: \"$what\" not known"); return } }
        if (req == null) { L.i("climate request ($what) not sent: the fan is at its end (${ClimateRequest.fan(st!!)})"); return }
        val f = FrameReader.build(0xD2, *ClimateRequest.command(req))
        val ok = replay == null && send(f)
        L.i("climate request ($what): status ${ClimateRequest.hex(st!!)} -> 1F1 ${ClimateRequest.hex(req)}: " + (if (ok) "given to the adapter" else if (replay != null) "not sent (a replay)" else "the line is not open"))
    }

    private fun onAnswer() {
        val v = car.snifferVersion ?: return
        if (versionSaid != v) { versionSaid = v; L.i("the adapter's added program is version $v") }
        if (adapterTools?.busy == true || !wantRaw()) return
        val now = SystemClock.elapsedRealtime()
        if (leftAlone(now)) return
        if (v >= 2 && !listRight()) { if (now - listSentAt > 3000) sendList(); return }
        val want = wantedMode()
        if (car.snifferMode != want && now - modeFixAt > 500) { modeFixAt = now; lastOnSentAt = now; send(FrameReader.sniffer(want)) }
    }

    /** The wanted list, a number every 40 ms (the adapter answers each), then the mode again so that all of them come afresh. */
    private fun sendList() {
        // (With the car not ready, key at ACC or charging, the adapter forgets list and mode every ten seconds or so
        // and is given them again each time: that is what keeps the bus coming then, 950 times in two hours on 20 Dec
        // 2026. Said in the log once, then counted in the minute's line.)
        val now = SystemClock.elapsedRealtime()
        if (listSentAt == 0L || now - listSentAt > 60_000) L.i("giving the adapter the list of ${Car.WANTED.size} wanted message numbers")
        listsGiven++
        listSentAt = now
        var at = 0L
        cmd.postDelayed({ send(FrameReader.build(0xD1, 0, 0, 0)) }, at)
        for (id in Car.WANTED) { at += 40; cmd.postDelayed({ send(FrameReader.build(0xD1, 1, id shr 8, id and 0xFF)) }, at) }
        cmd.postDelayed({ lastOnSentAt = SystemClock.elapsedRealtime(); send(FrameReader.sniffer(wantedMode())) }, at + 60)
    }

    // --- giving the adapter a new program: AdapterTools (only in the owner's own build; null without it)
    private val toolsHost = object : AdapterTools.Host {
        override val context: Context get() = this@LinkService
        override fun lineOpen() = port?.open == true && replay == null
        override fun writeLine(b: ByteArray) = port?.write(b) ?: false
        override fun updateEnded() { fresh = true; car.snifferVersion = null; car.snifferMode = null; versionSaid = -1 }
    }
    val adapterTools: AdapterTools? by lazy { AdapterTools.find(toolsHost) }

    private fun onFrame(type: Int, d: ByteArray) {
        val kind = if (type == 0xF0 && d.size == 17) d[0].toInt() else 0      // of the added program: 2 a bus message, 3 an answer, 4 motion
        val raw = kind in 2..4
        if (raw) {
            val now = SystemClock.elapsedRealtime()
            if (kind == 2) {
                // (the adapter's answer to our own last ask counted as life at first: the list went out once more just
                // after the adapter was left alone, 20 Dec 2026 18:53:48)
                if (lastBusAt == 0L || now - lastBusAt > 1500) rawRunFrom = now
                lastBusAt = now
                if (now - rawRunFrom > RAW_RUN_MS && quietAsks != 0) { quietAsks = 0; if (quietSaid) { quietSaid = false; L.i("the car's bus is awake again: asking the adapter as before") } }
            }
            lastRawAt = now
            // the sign of life goes out from here, the reader's own thread: sent from the screen's thread it stayed away
            // whenever that was held up for a second (twice in a minute on the stereo, 17 Dec 2026)
            if (now - motionSentAt >= 450) motion(null)
        }
        car.frame(type, d)
        if (!raw && type != 0xFF) tellOwn(type, d)
        if (!raw && type in WAKE_OWN) ownSignOfLife(type, d)
    }

    /**
     * While the adapter is left alone, its own messages still come every few seconds unasked, and the adapter's own
     * program fills them from the bus whatever our part is set to: a change to something not all zeros (61 went from
     * 0000 to a0c8 at the ignition, 20 Dec 2026) is the car waking, and the adapter is asked again.
     */
    private fun ownSignOfLife(type: Int, d: ByteArray) {
        if (!quietSaid) return
        val h = d.joinToString("") { "%02x".format(it) }
        val was = ownWhenLeft.put(type, h) ?: return
        if (was == h || d.all { it.toInt() == 0 }) return
        quietAsks = 0; quietSaid = false
        L.i("the adapter's own %02X changed (%s to %s): the car is waking, asking the adapter again".format(type, was, h))
    }

    private var companionsAt = 0L; private var companionsSaid = false
    private var wakeEntered = false
    /** Starts the apps that depend on this one (see COMPANIONS); at most every ten seconds. */
    private fun companions() {
        val now = SystemClock.elapsedRealtime()
        if (companionsAt != 0L && now - companionsAt < 10_000) return
        companionsAt = now
        val started = ArrayList<String>()
        for ((pkg, cls) in COMPANIONS) {
            try { packageManager.getPackageInfo(pkg, 0) } catch (_: Exception) { continue }
            try { startService(Intent().setClassName(pkg, cls)); started.add(cls.substringAfterLast('.')) }
            catch (e: Exception) { if (!companionsSaid) L.i("$cls of $pkg was not started: ${e.javaClass.simpleName} ${e.message}") }
        }
        if (!companionsSaid && started.isNotEmpty()) L.i("started with this app: " + started.joinToString(", "))
        companionsSaid = true
    }

    private var wheelsAt = 0L; private var steeringAt = 0L; private var gearAt = 0L
    /**
     * The car is in reverse. Three messages tell it, and whichever changes first is believed: on 17 Dec 2026
     * the selector's message reached the stereo 4.7 s after "reverse engaged" (the adapter misses slow messages for
     * seconds), and a ground memory rolled forwards for three seconds while the car rolled back.
     */
    @Volatile private var inReverse: Boolean? = null
    private var ownReverse: Boolean? = null
    private fun direction(reverse: Boolean) {
        if (inReverse == reverse) return
        inReverse = reverse; gearAt = SystemClock.elapsedRealtime()
        motion(null)
    }
    @Volatile private var motionSentAt = 0L
    @Volatile private var motionWaiting = false
    @Volatile private var motionHeardAt = 0L
    /** The second added program's motion message has come within the last second and a half. */
    private fun motionComing() = motionHeardAt != 0L && SystemClock.elapsedRealtime() - motionHeardAt < 1500
    private var pulsesAt = 0L
    private val motionLater = Runnable { motionWaiting = false; motion(null) }

    /**
     * Hands the car's movement on (see MOTION). `name`: what has just changed, null for the half-second sign of life
     * (and for what must go at once). Not more than 25 a second: the adapter's second added program brings up to 125
     * changes a second. What is held back goes out 40 ms after the one before it, so the last value before the car
     * stands is never kept waiting for the sign of life.
     */
    @Synchronized private fun motion(name: String?) {
        val now = SystemClock.elapsedRealtime()
        when (name) { "wheels" -> wheelsAt = now; "steeringRaw" -> steeringAt = now; "wheelPulses" -> pulsesAt = now }
        if (name != null) {
            if (car.bundling || name == "wheelPulses") return       // one value of several in a motion message ("motion" follows); the pulse counters alone send nothing
            val wait = MOTION_GAP - (now - motionSentAt)
            if (wait > 0) { if (!motionWaiting) { motionWaiting = true; cmd.postDelayed(motionLater, wait) }; return }
        }
        val i = Intent(MOTION).putExtra("at", now)
        car.wheelPulses?.let { i.putExtra("pulses", it.clone()).putExtra("pulsesAt", pulsesAt) }
        car.turnRateRaw?.let { i.putExtra("turnRate", it) }
        // how long after the car's bus the values above reached this app, as far as known: with the first added program
        // 0.375 s behind the cameras' pictures (measured 17 Dec 2026); with the second's motion message an estimate,
        // not yet measured on the car
        i.putExtra("lagMs", if ((car.snifferVersion ?: 1) >= 2 && car.motionSeen > 0) LAG_SECOND else LAG_FIRST)
        car.wheels?.let { i.putExtra("wheels", it).putExtra("wheelsAt", wheelsAt) }
        car.steeringRaw?.let { i.putExtra("steering", it).putExtra("steeringAt", steeringAt) }
        inReverse?.let { i.putExtra("reverse", it).putExtra("gearAt", gearAt) }
        car.selector?.let { i.putExtra("selector", it.toString()) }        // R, N, D or S as the selector's own message last said (it can be seconds late)
        // the rear parking sensors' distances in cm (left, right; 0 = nothing in reach) and whether they measure (2C8, 2C6)
        car.parkCm?.let { i.putExtra("parkCm", it.clone()).putExtra("parkActive", car.parkActive == true) }
        motionSentAt = now
        sendBroadcastAsUser(i, android.os.Process.myUserHandle(), guard)     // (plain sendBroadcast from the system's user id logs a warning with a call trace every time)
    }

    private fun onCarChange(name: String) {
        carDirty = true
        if (name == "wheels" || name == "steeringRaw" || name == "wheelPulses" || name == "motion" || name == "parkCm") motion(name)
        if (name == "motion") {
            motionHeardAt = SystemClock.elapsedRealtime()
            if (replay == null) tyres?.motion(car, motionHeardAt)     // a replayed recording does not add to the tyres' record
            return
        }
        when (name) {
            "selector" -> car.selector?.let { direction(it == 'R') }
            "reverseEngaged" -> car.reverseEngaged?.let { direction(it) }
            // the adapter's own flag only while the motion message of its second added program is not coming: the flag
            // follows the car by up to 3.3 s (18 Dec 2026), and "whichever changed last" would then be wrong
            // after a quick R, D, R
            "ownFlags" -> car.ownFlags?.let { f -> val r = f and 4 != 0; if (ownReverse != r) { ownReverse = r; if (!motionComing()) direction(r) } }
        }
        if (name == "wheels" || name == "steeringRaw" || name == "ownSteering" || name == "brakePressure" || name == "volts12" ||
            name == "packVolts" || name == "wheelPulses" || name == "parkRear" || name == "parkCm" || name == "batteryC" ||
            name == "cabinC" || name == "evaporatorC" || name == "acSideRaw" || name == "standstill") return        // too lively for the list on the screen
        val line = stamp.format(Date()) + "  " + name + " = " + value(name)
        synchronized(changes) { changes.addLast(line); while (changes.size > 14) changes.removeFirst() }
        L.i("car: " + name + " = " + value(name))
        if (name == "doors" || name == "ownDoors") ui.post { showOrHideAlert() }
        if (name == "climate") {
            val first = !climateSeen; climateSeen = true
            val before = climateBefore; climateBefore = car.climate
            // Not while the car is not ready to drive (key at ACC, charging): whenever a door is opened or the car is
            // unlocked then, its climate unit wakes, says "LO, fan 1, recirculation" for some seconds and goes off
            // again, and the line popped up each time (the owner, 20 Dec 2026: "why the climate bar shows sometimes?").
            if (!first && car.ready != false) ui.post { showClimate(before) }
        }
    }

    private fun value(name: String): String = when (name) {
        "locked" -> if (car.locked == true) "locked" else "unlocked"
        "brake" -> if (car.brake == true) "pressed" else "released"
        "lights" -> onOff(car.lights); "selector" -> car.selector.toString(); "reverseEngaged" -> onOff(car.reverseEngaged)
        "handbrake" -> if (car.handbrake == true) "pulled" else "released"
        "driverBelt" -> if (car.driverBelt == true) "fastened" else "not fastened"
        "passengerUnbelted" -> if (car.passengerUnbelted == true) "passenger on the seat, belt off" else "no warning"
        "doors" -> Alert.text(car.doors ?: 0) ?: "all shut"; "ownDoors" -> Alert.text(car.ownDoors ?: 0) ?: "all shut"
        "indicators" -> "%02x".format(car.indicators ?: 0); "ownFlags" -> "%02x".format(car.ownFlags ?: 0)
        "ownIndicators" -> (car.ownIndicators ?: 0).toString(); "ready" -> onOff(car.ready)
        "odometerKm" -> "${car.odometerKm} km"; "outsideC" -> "${car.outsideC} °C"; "batteryC" -> "${car.batteryC} °C"
        "whPerKmA" -> "${car.whPerKmA}"; "whPerKmB" -> "${car.whPerKmB}"; "parkOn" -> onOff(car.parkOn); "parkActive" -> onOff(car.parkActive)
        "adapterVersion" -> car.adapterVersion ?: ""; "snifferMode" -> (car.snifferMode ?: 0).toString()
        "climate" -> car.climate?.text() ?: ""
        "rangeKm" -> "${car.rangeKm} km"
        "drlOn" -> onOff(car.drlOn); "headlamps" -> onOff(car.headlamps); "rearDemist" -> onOff(car.rearDemist)
        "lampsByAuto" -> onOff(car.lampsByAuto); "highBeamAsked" -> onOff(car.highBeamAsked); "highBeamLit" -> onOff(car.highBeamLit)
        "driveEngaged" -> onOff(car.driveEngaged); "acRunning" -> onOff(car.acRunning); "gearEngaged" -> car.gearEngaged.toString()
        "chargeRaw" -> "${car.chargeRaw} (about %.0f %%)".format(car.chargePercent ?: 0f)
        "chargeState" -> "%02x%s".format(car.chargeState ?: 0, if (car.charging) " (charging)" else "")
        "chargeLeftMin" -> car.chargeLeftMin?.let { "%d:%02d".format(it / 60, it % 60) } ?: "none"
        "gunIn" -> if (car.gunIn == true) "in" else "out"
        "takingBack" -> onOff(car.takingBack)
        "startRefused" -> "the key pushed to start with the charging gun in"
        "d2" -> "%d put on the bus; the last: %s".format(car.d2Count, ClimateRequest.result(car.d2Result))
        else -> ""
    }
    private fun onOff(b: Boolean?) = if (b == true) "on" else "off"

    // --- telling the bird view app
    private fun tellOwn(type: Int, d: ByteArray) {
        val f = FrameReader.build(type, *IntArray(d.size) { d[it].toInt() and 0xFF })
        sendBroadcastAsUser(Intent(OWN).putExtra("hex", f.joinToString("") { "%02x".format(it.toInt() and 0xFF) }), android.os.Process.myUserHandle(), guard)
    }

    /** The car's state from the raw bus, at most a few times a second. Only what is known is put in. */
    private fun tell() {
        val i = Intent(CAR)
        car.locked?.let { i.putExtra("locked", it) }; car.brake?.let { i.putExtra("brake", it) }
        car.brakePressure?.let { i.putExtra("brakePressure", it) }; car.lights?.let { i.putExtra("lights", it) }
        car.selector?.let { i.putExtra("selector", it.toString()) }; car.reverseEngaged?.let { i.putExtra("reverseEngaged", it) }
        car.handbrake?.let { i.putExtra("handbrake", it) }; car.driverBelt?.let { i.putExtra("driverBelt", it) }
        car.passengerUnbelted?.let { i.putExtra("passengerUnbelted", it) }; car.doors?.let { i.putExtra("doors", it) }
        car.wheels?.let { i.putExtra("wheels", it) }; car.wheelPulses?.let { i.putExtra("wheelPulses", it) }
        car.steeringRaw?.let { i.putExtra("steeringRaw", it) }; car.packVolts?.let { i.putExtra("packVolts", it) }; car.chargePercent?.let { i.putExtra("chargePercent", it) }; car.drlOn?.let { i.putExtra("drlOn", it) }
        car.volts12?.let { i.putExtra("volts12", it) }; car.outsideC?.let { i.putExtra("outsideC", it) }
        car.ready?.let { i.putExtra("ready", it) }
        // the lamps one by one, for the bird view's 3D car (0.27.0)
        car.headlamps?.let { i.putExtra("headlamps", it) }; i.putExtra("highBeam", car.highBeam)
        sendBroadcastAsUser(i, android.os.Process.myUserHandle(), guard)     // (plain sendBroadcast from the system's user id logs a warning with a call trace every time)
    }

    // --- once every 250 ms
    private var ticks = 0
    @Volatile private var checkingStock = false
    private val tick = object : Runnable {
        override fun run() {
            ui.postDelayed(this, 250)
            val now = SystemClock.elapsedRealtime()
            val p = port ?: return
            if (carDirty) { carDirty = false; tell() }
            if (ticks % 20 == 19) carDirty = true          // told again every 5 s: an app that started later hears the state without waiting for a change
            if (++ticks % 4 == 0) {
                trip.feed(car, now)
                if (car.mirrorsFolded != null && now - mirrorsAt > MIRRORS_STALE_MS) { car.mirrorsFolded = null; L.i("mirrors: no word from the bird view for 20 s: not known") }
                if (car.lidOpen != null && now - lidAt > MIRRORS_STALE_MS) { car.lidOpen = null; L.i("charging lid: no word from the bird view for 20 s: not known") }
                val lit = car.lights == true || car.headlamps == true || ((car.ownFlags ?: 0) and 2) != 0
                val told = nightWatch.isNight(lit, now, System.currentTimeMillis())
                val n = nightPretended ?: told
                if (n != night) {
                    night = n; L.i(if (n) "night (${if (nightPretended != null) "pretended" else nightWatch.why})" else "day")
                    // the phone is told at the change, not at the next 10 s round (the owner, 19 Dec 2026, of the first
                    // try: "worked but took some time": 10 s and 8 s after the lamps)
                    if (aaPhoneWas == true && prefs(this@LinkService).getBoolean("aa_night", false)) tellAaNight()
                }
                // by the real time passed: with the stereo busy these ticks come late (seen 17 Dec 2026: "266 a second"
                // in the log on a drive, with 125 arriving)
                rawPerSecond = ((car.rawSeen - rawAtLastTick) * 1000 / maxOf(1L, now - rateAt)).toInt(); rawAtLastTick = car.rawSeen; rateAt = now
                if (p.error != null) status = "the adapter's line: " + p.error
                if (alertView != null || Alert.text(doorBits()) != null) showOrHideAlert()
                if (callView || callNotice != null) showOrHideCall()
                // the stereo's own reader must stay off the line while we read it
                // (every 10 s and off the main thread, which also draws the home and its Android Auto picture)
                if (replay == null && ticks % 40 == 0 && !checkingStock) {
                    checkingStock = true
                    Thread {
                        try {
                            if (Stock.readerRunning(this@LinkService)) L.i("the stereo's own reader was running again: " + Stock.off(this@LinkService))
                            keepAaShape()
                            // should the call's end not have been told: the stereo's own word, 10 s after the last news of it
                            if ((callView || calls.count > 0) && SystemClock.elapsedRealtime() - callToldAt > 10_000 &&
                                !(getSystemService(TELECOM_SERVICE) as android.telecom.TelecomManager).isInCall) ui.post { endCalls("the stereo says no call is on") }
                        } catch (e: Throwable) { L.e("the 10 s check", e) }
                        finally { checkingStock = false }
                    }.start()
                }
            }
            // the sniffer goes off by itself when the adapter restarts, and within seconds while the car is switched
            // off (seen 17 Dec 2026): ask again whenever no raw message has come for a second and a half
            // ... and once whenever the line has just been opened: the command makes the adapter send every message
            // number afresh, so that what does not change (selector, handbrake, belts) is known from the start
            // ... and whenever it is found doing something else than wanted (a switch was flipped)
            val want = wantedMode()
            if (car.ready == true) quietAsks = 0
            val silent = !fresh && lastRawAt != 0L && now - lastRawAt > 1500
            val gap = if (silent && quietAsks > 0) QUIET_GAP_MS else 2000L
            if (adapterTools?.busy != true && p.open && now - lastOnSentAt > gap && !leftAlone(now) &&
                ((want != 0 && (fresh || now - lastRawAt > 1500)) || (car.snifferMode != null && car.snifferMode != want))) {
                if (silent && car.ready != true) quietAsks++
                fresh = false; lastOnSentAt = now; send(FrameReader.sniffer(want))
            }
            if (leftAlone(now) && !quietSaid) { quietSaid = true; ownWhenLeft.clear(); L.i("the car's bus is asleep and the car not ready: the adapter is left alone until the car wakes (asking woke the car)") }
        }
    }

    // --- the clock, as the stereo's Car app sent it: message CB with the hour (24-hour) and the minute
    private val minute = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            sendClock()
            val p = port ?: return
            // (over the whole minute: the last quarter second's count read 0 through two hours of charging, in which the
            // messages came in bursts, 20 a second in all)
            val lineNow = SystemClock.elapsedRealtime()
            val perSecond = if (lineAt == 0L) rawPerSecond else ((car.rawSeen - rawAtLastLine) * 1000 / maxOf(1L, lineNow - lineAt)).toInt()
            rawAtLastLine = car.rawSeen; lineAt = lineNow
            val given = listsGiven; listsGiven = 0
            L.i("line: ${p.bytesIn} bytes read, $perSecond raw bus messages a second" + (if (given > 1) " (the adapter given its list $given times)" else "") + ", ${reader.good} messages, ${reader.skipped} bytes fitted none" +
                (if (car.motionSeen > 0) ", ${car.motionSeen} motion messages (${car.motionMissed} gaps in their count)" else "") +
                (if (p.error != null) ", error ${p.error}" else "") + (if (recordingTo != null) ", recording into $recordingTo" else ""))
            keyLight?.let { k -> L.i(k.line()) }
        }
    }
    private fun sendClock() {
        if (port?.open != true || replay != null) return
        val cal = Calendar.getInstance()
        if (leftAlone(SystemClock.elapsedRealtime())) return          // (the clock too would wake the adapter, and the car)
        send(FrameReader.build(0xCB, 0, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), 0, 0, 0, 0, 0, 0, 0))
    }

    private val pretend = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            try {
                // `--es climate fan_up` (or fan_down): asks the car's climate unit for the present setting with the fan one
                // step changed (ClimateRequest), through the adapter's added program (version 3). One request per broadcast.
                i.getStringExtra("climate")?.let { what -> askClimate(what); return }
                // `--es adapter knock` tries the update route (nothing is written), `--es adapter write` writes the program file
                i.getStringExtra("adapter")?.let { what -> L.i("adapter update asked for ($what): " + (adapterTools?.start(what == "write") ?: "not in this build")); return }
                // `--ei call 2` (1 dialling, 2 ringing, 4 answered, 7 ended): as if Android Auto's full screen had been refused for a call
                // `--ef aaratio 0.915`: as if the phone had been told that picture shape at its connection
                if (i.hasExtra("aaratio")) { aaSessionRatio = i.getFloatExtra("aaratio", 1f); L.i("pretended picture shape $aaSessionRatio"); return }
                // (`--es id 2` which call, `--es num 5550100` its number to look up, `--es name "..."` a name as if found)
                if (i.hasExtra("call")) {
                    val st = i.getIntExtra("call", 7); val id = i.getStringExtra("id") ?: "1"; L.i("pretended call $id state $st")
                    if (st == 1 || st == 2 || st == 4) gateDecided(true, "pretended")
                    onCallTold(id, st, i.getStringExtra("num"), i.getStringExtra("name")); return
                }
                // `--ez aanight true`: the report to the phone tried once, whatever the setting and without a phone
                if (i.hasExtra("aanight")) { L.i("pretended report of night to the phone"); aaNightSaid = null; tellAaNight(); return }
                // `--es mirrors folded` (or out): as if the bird view had said so, for ten minutes
                // `--es lid open` (or shut): as if the bird view had said so, for ten minutes
                i.getStringExtra("keylight")?.let { if (it == "press") keyLight?.pressed(0x0900); return }
                i.getStringExtra("lid")?.let { car.lidOpen = it == "open"; lidAt = SystemClock.elapsedRealtime() + 600_000; L.i("pretended charging lid: $it"); return }
                i.getStringExtra("mirrors")?.let { car.mirrorsFolded = it == "folded"; mirrorsAt = SystemClock.elapsedRealtime() + 600_000; L.i("pretended mirrors: $it"); return }
                // `--es lamps left,head,brake` (left right hazard park head drl brake reverse; `off`: as the car says): the lamps on the car's picture
                i.getStringExtra("lamps")?.let { CarLamps.pretended = CarLamps.parse(it); L.i("pretended lamps: $it"); return }
                // `--es night on` (or off; anything else: by the lamps and the sun again): the home's night look, for trying it
                i.getStringExtra("night")?.let { nightPretended = when (it) { "on" -> true; "off" -> false; else -> null }; L.i("pretended night: $it"); return }
                val own = i.getStringExtra("own")           // a whole message as the adapter would send it, in hex
                if (own != null) { L.i("pretended adapter message $own"); reader.feed(ByteArray(own.length / 2) { own.substring(2 * it, 2 * it + 2).toInt(16).toByte() }); return }
                val (id, hex) = (i.getStringExtra("can") ?: return).split(":")
                val d = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
                L.i("pretended bus message $id: $hex")
                car.can(id.toInt(16), d)
            } catch (e: Throwable) { L.e("pretend", e) }
        }
    }

    // --- the door alert
    private fun doorBits() = car.doors ?: car.ownDoors ?: 0

    /** The bird view says every 2 s that its screen is showing (and once when it leaves); believed for 5 s. */
    @Volatile private var birdViewAt = 0L
    // The mirrors folded or out, as the bird view tells it every 5 s (it knows by the fold motors' wires or by its
    // cameras; the car's bus says nothing of the mirrors). Not heard for 20 s: not known, and no warning.
    // The charging lid open or not, as the bird view's left mirror camera sees it (every 5 s while it can look).
    private var lidAt = 0L
    private val lid = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val o = i.getBooleanExtra("open", false)
            lidAt = SystemClock.elapsedRealtime()
            if (car.lidOpen != o) { car.lidOpen = o; L.i("charging lid: " + (if (o) "open" else "not seen open") + " (the bird view's word, by its left mirror camera)") }
        }
    }
    private var mirrorsAt = 0L
    private val mirrors = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val f = i.getBooleanExtra("folded", false)
            mirrorsAt = SystemClock.elapsedRealtime()
            if (car.mirrorsFolded != f) { car.mirrorsFolded = f; L.i("mirrors: " + (if (f) "folded" else "out") + " (the bird view's word, by the ${i.getStringExtra("by") ?: "?"})") }
        }
    }
    private val birdView = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            birdViewAt = if (i.getBooleanExtra("on", true)) SystemClock.elapsedRealtime() else 0L
            ui.post { showOrHideAlert() }
        }
    }

    private fun appInFront(): String? = if (birdViewAt != 0L && SystemClock.elapsedRealtime() - birdViewAt < 5000) Alert.BIRDVIEW else try {
        @Suppress("DEPRECATION")
        (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getRunningTasks(1).firstOrNull()?.topActivity?.packageName
    } catch (_: Throwable) { null }

    private fun showOrHideAlert() {
        val doors = doorBits()
        // (not over this app's own home screen either: it shows the car with its doors itself)
        if (!prefs(this).getBoolean("door_alert", true) || HomeActivity.showing || !Alert.show(doors, appInFront())) { hideAlert(); return }
        if (Alert.text(doors) == null) return
        if (alertView == null) {
            // The car alone with its open doors and the words beside it, no card (the redesign, 18 Dec 2026: the stereo's
            // own Car app showed just the car; the owner kept the words "door open / which / moving"). A dark shadow under
            // everything keeps it readable over any app. Should the pictures not be readable, the words alone.
            val dm = resources.displayMetrics
            val high = (dm.heightPixels * 0.58f).toInt(); val u = dm.widthPixels / 1280f
            val shadow = { t: TextView -> t.setShadowLayer(6f * u, 0f, 2f * u, 0xF0000000.toInt()); t }
            val v = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                if (CarPicture.of(this@LinkService, doors) != null)
                    alertCar = CarDoorsView(context).apply { inset = 0.22f }.also { addView(it, android.widget.LinearLayout.LayoutParams((high * 0.67f / 0.78f).toInt(), (high / 0.78f).toInt())) }
                val words = android.widget.LinearLayout(context).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding((24 * u).toInt(), 0, 0, 0) }
                words.addView(shadow(TextView(context).apply { text = "DOOR OPEN"; setTextColor(Cluster.AMBER); setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 16f * u); typeface = Cluster.bold(); letterSpacing = 0.14f }))
                alertWhich = shadow(TextView(context).apply { setTextColor(Color.WHITE); setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 40f * u); typeface = Cluster.bold() }).also { words.addView(it) }
                alertMove = shadow(TextView(context).apply { setTextColor(0xFFC9D6E0.toInt()); setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 19f * u) }).also { words.addView(it) }
                addView(words)
            }
            val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; lp.y = 8
            try { (getSystemService(WINDOW_SERVICE) as WindowManager).addView(v, lp); alertView = v; L.i("door alert shown") }
            catch (e: Throwable) { L.e("door alert", e); alertCar = null; alertWhich = null; alertMove = null; return }
        }
        alertCar?.doors = doors
        alertCar?.folded = car.mirrorsFolded == true
        alertWhich?.text = Alert.names(doors) ?: ""
        val kmh = Cluster.kmh(car)
        alertMove?.text = if (kmh >= 1f) "Car moving · %.0f km/h".format(kmh) else "Car standing"
    }

    private fun hideAlert() {
        val v = alertView ?: return
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Throwable) {}
        alertView = null; alertCar = null; alertWhich = null; alertMove = null
        L.i("door alert gone")
    }

    // --- phone calls while Android Auto is connected: its own full screen is kept away (ScreenGate). In the home,
    // Android Auto is shown for the call; over any other app (the cameras' picture too) a notice, in the door alert's manner
    // (the owner, 19 Dec 2026: the full screen "is always annoying while doing something or even using reverse or 360 view")
    private var guard: String? = null
    private val calls = Calls { SystemClock.elapsedRealtime() }      // each call the stereo tells of, by its own number in its list
    private var callToldAt = 0L
    private var callNotice: android.view.View? = null
    private var callLabel: TextView? = null; private var callTitle: TextView? = null; private var callSub: TextView? = null
    private var callAnswer: TextView? = null; private var callDecline: TextView? = null; private var callEnd: TextView? = null
    private val callChanged = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val st = i.getIntExtra(CALL_STATE, -1)
            val id = try { i.extras?.get(CALL_ID)?.toString() } catch (_: Throwable) { null } ?: "?"
            val num = try { i.extras?.get(CALL_NUM)?.toString()?.trim()?.takeIf { it.isNotEmpty() } } catch (_: Throwable) { null }
            onCallTold(id, st, num)
        }
    }

    /** News of one call from the stereo's in-call service. (Never a number or a name in the log: only that there is one.) */
    private fun onCallTold(id: String, st: Int, num: String?, name: String? = null) {
        callToldAt = SystemClock.elapsedRealtime(); callEnding = false
        val before = calls.count
        val c = calls.told(id, st, num)
        L.i("call $id: state $st (${Calls.word(st)}), ${if (num != null) "with a number of ${num.length} characters" else "without a number"}; ${calls.count} call(s) on")
        if (c != null && name != null) c.name = name
        else if (c != null && c.num != null && c.name == null && c.lookedUp != c.num) lookUpCaller(c)      // (once a number: one not in the phone book was asked for again at every news of the call)
        if (calls.count == 0 && (before > 0 || callView)) endCalls("the call has ended") else showOrHideCall()
    }

    /** The name the phone book has for the call's number (the phone's contacts, which the stereo keeps in Android's own contact store). */
    private fun lookUpCaller(c: Calls.One) {
        val num = c.num ?: return
        c.lookedUp = num
        Thread {
            val name = try {
                contentResolver.query(android.net.Uri.withAppendedPath(android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, android.net.Uri.encode(num)),
                    arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            } catch (e: Throwable) { L.i("call: the phone book could not be asked: ${e.javaClass.simpleName} ${e.message}"); null }
            ui.post { if (c.num == num) { c.name = name?.trim()?.takeIf { it.isNotEmpty() }; L.i("call ${c.id}: the number is ${if (c.name != null) "in" else "not in"} the phone book"); showOrHideCall() } }
        }.start()
    }

    /**
     * Answer, decline or end, through the stereo's own telephone service (the way its in-call screen does it).
     * Its "end" takes the call in front, which with a second call ringing is the one that is on: Decline is therefore
     * offered only when the ringing call is the only one (see [showOrHideCall]). Its "answer" holds a call that is on.
     */
    private fun callAction(answer: Boolean, what: String) {
        L.i("call notice: $what pressed (${calls.count} call(s) on)")
        if (!answer) { if (callEnding) return; callEnding = true; showOrHideCall() }      // said at once on the button: the call goes a second or two later
        Thread {
            val said = try {
                val t = getSystemService(TELECOM_SERVICE) as android.telecom.TelecomManager
                @Suppress("DEPRECATION", "MissingPermission")
                if (answer) { t.acceptRingingCall(); "asked for" } else if (t.endCall()) "done" else "not done: the stereo's telephone service found no call"
            } catch (e: Throwable) { "FAILED: ${e.javaClass.simpleName} ${e.message}" }
            L.i("call: $what $said")
            if (!answer && said != "done") ui.post { callEnding = false; showOrHideCall() }
        }.start()
    }

    /** From the gate (handed on to the main thread): Android Auto's full screen was refused, or let through. */
    private fun gateDecided(refused: Boolean, front: String?) {
        L.i("screen gate: Android Auto's full screen " + (if (refused) "refused" else "let through (asked for by hand)") +
            ", in front before: ${front ?: "?"} (asked about ${ScreenGate.asked.get()} screens so far, ${ScreenGate.refused.get()} refused)")
        if (!refused) return
        if (!callView) { callView = true; callToldAt = SystemClock.elapsedRealtime(); L.i("call: the home shows Android Auto for it; over other apps a notice") }
        showOrHideCall()
    }

    /** No call is on any more. */
    private fun endCalls(why: String) {
        if (callView || callNotice != null || calls.count > 0) L.i("call: $why")
        callView = false; calls.clear(); callEnding = false
        showOrHideCall()
    }

    private var callSlim = false                 // the notice as it is built now: the card, or the slim bar of a call that is on
    private var callEnding = false               // End call or Decline was pressed: until the stereo tells the call's next state
    private var callTimer: TextView? = null

    private fun removeCallNotice(say: String?) {
        val v = callNotice ?: return
        ui.removeCallbacks(callAgain)
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Throwable) {}
        callNotice = null; callLabel = null; callTitle = null; callSub = null; callTimer = null; callAnswer = null; callDecline = null; callEnd = null
        if (say != null) L.i(say)
    }

    /**
     * The call notice over other apps (not over the home, which shows Android Auto itself). While it rings or is
     * dialled: a card with the name, the number and Decline / Answer or End call. Once the call is on: a slim bar with
     * the name, the call's running time and End, for as long as it lasts (the owner, 19 Dec 2026, after the card had
     * left five seconds after the answer: the way to end the call went with it). A second call ringing during one
     * that is on: its card, with Answer only (see [callAction]); when it is gone, the first call's bar again.
     */
    private fun showOrHideCall() {
        val now = SystemClock.elapsedRealtime()
        val show = calls.show()
        // (a refusal before the stereo has told of the call: a plain card for up to ten seconds)
        val want = callView && !HomeActivity.showing && (show != null || (calls.count == 0 && now - callToldAt < 10_000))
        if (!want) { removeCallNotice("call notice gone"); return }
        val live = show?.kind == Calls.Kind.LIVE
        if (callNotice != null && callSlim != live) removeCallNotice(null)
        if (callNotice == null) {
            val u = resources.displayMetrics.widthPixels / 1280f
            fun px(x: Float) = (x * u).toInt()
            fun words(size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
                setTextColor(color); setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size * u); if (bold) typeface = Cluster.bold()
                gravity = Gravity.CENTER; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            }
            // a button large enough for a finger in a moving car
            fun button(text: String, fill: Int, ink: Int, size: Float, wide: Float, press: () -> Unit) = words(size, ink, true).apply {
                this.text = text; minWidth = px(wide); setPadding(px(18f), 0, px(18f), 0)
                background = android.graphics.drawable.GradientDrawable().apply { setColor(fill); cornerRadius = 16f * u }
                setOnClickListener { press() }
            }
            val wrap = WindowManager.LayoutParams.WRAP_CONTENT
            fun box(dir: Int, radius: Float) = android.widget.LinearLayout(this).apply {
                orientation = dir
                background = android.graphics.drawable.GradientDrawable().apply { setColor(0xE6101820.toInt()); cornerRadius = radius * u; setStroke(px(2f), Cluster.GREEN) }
                setOnClickListener { openHomeForCall() }          // anywhere but on a button: the home with Android Auto
            }
            val v = if (live) box(android.widget.LinearLayout.HORIZONTAL, 18f).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(px(20f), px(8f), px(10f), px(8f))
                callLabel = words(14f, Cluster.GREEN, true).apply { letterSpacing = 0.12f }.also { addView(it) }
                callTitle = words(22f, Color.WHITE, true).apply { maxWidth = px(380f) }.also { addView(it, android.widget.LinearLayout.LayoutParams(wrap, wrap).apply { leftMargin = px(16f) }) }
                callTimer = words(20f, 0xFFC9D6E0.toInt()).apply { minWidth = px(66f) }.also { addView(it, android.widget.LinearLayout.LayoutParams(wrap, wrap).apply { leftMargin = px(14f) }) }
                callEnd = button("End", Cluster.RED, Color.WHITE, 19f, 124f) { callAction(false, "End call") }.also { addView(it, android.widget.LinearLayout.LayoutParams(wrap, px(48f)).apply { leftMargin = px(18f) }) }
            } else box(android.widget.LinearLayout.VERTICAL, 22f).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(px(26f), px(12f), px(26f), px(16f)); minimumWidth = px(460f)
                callLabel = words(15f, Cluster.GREEN, true).apply { letterSpacing = 0.14f }.also { addView(it) }
                callTitle = words(34f, Color.WHITE, true).apply { maxWidth = px(620f) }.also { addView(it) }
                callSub = words(19f, 0xFFC9D6E0.toInt()).also { addView(it) }
                val row = android.widget.LinearLayout(context).apply { orientation = android.widget.LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
                val high = px(62f)
                callDecline = button("Decline", Cluster.RED, Color.WHITE, 22f, 190f) { callAction(false, "Decline") }.also { row.addView(it, android.widget.LinearLayout.LayoutParams(wrap, high).apply { rightMargin = px(18f) }) }
                callAnswer = button("Answer", Cluster.GREEN, 0xFF06140D.toInt(), 22f, 190f) { callAction(true, "Answer") }.also { row.addView(it, android.widget.LinearLayout.LayoutParams(wrap, high)) }
                callEnd = button("End call", Cluster.RED, Color.WHITE, 22f, 190f) { callAction(false, "End call") }.also { row.addView(it, android.widget.LinearLayout.LayoutParams(wrap, high)) }
                addView(row, android.widget.LinearLayout.LayoutParams(wrap, wrap).apply { topMargin = px(10f) })
            }
            // (touchable, unlike the door alert: only its own place, the rest of the screen stays the app's below)
            val lp = WindowManager.LayoutParams(wrap, wrap, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; lp.y = (10 * u).toInt()
            try { (getSystemService(WINDOW_SERVICE) as WindowManager).addView(v, lp); callNotice = v; callSlim = live; L.i(if (live) "call notice: the slim bar of a call that is on" else "call notice shown") }
            catch (e: Throwable) { L.e("call notice", e); callLabel = null; callTitle = null; callSub = null; callTimer = null; callAnswer = null; callDecline = null; callEnd = null; return }
        }
        val c = show?.call; val name = c?.name; val num = c?.num; val others = show?.others ?: 0
        if (callSlim) {
            callLabel?.text = (if (c?.state == Calls.HELD) "ON HOLD" else "ON CALL") + if (others > 0) "  +$others" else ""
            callTitle?.text = name ?: num ?: "Phone call"
            val sec = if (c == null || c.activeAt == 0L) 0L else (now - c.activeAt) / 1000
            callTimer?.text = "%d:%02d".format(sec / 60, sec % 60)
            callEnd?.text = if (callEnding) "Ending…" else "End"
        } else {
            val ringing = show?.kind == Calls.Kind.RINGING; val dialling = show?.kind == Calls.Kind.DIALLING
            val second = ringing && others > 0
            callLabel?.text = if (second) "SECOND CALL" else if (ringing) "INCOMING CALL" else if (dialling) "CALLING" else "PHONE CALL"
            // the name with the number under it; the number alone when it is not in the phone book; else just what it is
            callTitle?.text = name ?: num ?: if (ringing) "Incoming call" else if (dialling) "Calling…" else "Phone call"
            callSub?.text = if (name != null && num != null) num else if (second) "Answer holds your call · tap here for Android Auto" else "Tap here for Android Auto"
            callAnswer?.visibility = if (ringing && !callEnding) android.view.View.VISIBLE else android.view.View.GONE
            // (not with another call on: the telephone service's "end" would take that one)
            callDecline?.visibility = if (ringing && !second) android.view.View.VISIBLE else android.view.View.GONE
            callDecline?.text = if (callEnding) "Declining…" else "Decline"
            callEnd?.visibility = if (dialling) android.view.View.VISIBLE else android.view.View.GONE
            callEnd?.text = if (callEnding) "Ending…" else "End call"
        }
        callEnd?.alpha = if (callEnding) 0.6f else 1f; callDecline?.alpha = if (callEnding) 0.6f else 1f
        ui.removeCallbacks(callAgain); ui.postDelayed(callAgain, 1000)      // (its own clock: the line's tick does not run without the line; the bar's running time)
    }
    private val callAgain = Runnable { showOrHideCall() }

    private fun openHomeForCall() {
        L.i("call notice tapped: the home with Android Auto")
        openHome()
    }

    private fun openHome() {
        try { startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Throwable) { try { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Throwable) { L.e("call notice: the home", e) } }
    }

    /**
     * Android Auto's picture shape (see AaShape), every 10 s off the main thread: at a phone's connection the value it
     * was told is noted (before anything is written: on the first run after this change the phone still has the plain
     * one), and the value the setting "Android Auto fits the screen" asks for is kept written for the next connection.
     */
    @Volatile private var aaPhoneWas: Boolean? = null
    // Day or night to the phone through the stereo's receiver (AaNight.kt), every 10 s while a phone is connected (it
    // costs one message between two processes; the phone may not have asked for the sensor yet at the first ones).
    // What the receiver's side answers is logged when it changes.
    private var aaNightSaid: String? = null
    private val aaNightReply = object : android.os.ResultReceiver(Handler(android.os.Looper.getMainLooper())) {
        override fun onReceiveResult(code: Int, b: android.os.Bundle?) {
            val s = b?.getString("said") ?: return
            if (s != aaNightSaid) { aaNightSaid = s; L.i("android auto night: $s") }
        }
    }
    private fun tellAaNight() {
        try { startService(Intent(this, AaNight::class.java).putExtra("night", night).putExtra("reply", aaNightReply)) }
        catch (t: Throwable) { val s = "not started: ${t.javaClass.simpleName} ${t.message ?: ""}"; if (s != aaNightSaid) { aaNightSaid = s; L.i("android auto night: $s") } }
    }
    private var aaShapeSaid: String? = null
    /**
     * The shape is looked at three times a second from the app's start on, and put right at once. The stock Android Auto
     * app writes "1" when its service starts, which at the stereo's wake is some seconds after this app's start, and
     * the phone connects soon after: with a look only every 10 s the phone was at times told the plain shape first
     * (the owner, 19 Dec 2026: "showing wrong resolution at startup"; the log: shape written 17 s after the start,
     * the phone already connected). Reading the property costs next to nothing; all else only when it is not as wanted.
     */
    @Volatile private var shapeWatched = false
    private fun watchAaShape() {
        if (android.os.Process.myUid() != android.os.Process.SYSTEM_UID || shapeWatched) return
        shapeWatched = true
        Thread({
            try { keepAaShape() } catch (e: Throwable) { L.e("picture shape", e) }
            var round = 0
            var want = AaShape.PLAIN
            while (shapeWatched) {
                try {
                    // (what is wanted changes only with a setting: asked every 3 s, it is a call to the system)
                    if (round++ % 10 == 0) { val p = prefs(this); want = AaShape.wanted(p.getBoolean("aa_home", true) && HomeActivity.isOn(this), p.getBoolean("home_no_bar", true)) }
                    if (AaShape.read() != want) keepAaShape()
                } catch (_: Throwable) {}
                try { Thread.sleep(300) } catch (_: InterruptedException) { break }
            }
        }, "aa-shape").start()
    }
    /** At once (the home saw a phone connect): not to wait for the next 10 s round. */
    fun shapeNow() { Thread { try { keepAaShape() } catch (e: Throwable) { L.e("picture shape", e) } }.start() }
    @Synchronized private fun keepAaShape() {
        if (android.os.Process.myUid() != android.os.Process.SYSTEM_UID) return
        val p = prefs(this)
        val connected = try { AaShape.phoneConnected(this) } catch (_: Throwable) { null }
        val now = AaShape.read()
        // (fitted while this app is the home and shows Android Auto in it; the plain shape back when either is switched off)
        val want = AaShape.wanted(p.getBoolean("aa_home", true) && HomeActivity.isOn(this), p.getBoolean("home_no_bar", true))
        // A phone found connected at this app's first look, with the property not as this app keeps it: the receiver
        // has started anew since (it writes "1" at its start) and the phone connected before the shape was written back,
        // so this connection has the shape the property holds now. Seen 19 Dec 2026 at an install with "Android Auto's
        // day and night by the car" on (the install then restarts the receiver too): a 16:9 picture stretched to 650 high.
        if (connected == true && aaPhoneWas != true && (aaPhoneWas == false || !p.contains("aa_session_ratio") || now != want)) {
            val r = now?.toFloatOrNull()?.takeIf { it in 0.3f..3f } ?: 1f
            aaSessionRatio = r; p.edit().putFloat("aa_session_ratio", r).apply()
            L.i("android auto: this connection's picture shape is %.3f (the picture is right %d high at %d wide)".format(r, AaShape.heightFor(AaShape.W, r), AaShape.W))
        }
        aaPhoneWas = connected
        if (connected == true && p.getBoolean("aa_night", false)) tellAaNight()
        if (now != want) {
            val why = AaShape.write(want)
            val say = if (why == null) "android auto: picture shape written: $want (was ${now ?: "not set"}); the phone is told at its next connection" else "android auto: picture shape could not be written: $why"
            if (say != aaShapeSaid) { aaShapeSaid = say; L.i(say) }
        }
    }

    /** The gate as the setting "Calls leave the screen alone" wants it (only as part of the system: the hook is closed to others). */
    private fun applyGate() {
        val want = prefs(this).getBoolean("call_gate", true) && replay == null
        ScreenGate.rule.on = want
        if (android.os.Process.myUid() != android.os.Process.SYSTEM_UID) return
        if (want && !ScreenGate.registered) { ScreenGate.onDecision = { r, f -> ui.post { gateDecided(r, f) } }; L.i(ScreenGate.register()) }
        else if (!want && ScreenGate.registered) L.i(ScreenGate.unregister())
    }

    // --- the climate display: a line at the bottom for a few seconds whenever the climate control changes;
    // like the door alert it stays away in front of the bird view
    private var climateView: ClimateView? = null
    private var climateSeen = false
    private var climateBefore: Car.Climate? = null           // the climate before the last change: the pop-up marks what changed
    private val hideClimate = Runnable {
        val v = climateView ?: return@Runnable
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(v) } catch (_: Throwable) {}
        climateView = null
    }

    private fun showClimate(before: Car.Climate? = null) {
        val now = car.climate ?: return
        // over the bird view as well (the owner's word, 17 Dec 2026): unlike the door alert it stays for three seconds
        // only and tells what the bird view does not
        if (!prefs(this).getBoolean("climate", true) || HomeActivity.showing) return
        val v = climateView ?: ClimateView(this).apply {
            val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; lp.y = 90
            try { (getSystemService(WINDOW_SERVICE) as WindowManager).addView(this, lp); climateView = this } catch (e: Throwable) { L.e("climate display", e) }
        }
        v.plain = !prefs(this).getBoolean("climate_bar", true)            // the bar behind the row, or the icons alone
        v.barAlpha = prefs(this).getFloat("popup_alpha", 0.5f)
        v.setShadow()
        if (v.climate == null && before != null) v.climate = before     // a new row: what was, so that the change is marked
        v.climate = now
        ui.removeCallbacks(hideClimate); ui.postDelayed(hideClimate, 3500)
    }

    // --- recording the line: the bytes as they come, and beside them a list "byte place, clock time" every 5 s
    private fun recordBytes(b: ByteArray, n: Int) {
        try {
            if (recordedBytes >= MAX_RECORDED) { if (record != null) { L.i("recording stopped: ${MAX_RECORDED / 1024 / 1024} MB reached"); closeRecording() }; return }
            if (record == null) {
                val dir = File(getExternalFilesDir(null), "recordings"); dir.mkdirs()
                recordedBytes = dir.listFiles()?.sumOf { it.length() } ?: 0L
                if (recordedBytes >= MAX_RECORDED) return
                val name = "CL_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                record = FileOutputStream(File(dir, "$name.bin")); index = FileOutputStream(File(dir, "$name.idx"))
                recordingTo = "$name.bin"; fileBytes = 0; indexAt = 0
                L.i("recording the adapter's line into $name.bin")
            }
            val now = System.currentTimeMillis()
            if (now - indexAt >= 5000) { indexAt = now; index?.write("$fileBytes,$now\n".toByteArray()) }
            record?.write(b, 0, n); fileBytes += n; recordedBytes += n
        } catch (e: Throwable) { L.e("recording", e); closeRecording() }
    }
    private var fileBytes = 0L

    private fun closeRecording() {
        if (record == null) return
        try { record?.close(); index?.close() } catch (_: Exception) {}
        record = null; index = null
        L.i("recording closed: $recordingTo, $fileBytes bytes")
        recordingTo = null
    }
}

/** Starts the service when the stereo starts or wakes. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        try { ctx.startService(Intent(ctx, LinkService::class.java)) } catch (e: Exception) { L.i("not started at ${intent.action}: $e") }
    }
}
