package com.rcc.birdview

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The full screen: bird view and one camera's view (or the 3D view) with guide lines; five large buttons that hide
 * themselves; and, when asked for, the player for recordings (Player.kt). The settings are a screen of their own
 * (SettingsActivity). Layout and behaviour as in the pictures the owner agreed to on 16 Dec 2026.
 *
 * Choosing a view: a tap beside the car's picture in the bird view shows that side's camera (ahead of it the front
 * camera, behind it the rear, left and right the mirrors'); a tap on the car itself goes back to "by itself"
 * (rear in reverse, a side with its indicator, else the rear view).
 *
 * It is only a front: the cameras, the drawing, the recording and the ground memory belong to the engine
 * (Engine.kt), which EngineService keeps running as long as something needs it. This screen hands the engine a
 * surface to draw on while it shows, and takes it back when it goes.
 *
 * Start options (adb shell am start -n com.rcc.birdview/.MainActivity ...):
 *   --es camera 12          which camera id to open (12 = the four cameras on the Tiago EV's stereo)
 *   --es size 1920x1080     picture size to ask for (largest by default)
 *   --es play /path/file    play a recording in place of the camera
 *   --ez keepstock true     leave the stock app alone (the cameras are then refused on the stereo)
 *   --ez raw true           start with the plain four-camera picture
 *   --es view front         start with the front view; --es view 3d with the 3D view (--ef turn 120 --ef height 30 --ef distance 7500)
 *   --ez save true          save one picture as soon as the camera runs
 *   --ez car false          start with the car's picture off (outline only)
 *   --ez keep false         do not keep the ground memory for next time, and do not take a kept one back
 *   --ez fill false         do not fill the ground no camera sees from memory
 *   --ez sides false        do not switch to a side view when an indicator is on
 *   --es doors 40           pretend open doors until the car says otherwise (hex: 40 front right, 80 front left, 10 rear right, 20 rear left, 08 boot; add them up)
 *   --es indicator 2        pretend an indicator is on until the car says otherwise (1 right, 2 left)
 *   --ez even false         do not even out the cameras' brightness
 *   --ez record false       do not record (by default it records while the cameras run, as last chosen with the button)
 *   --ez info false         start without the status text
 *   --es recdir /path       use this folder as "the external disk" for recordings; --ei segment 5 (seconds a file); --ei disklimit 60 (MB kept there)
 * While it runs, signals can be pretended with a broadcast: see EngineService.
 */
class MainActivity : Activity() {
    private lateinit var overlay: OverlayView
    private lateinit var root: FrameLayout
    private lateinit var pane: FrameLayout
    private lateinit var rail: LinearLayout
    private lateinit var btnAll: IconButton
    private lateinit var btnKeep: IconButton
    private lateinit var note: TextView
    private var manualView: String? = null     // "front", "rear", "left", "right" chosen by a tap; null: by itself
    private var want3d = false
    private var sideOnIndicator = true
    private var lingerMs = 0L                  // how long a side view stays after its indicator has gone off
    private var lastSide: String? = null; private var sideUntil = 0L
    private var openedByReverse = false        // opened by reverse gear: closes itself after reverse is left
    private var reverseOffSince = 0L
    // "auto" view while manoeuvring (the owner's idea, 17 Dec 2026): once the car has been in reverse with this screen
    // showing, D or S (or rolling forwards) shows the front camera and R the rear one again; N keeps what shows.
    private var reversedHere = false
    private var ahead = false
    private var fastSince = 0L
    private var saveWhenRunning = false
    private var ticks = 0
    private var started = false
    private var railUntil = 0L
    private var noteUntil = 0L
    private var keptUntil = 0L
    private var fastTicks = 0
    private var player: PlayerPanel? = null
    private val forced = HashSet<String>()     // settings given as start options: they hold for this start
    private val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private val renderer get() = Engine.renderer
    private val signals get() = Engine.signals
    private fun dir(name: String) = File(Engine.home, name).also { it.mkdirs() }
    private fun px(v: Int) = Ui.px(this, v)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try { startService(Intent(this, EngineService::class.java)) } catch (e: Exception) { }
        try { startService(Intent(this, ReverseService::class.java)) } catch (e: Exception) { }
        Engine.init(this)
        val pack = Engine.pack

        run {
        // start options, for trying things on a virtual device. This screen is the app's launcher entry, which any app may
        // start: as part of the system (on the stereo) none of them is taken, or an ordinary app could stop the
        // recording, have recordings deleted ("disklimit") or put a file in the cameras' place ("play").
        val intent = if (android.os.Process.myUid() == android.os.Process.SYSTEM_UID) Intent() else intent
        if (!Engine.playing) intent.getStringExtra("play").let { Engine.play = it }
        Engine.cameraId = intent.getStringExtra("camera") ?: "12"
        Engine.wantSize = intent.getStringExtra("size")?.split("x")?.let { p -> val w = p.getOrNull(0)?.toIntOrNull(); val h = p.getOrNull(1)?.toIntOrNull(); if (w != null && h != null) Size(w, h) else null }
        Engine.keepStock = intent.getBooleanExtra("keepstock", false)
        EngineService.recordOverride = if (intent.hasExtra("record")) intent.getBooleanExtra("record", true) else null
        renderer.raw = intent.getBooleanExtra("raw", false)
        for (k in listOf("even", "fill", "sides", "car", "info")) if (intent.hasExtra(k)) forced.add(k)
        if ("even" in forced) renderer.evenOut = intent.getBooleanExtra("even", true)
        if ("fill" in forced) renderer.fillOn = intent.getBooleanExtra("fill", true)
        if ("car" in forced) renderer.carOpacity = if (intent.getBooleanExtra("car", true)) 1f else 0f
        if ("sides" in forced) sideOnIndicator = intent.getBooleanExtra("sides", true)
        if (!Engine.playing) renderer.keepFill = intent.getBooleanExtra("keep", true)
        intent.getStringExtra("doors")?.let { signals.doors = it.toIntOrNull(16) ?: 0 }
        intent.getStringExtra("indicator")?.let { signals.indicator = it.toIntOrNull() ?: 0 }
        when (intent.getStringExtra("view")) { "front" -> manualView = "front"; "left" -> manualView = "left"; "right" -> manualView = "right"; "3d" -> want3d = true }
        renderer.scene?.let { sc -> sc.turn = intent.getFloatExtra("turn", 0f); sc.height = intent.getFloatExtra("height", 35f); sc.distance = intent.getFloatExtra("distance", 7500f) }
        saveWhenRunning = intent.getBooleanExtra("save", false)
        // for trying the turning over of recordings: another folder as "the disk", short files, a small limit
        intent.getStringExtra("recdir")?.let { Engine.useDisk(it) }
        if (intent.hasExtra("segment")) Engine.recorder.segmentUs = intent.getIntExtra("segment", 60) * 1_000_000L
        if (intent.hasExtra("disklimit")) Engine.recorder.diskLimitBytes = intent.getIntExtra("disklimit", 0) * 1_000_000L
        }
        openedByReverse = intent.getBooleanExtra("reverse", false)
        reversedHere = false; ahead = false; fastSince = 0L
        if (openedByReverse) L.i("screen opened by reverse gear") else L.i("screen opened")
        if (Engine.play == null && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)

        // the picture: the engine draws on this surface while it exists
        val sv = SurfaceView(this)
        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hh: Int) { Engine.setMain(h.surface, w, hh) }
            override fun surfaceDestroyed(h: SurfaceHolder) { Engine.setMain(null, 0, 0) }
        })
        // A short touch is a tap (choose a view in the bird view; bring the buttons back). In the 3D view a finger
        // moved across the picture turns the point of view around the car; two fingers bring it nearer or further.
        var lastX = 0f; var lastY = 0f; var lastSpan = 0f
        var downX = 0f; var downY = 0f; var downAt = 0L; var moved = false
        sv.setOnTouchListener { _, e ->
            val sc = renderer.scene
            val orbit = sc != null && renderer.mode3d && !renderer.raw
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lastX = e.x; lastY = e.y; lastSpan = 0f; downX = e.x; downY = e.y; downAt = SystemClock.elapsedRealtime(); moved = false }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> { lastSpan = 0f; moved = true }
                MotionEvent.ACTION_MOVE -> {
                    if (Math.hypot((e.x - downX).toDouble(), (e.y - downY).toDouble()) > px(16)) moved = true
                    if (orbit && moved) {
                        openedByReverse = false
                        if (e.pointerCount >= 2) {
                            val span = Math.hypot((e.getX(0) - e.getX(1)).toDouble(), (e.getY(0) - e.getY(1)).toDouble()).toFloat()
                            if (lastSpan > 0f && span > 0f) sc!!.distance = (sc.distance * lastSpan / span).coerceIn(5000f, 12000f)
                            lastSpan = span
                        } else if (lastSpan == 0f) {
                            sc!!.turn = (sc.turn - (e.x - lastX) * 0.35f) % 360f
                            sc.height = (sc.height + (e.y - lastY) * 0.25f).coerceIn(15f, 90f)
                        }
                        Engine.requestRender()
                    }
                    lastX = e.x; lastY = e.y
                }
                MotionEvent.ACTION_UP -> if (!moved && SystemClock.elapsedRealtime() - downAt < 600) tap(e.x * 1280f / Math.max(1, sv.width), e.y * 720f / Math.max(1, sv.height))
            }
            true
        }

        overlay = OverlayView(this, pack, signals)
        overlay.raw = renderer.raw
        overlay.scene = renderer.scene
        overlay.status = {
            (if (Engine.recorder.active) "REC %d:%02d  ".format((SystemClock.elapsedRealtime() - Engine.recorder.startedAt) / 60000, (SystemClock.elapsedRealtime() - Engine.recorder.startedAt) / 1000 % 60)
                else if (Engine.recorder.problem.isNotEmpty()) "not recording (${Engine.recorder.problem})  " else "") +
            "${Engine.source.state}   %.0f pictures/s   work %.0f + drawing %.0f ms".format(renderer.fps, renderer.drawMs, renderer.screenMs) +
                (if (signals.bound) "   car service on" else "   car service off")
        }
        overlay.railShown = { rail.visibility == View.VISIBLE }
        overlay.mark = {
            if (Engine.playing) "Recording paused"
            else if (Engine.recorder.active) { val s = (SystemClock.elapsedRealtime() - Engine.recorder.startedAt) / 1000; "REC %d:%02d".format(s / 60, s % 60) }
            else ""
        }

        pane = FrameLayout(this)
        pane.addView(sv)
        pane.addView(overlay)

        // the four buttons on the right edge: they go after a few seconds, and a tap on the picture brings them back
        // (the views are chosen on the bird view itself, the 3D view by a tap on the car: see `tap`)
        rail = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun big(icon: Int, caption: String, act: (IconButton) -> Unit) = IconButton(this, icon, caption).apply {
            setOnClickListener { openedByReverse = false; showRail(); act(this) }
            rail.addView(this, LinearLayout.LayoutParams(px(96), px(96)).apply { bottomMargin = px(14) })
        }
        btnAll = big(IconButton.GRID, "all four") { renderer.raw = !renderer.raw; overlay.raw = renderer.raw; Engine.requestRender() }
        // keeps what is being recorded now and the file before it from the turning over (CCTV-like) of the recordings
        btnKeep = big(IconButton.STAR, "keep") {
            if (Engine.recorder.active) { L.i(Engine.recorder.star()); keptUntil = SystemClock.elapsedRealtime() + 2500; say("The last two minutes are kept") }
            else say("Not recording now: nothing to keep")
        }
        big(IconButton.PLAY, "recordings") { openPlayer() }
        big(IconButton.GEAR, "settings") { startActivity(Intent(this, SettingsActivity::class.java)) }

        note = Ui.text(this, "", 20f).apply { background = Rounded(0xCC000000.toInt(), px(16).toFloat()); setPadding(px(18), px(10), px(18), px(10)); visibility = View.GONE }

        root = FrameLayout(this)
        root.setBackgroundColor(0xFF0B0D10.toInt())
        root.addView(pane)
        root.addView(rail, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = px(14); topMargin = px(7) })
        root.addView(note, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = px(60) })
        setContentView(root)
        root.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        applySettings()
        showRail()
        root.post(tick)
    }

    /** What the settings page holds, taken up (again when coming back from it). A start option holds over it. */
    private fun applySettings() {
        val p = Engine.prefs
        if ("even" !in forced) renderer.evenOut = p.getBoolean("even", true)
        if ("fill" !in forced) renderer.fillOn = p.getBoolean("fill", true)
        renderer.fillLit = if (intent.hasExtra("lit")) intent.getBooleanExtra("lit", true) else p.getBoolean("fill_lit", true)
        renderer.foldMode = if (intent.hasExtra("mirrors")) intent.getIntExtra("mirrors", 0) else p.getInt("mirrors", 0)
        if ("car" !in forced) renderer.carOpacity = if (p.getBoolean("car_shown", true)) 1f else 0f
        renderer.carAuto = p.getBoolean("car_auto", true)
        if ("sides" !in forced) sideOnIndicator = p.getBoolean("sides", true)
        overlay.showInfo = if ("info" in forced) intent.getBooleanExtra("info", false) else p.getBoolean("info", false)
        lingerMs = p.getInt("side_linger_s", 0) * 1000L
        Engine.requestRender()
    }

    private fun showRail() { if (player == null) { rail.visibility = View.VISIBLE; railUntil = SystemClock.elapsedRealtime() + 5000 } }

    /** A line of words at the bottom for a moment. */
    fun say(s: String) { note.text = s; note.visibility = View.VISIBLE; noteUntil = SystemClock.elapsedRealtime() + 2800 }

    /** "auto" (by itself), "front", "rear", "left", "right", "both" (the two sides side by side) or "3d". */
    fun chooseView(v: String) {
        when (v) {
            "3d" -> { if (renderer.scene != null) { want3d = true; manualView = null } }
            "auto" -> { want3d = false; manualView = null }
            else -> { want3d = false; manualView = v }
        }
        if (renderer.raw) { renderer.raw = false; overlay.raw = false }
        Engine.requestRender()
    }

    fun viewChoice(): String = if (want3d) "3d" else manualView ?: "auto"

    /** A tap on the picture, in the 1280 x 720 the screen is laid out for. */
    private fun tap(x: Float, y: Float) {
        val p = Engine.pack
        if (p != null && !renderer.raw && x < p.left) {
            val c = p.topPixel(0.0, 0.0) ?: floatArrayOf(p.left / 2f, 360f)
            val u = (x - c[0]) / ((p.carWidth / 2 / p.mmPerPx).toFloat() + 20f)
            val v = (y - c[1]) / ((p.carLength / 2 / p.mmPerPx).toFloat() + 20f)
            // On the car: the 3D view. Around it: that side's view. A second tap on what is chosen undoes the choice
            // (back to "by itself"). Left and right both tapped: the two side by side; a tap on one of them then
            // leaves the other.
            val zone = if (Math.abs(u) < 1f && Math.abs(v) < 1f) "3d" else if (Math.abs(u) > Math.abs(v)) (if (u < 0) "left" else "right") else (if (v < 0) "front" else "rear")
            val now = viewChoice()
            chooseView(when {
                zone == "3d" || zone == "front" || zone == "rear" -> if (now == zone) "auto" else zone
                now == "both" -> if (zone == "left") "right" else "left"
                now == zone -> "auto"
                now == "left" || now == "right" -> "both"
                else -> zone
            })
            openedByReverse = false
        }
        showRail()
    }

    // ---- the player ---------------------------------------------------------------------------------------------

    private fun openPlayer() {
        if (player != null) return
        if (EngineService.reverse) { say("Not while reversing"); return }
        // only while the car stands (the GPS alone is not believed: it wanders indoors; see EngineService)
        val k = signals.kmh
        val standing = (renderer.fill?.standing ?: 0) >= 20 || signals.handbrake
        if (!k.isNaN() && k > 8f && !standing) { say("Recordings can be watched while the car stands"); return }
        val p = Engine.prefs
        if (!Engine.recorder.active || p.getBoolean("player_notice_off", false)) { enterPlayer(); return }
        Ask.show(root, "Recording will pause", "While you watch recordings, the recorder is paused, as on a dashboard camera. It starts again by itself when you close the player.",
            "Don't show this again", "Watch") { ticked -> if (ticked) p.edit().putBoolean("player_notice_off", true).apply(); enterPlayer() }
    }

    private fun enterPlayer() {
        if (player != null || root.width == 0) return
        L.i("player opened")
        rail.visibility = View.GONE
        overlay.markColor = Ui.AMBER
        manualView = null; want3d = false; openedByReverse = false; fastTicks = 0; reversedHere = false; ahead = false
        player = PlayerPanel(this, root, pane)
    }

    fun closePlayer(why: String) {
        val pl = player ?: return
        player = null
        pl.close()
        Engine.endPlayback()
        overlay.markColor = Ui.RED
        manualView = null; want3d = false
        L.i("player left: $why")
        showRail()
    }

    override fun onBackPressed() { if (player != null) closePlayer("back") else super.onBackPressed() }

    // which way to look, ten times a second: reverse gear decides when the car says so, then an indicator, else the choice made by a tap
    private val tick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            val now = SystemClock.elapsedRealtime()
            // the car's real reverse gear ends the player at once: the rear view is wanted
            if (player != null && EngineService.reverse) closePlayer("reverse engaged")
            // ... and so does driving off (15 km/h for three seconds; the GPS alone could not be told from a standing car indoors any sooner)
            if (player != null) { val k = signals.kmh; fastTicks = if (!k.isNaN() && k > 15f && !signals.handbrake) fastTicks + 1 else 0; if (fastTicks > 30) { closePlayer("the car is moving"); say("The player closes while driving") } }
            val playing = Engine.playing
            val rev = if (playing) signals.vReverse else EngineService.reverse
            // Opened by reverse gear: after reverse is left, look ahead for a few seconds (pulling forward in a
            // manoeuvre), then close. Any choice made by hand makes the screen the owner's own and it stays.
            // (With the car's wheels heard: while it creeps forwards the manoeuvre is still on and the screen stays; it
            // closes that long after the car has stopped, or two seconds after it has passed 10 km/h and is driving off.)
            val creep = signals.wheelKmh
            if (openedByReverse && started && !playing) {
                if (rev) { reverseOffSince = 0L; fastSince = 0L }
                else {
                    if (!creep.isNaN() && creep >= 10f) { if (fastSince == 0L) fastSince = now } else fastSince = 0L
                    if (reverseOffSince == 0L || (!creep.isNaN() && creep >= 0.5f && creep < 10f)) reverseOffSince = now
                    else if (now - reverseOffSince > Reverse.LINGER_MS || (fastSince != 0L && now - fastSince > 2000)) {
                        L.i(if (fastSince != 0L && now - fastSince > 2000) "reverse left and the car drives off: closing the screen" else "reverse left: closing the screen")
                        openedByReverse = false; finish()
                    }
                }
            }
            if (started && !playing) {
                if (rev) { reversedHere = true; if (ahead) { ahead = false; L.i("reverse again: the rear view") } }
                else if (reversedHere && !ahead) {
                    val sel = signals.selector
                    if (sel == 'D' || sel == 'S' || (!creep.isNaN() && creep >= 1f)) {
                        ahead = true
                        L.i("reverse left, " + (if (sel == 'D' || sel == 'S') "selector in $sel" else "the car rolls forwards") + ": the front view")
                    }
                }
            }
            // While one indicator is on, that side's view (the car reports 1 = right, 2 = left, 4 = hazard lights,
            // about a second after the first flash), and for as long after as the settings say. Reverse gear comes
            // first; hazard lights change nothing.
            val ind = signals.vIndicator
            var side = if (rev || !sideOnIndicator) null else if (ind == 1) "right" else if (ind == 2) "left" else null
            if (side != null) { if (lastSide != side) L.i("indicator $side: showing that side"); lastSide = side; sideUntil = now + lingerMs }
            else if (lastSide != null && !rev && sideOnIndicator && now < sideUntil) side = lastSide
            else lastSide = null
            // the hazard lights, with nothing chosen: the two sides side by side
            val hazard = ind == 4 && manualView == null && !want3d && !rev && side == null && sideOnIndicator
            val name = if (rev) "rear" else side ?: (if (hazard) "both" else null) ?: manualView ?: if (openedByReverse || ahead) "front" else "rear"
            val three = want3d && !rev && side == null     // reverse gear always shows the rear view
            overlay.side = if (name == "left" || name == "right") name else null
            overlay.both = name == "both" && !three
            overlay.direction = if (three) 1 else if (name == "front" || name == "both") 1 else -1          // the 3D view shows the lines ahead
            if (renderer.mode3d != three) { renderer.mode3d = three; overlay.mode3d = three; Engine.requestRender() }
            if (renderer.viewName != name) { renderer.viewName = name; Engine.requestRender() }
            renderer.sourceW = Engine.source.size.width; renderer.sourceH = Engine.source.size.height
            btnAll.on = renderer.raw; btnKeep.on = now < keptUntil
            if (rail.visibility == View.VISIBLE && now > railUntil) rail.visibility = View.GONE
            if (note.visibility == View.VISIBLE && now > noteUntil) note.visibility = View.GONE
            if (saveWhenRunning && renderer.frames > 25) { saveWhenRunning = false; savePicture() }
            // too hot (see EngineService): this screen closes and says why; in reverse it is never closed for that
            if (EngineService.standDown && started && !playing) {
                L.i("heat: closing the screen")
                android.widget.Toast.makeText(applicationContext, "The stereo is hot (%.0f °C). The bird view rests until it has cooled; in reverse it still comes up.".format(EngineService.cpuC), android.widget.Toast.LENGTH_LONG).show()
                openedByReverse = false; finish(); return
            }
            if (++ticks % 100 == 0 && started) {
                L.i("%s: %.1f pictures/s arriving, work %.1f ms + drawing %.1f ms, processor %.0f °C, %s%s".format(
                    if (renderer.raw) "all cameras" else if (renderer.mode3d) "3D view" else "bird view", renderer.fps, renderer.drawMs, renderer.screenMs, EngineService.cpuC, Engine.source.state,
                    if (Engine.recorder.active) ", recording ${Engine.recorder.fileName} (${Engine.recorder.written} pictures)" else ""))
                if (renderer.fillOn && !renderer.raw) renderer.fill?.let { f -> if (f.ready) L.i("ground memory ${if (f.resting) "resting while the car stands" else if (f.byWheels) "by the wheels (%.1f km/h)".format(Engine.signals.wheelKmh) else "by the pictures"}, ${Math.round(f.covered * 100)} in 100 known under the car: agreement %.2f, %.0f mm a picture, standing for ${f.standing} measurements in a row, painting paused ${f.swayHolds} times for the body's sway; fill colour x${"%.2f/%.2f/%.2f".format(f.fillGain[0], f.fillGain[1], f.fillGain[2])} (R/G/B); pictures ${Math.round(f.pictureAgeMs)} ms old${if (f.useCameraTime) "" else " (camera time not used)"}; ${if (f.bySettled) "painted at the settled place ${f.settledPainted} times (waited %.0f ms, ${f.settledDropped} given up); ".format(f.settledWaitMs) else "painted at once; "}of the work: recording %.1f ms, ground picture %.1f (drawing and asking %.1f), movement %.1f (%.1f on its own thread, %d steps), painting %.1f".format(f.agree, f.moved, renderer.recMs, f.msSheet, f.msAsk, f.msEgo, f.msMeasure, f.steps, f.msPaint)) }
                if (ticks % 300 == 0 && renderer.evenOut) renderer.meter?.let { m ->
                    if (!renderer.foldScore.isNaN()) L.i("mirrors: %s (the picture reads %.2f; under 0.04 out, over 0.085 folded)".format(if (renderer.folded) "folded" else "out", renderer.foldScore))
                    L.i("light factors front %.2f %.2f %.2f, right %.2f %.2f %.2f, rear %.2f %.2f %.2f, left %.2f %.2f %.2f (overlaps used %d of 4)".format(
                        m.gain[0], m.gain[1], m.gain[2], m.gain[3], m.gain[4], m.gain[5], m.gain[6], m.gain[7], m.gain[8], m.gain[9], m.gain[10], m.gain[11], m.used))
                }
            }
            root.postDelayed(this, 100)
        }
    }

    private fun savePicture() {
        val f = File(dir("captures"), "cameras_${stamp.format(Date())}.jpg")
        L.i("saving ${f.name} (steering ${signals.steeringRaw}, flags ${signals.flags})")
        renderer.sourceW = Engine.source.size.width; renderer.sourceH = Engine.source.size.height
        renderer.capture = f
        Engine.requestRender()
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        // reverse engaged while the screen is already there: it switches to the rear view by itself (and leaves the player)
        if (i.getBooleanExtra("reverse", false) && player != null) closePlayer("reverse engaged")
    }

    /** Tells CAN Link every 2 s that this screen is showing: its door alert stays away in front of the bird view. */
    private val showing = object : Runnable {
        override fun run() { try { sendBroadcast(Intent("com.rcc.birdview.SHOWING").putExtra("on", true)) } catch (_: Exception) {}; window.decorView.postDelayed(this, 2000) }
    }
    override fun onResume() { super.onResume(); applySettings(); window.decorView.removeCallbacks(showing); window.decorView.post(showing) }
    override fun onPause() {
        window.decorView.removeCallbacks(showing)
        try { sendBroadcast(Intent("com.rcc.birdview.SHOWING").putExtra("on", false)) } catch (_: Exception) {}
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        started = true
        EngineService.mainVisible = true
        EngineService.screen(true)
        try { startService(Intent(this, EngineService::class.java)) } catch (e: Exception) { }
    }

    override fun onStop() {
        if (player != null) closePlayer("the screen was left")
        started = false
        EngineService.mainVisible = false
        EngineService.screen(false)
        L.i("screen left")
        super.onStop()
    }
}
