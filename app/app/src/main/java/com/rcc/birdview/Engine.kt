package com.rcc.birdview

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Size
import android.view.Surface
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The part of the app that works whether or not anything is on the screen: the cameras, the drawing context, the
 * recording, the measuring of the car's movement and the ground memory. One per process, kept by EngineService.
 *
 * Screens come and go: the full screen (MainActivity) and the small floating window each hand over a surface to
 * draw on, and take it back. With no surface the pictures are still taken in, recorded and remembered.
 *
 * Whether it is running (cameras open) is decided by EngineService: while a screen of ours is showing, while
 * reversing, or all the time ("always on", the final stage, where this app has the cameras in place of the stock app).
 */
object Engine {
    /**
     * A metre by the wheels is this much in the bird view: laying one picture onto a later one by the wheels' movement
     * fitted best at 1.03 (1.026 to 1.067; sim, first drive of 17 Dec 2026, ground close to the car only). Tyre size
     * and camera heights can each explain a few per cent; a taped distance in the open would settle it.
     */
    const val WHEELS_TO_GROUND = 1.03
    lateinit var app: Context; private set
    var pack: Pack? = null; private set
    lateinit var signals: CarSignals; private set
    lateinit var source: CameraSource; private set
    lateinit var recorder: Recorder; private set
    lateinit var renderer: BirdRenderer; private set
    lateinit var home: File; private set
    lateinit var prefs: SharedPreferences; private set
    @Volatile var ready = false; private set       // set up (tables read, drawing context made)
    @Volatile var running = false; private set     // the cameras are wanted open
    @Volatile var miniView = "rear"                // which camera's view the floating window shows
    // how the cameras are opened (start options of the screen, for trying things)
    @Volatile var play: String? = null
    @Volatile var cameraId = "12"
    @Volatile var wantSize: Size? = null
    @Volatile var keepStock = false                // leave the stock app alone (then the cameras are refused on the stereo)

    // The threads a camera picture passes through run ahead of ordinary work (-10, as Android gives the app in front):
    // with the stereo's home screen showing, its launcher, widgets, radio and music take 2.7 of the 4 processor cores
    // (measured 16 Dec 2026), and the recording made behind it fell to 18-22 pictures a second.
    private val thread = HandlerThread("engine", -10)
    private lateinit var gl: Handler
    private val ui = Handler(Looper.getMainLooper())
    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var cfg: EGLConfig? = null
    private var none: EGLSurface = EGL14.EGL_NO_SURFACE      // a tiny surface to be current when no screen is attached
    private var main: EGLSurface? = null; private var mainW = 0; private var mainH = 0
    private var mini: EGLSurface? = null; private var miniW = 0; private var miniH = 0
    private var texture: SurfaceTexture? = null
    @Volatile private var camerasFree = false
    @Volatile private var taking = false
    private var tries = 0
    private val token = Binder()

    private fun dir(name: String) = File(home, name).also { it.mkdirs() }

    /** Sets everything up once; safe to call again. On the main thread. */
    @Synchronized
    fun init(c: Context) {
        if (ready) return
        app = c.applicationContext
        home = Pack.home(app)
        L.file = File(home, "log.txt")
        L.i("---- Bird view ${app.packageManager.getPackageInfo(app.packageName, 0).versionName}: engine starting, files in $home, user id ${android.os.Process.myUid()}")
        // The data (PackStore): a package that carries data makes it a set once; a set waiting in the staging folder is
        // taken in (checked file by file; the set in use stays until the new one is whole); then the set in use is
        // read, else the data built into the package.
        val store = PackStore(File(app.filesDir, "pack"))
        try {
            if (app.assets.list("pack")?.contains(PackStore.LIST) == true)
                store.seed(app.assets.open("pack/" + PackStore.LIST).use { String(it.readBytes()) }) { app.assets.open("pack/$it") }?.let { L.i("data: $it") }
        } catch (e: Throwable) { L.e("data: the package's own data", e) }
        try { store.takeIn(File(home, "pack_in"))?.let { L.i("data: $it") } } catch (e: Throwable) { L.e("data: taking in the staged set", e) }
        val setDir = try { store.current { L.i("data: $it") } } catch (e: Throwable) { L.e("data: looking for the set in use", e); null }
        try { pack = Pack(app, setDir); L.i("tables: ${pack!!.source}, calibration ${pack!!.info.optString("calibration")}"); pack!!.info.optString("car_picture").let { if (it.isNotEmpty()) L.i("car picture: $it") } }
        catch (e: Throwable) { if (e.message == Pack.NO_DATA) L.i("tables: " + Pack.NO_DATA) else L.e("tables could not be read", e) }
        // (for the tools that send a new set: the list of the one in use, so that only changed files are sent)
        try { File(home, "pack_current.txt").writeText(setDir?.let { File(it, PackStore.LIST).readText() } ?: "built in\n") } catch (_: Throwable) {}
        prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        // the steering's straight-ahead number, if the owner has set it on the car (settings, "Steering is straight now")
        if (prefs.contains("steer_centre")) pack?.let { it.steerCentre = prefs.getFloat("steer_centre", it.steerCentre.toFloat()).toDouble() }
        signals = CarSignals(app)
        pack?.let { p -> signals.odo = WheelOdo(p.wheelbase, -p.rearAxleX).also { it.scale = WHEELS_TO_GROUND } }
        signals.start()
        source = CameraSource(app)
        recorder = Recorder(dir("recordings"), signals)
        useDisk(null)
        renderer = BirdRenderer(pack, recorder) { st -> ui.post { texture = st; openSource() } }
        renderer.record = prefs.getBoolean("record", true)
        renderer.evenOut = prefs.getBoolean("even", true)
        renderer.fillOn = prefs.getBoolean("fill", true)
        renderer.fill?.let { it.wheels = signals.odo; it.wheelsWanted = prefs.getBoolean("fill_wheels", true) }
        renderer.fillLit = prefs.getBoolean("fill_lit", true)
        renderer.foldMode = prefs.getInt("mirrors", 0)
        renderer.freezeSwing = prefs.getBoolean("freeze_swing", true)
        renderer.wires = MirrorWires(prefs).also { it.start() }
        renderer.carOpacity = if (prefs.getBoolean("car_shown", true)) 1f else 0f
        renderer.carAuto = prefs.getBoolean("car_auto", true)
        renderer.recordSlowly = prefs.getBoolean("rec_slow", true)
        renderer.fillFile = File(app.filesDir, "fill_memory.bin")
        renderer.onCaptured = { f, ok, note -> L.i(if (ok) "saved ${f.name}: $note" else "picture not saved: $note") }
        thread.start(); gl = Handler(thread.looper)
        renderer.requestRender = { requestRender() }
        val done = CountDownLatch(1)
        gl.post { try { eglSetup(); renderer.create() } catch (e: Throwable) { L.e("drawing context", e) } finally { done.countDown() } }
        try { done.await(8, TimeUnit.SECONDS) } catch (_: Exception) {}
        ready = true
    }

    /**
     * Points the recorder at the external disk the stock app records on (or, for trying things, at another folder).
     * The stock app's own recordings take part in the turning over only with "always on": then the stock app no
     * longer runs and nothing else would ever clear them.
     */
    private var diskOverride: String? = null
    fun useDisk(override: String?) {
        diskOverride = override
        recorder.beforeStart = { useDisk(diskOverride) }
        // held off the disk altogether while a file "hold_disk" lies in the app's files folder (put there on
        // 16 Dec 2026 after the deleting fault, so that nothing is written over what might still be read back)
        val hold = override == null && java.io.File(app.getExternalFilesDir(null), "hold_disk").exists()
        if (hold) { recorder.disk = null; recorder.stockDir = null; L.i("recordings: kept off the external disk (hold_disk is set), they stay on the stereo's own storage"); return }
        val d = try { Storage.find(override) } catch (e: Throwable) { L.e("looking for the disk", e); null }
        recorder.disk = d?.ours; recorder.stockDir = d?.stock
        recorder.stockToo = { EngineService.always(app) }
        L.i(if (d == null) "recordings: no external disk found, they stay on the stereo's own storage" else
            "recordings: on the disk in ${d.ours}, %.1f GB free of %.1f".format(d.ours.usableSpace / 1e9, d.ours.totalSpace / 1e9) + (if (d.stock != null) "; the stock app's are in ${d.stock}" else ""))
    }

    // ---- the drawing context --------------------------------------------------------------------------------

    private fun eglSetup() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); EGL14.eglInitialize(dpy, v, 0, v, 1)
        fun choose(recordable: Boolean): EGLConfig? {
            // red, green, blue, alpha 8 bits, depth 16, for OpenGL ES 3, drawable on screens and on a hidden surface
            val want = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_DEPTH_SIZE, 16,
                EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT) +
                (if (recordable) intArrayOf(0x3142, 1) else intArrayOf()) + intArrayOf(EGL14.EGL_NONE)
            val out = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
            return if (EGL14.eglChooseConfig(dpy, want, 0, out, 0, 1, n, 0) && n[0] > 0) out[0] else null
        }
        cfg = choose(true) ?: choose(false).also { L.i("no recordable drawing setup: recording may not work") }
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(0x3098, 3, EGL14.EGL_NONE), 0)
        none = EGL14.eglCreatePbufferSurface(dpy, cfg, intArrayOf(EGL14.EGL_WIDTH, 4, EGL14.EGL_HEIGHT, 4, EGL14.EGL_NONE), 0)
        if (!EGL14.eglMakeCurrent(dpy, none, none, ctx)) L.i("drawing context could not be made current (0x${Integer.toHexString(EGL14.eglGetError())})")
    }

    private val frame = Runnable {
        try {
            EGL14.eglMakeCurrent(dpy, none, none, ctx)
            renderer.update()
            main?.let { s -> EGL14.eglMakeCurrent(dpy, s, s, ctx); renderer.drawScreen(mainW, mainH); EGL14.eglSwapBuffers(dpy, s) }
            mini?.let { s -> EGL14.eglMakeCurrent(dpy, s, s, ctx); renderer.drawMini(miniW, miniH, miniView); EGL14.eglSwapBuffers(dpy, s) }
            if (main != null || mini != null) EGL14.eglMakeCurrent(dpy, none, none, ctx)
        } catch (e: Throwable) { L.e("drawing", e) }
    }

    /** Draw again soon (a new camera picture, or something on the screen has changed). */
    fun requestRender() { if (ready) { gl.removeCallbacks(frame); gl.post(frame) } }

    /** Runs something on the drawing thread and waits for it (briefly). */
    fun onGl(waitMs: Long = 1500, block: () -> Unit) {
        if (!ready) return
        val done = CountDownLatch(1)
        gl.post { try { block() } catch (e: Throwable) { L.e("drawing thread", e) } finally { done.countDown() } }
        try { done.await(waitMs, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
    }

    private fun window(old: EGLSurface?, surface: Surface?): EGLSurface? {
        if (old != null) { EGL14.eglMakeCurrent(dpy, none, none, ctx); EGL14.eglDestroySurface(dpy, old) }
        if (surface == null) return null
        val s = EGL14.eglCreateWindowSurface(dpy, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (s == null || s == EGL14.EGL_NO_SURFACE) { L.i("no drawing surface for the screen (0x${Integer.toHexString(EGL14.eglGetError())})"); return null }
        EGL14.eglMakeCurrent(dpy, s, s, ctx); EGL14.eglSwapInterval(dpy, 0)      // never wait for the screen: two surfaces may be drawn for one picture
        EGL14.eglMakeCurrent(dpy, none, none, ctx)
        return s
    }

    /** The full screen's surface, or null when it has gone. Returns when the change is done. */
    fun setMain(surface: Surface?, w: Int, h: Int) { onGl { main = window(main, surface); mainW = w; mainH = h }; requestRender() }

    /** The floating window's surface, or null when it has gone. */
    fun setMini(surface: Surface?, w: Int, h: Int) { onGl { mini = window(mini, surface); miniW = w; miniH = h }; requestRender() }

    // ---- the cameras ------------------------------------------------------------------------------------------

    private fun openSource() {
        val st = texture ?: return
        if (!running) return
        val p = play
        val drive = playItems
        if (drive != null) { source.playDrive(drive, playIndex, playOffsetMs, st); return }
        if (p != null) { source.playFile(p, st); return }
        if (!camerasFree) return
        if (app.checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) { source.state = "no camera permission"; return }
        if (tries == 0) source.describe()
        source.openCamera(cameraId, wantSize, st)
    }

    private fun take() {
        taking = true
        Thread {
            L.i(Handover.take(app))
            camerasFree = true; taking = false
            ui.post { openSource() }
        }.start()
    }

    // The stock app may still be letting go, or has come back: look every 200 ms while the cameras are refused.
    private val watch = object : Runnable {
        override fun run() {
            if (!running) return
            val st = source.state
            if (play == null && camerasFree && !taking && (st.contains("in use") || st.contains("refused") || st.contains("taken away")) && tries < 60) {
                tries++
                if (!keepStock && !Handover.stockOff(app)) { L.i("the stock app is on again: switching it off ($tries)"); camerasFree = false; take() }
                else openSource()
            }
            stallCheck(st)
            ui.postDelayed(this, 200)
        }
    }

    // The camera's stream can die without a word (seen 18 Dec 2026: the stereo slept with the car off and woke
    // with the camera still "running" but no picture at all until a restart). While the camera says it runs and
    // no picture has come for a while, it is opened again: after 4 s, then less often while it stays dark
    // (10, 30, 60 s), so a camera that has no power is not hammered.
    //
    // Time the stereo slept is no time without a picture (20 Dec 2026: the camera had been left running into a
    // 9.5 h sleep; at the moment of waking this watch read "no picture for 34390 s" and opened it again at once,
    // and 5 s later the camera service held a processor until the stereo's watchdog reset it. On the two wakes
    // before, the same reopening came 4 s after the wake and went well). So when this watch itself has not run
    // for 3 s, it begins afresh: the camera gets its 4 s after the wake.
    private var seenFrames = -1L
    private var seenAt = 0L
    private var stalls = 0
    private var watchedAt = 0L
    private fun stallCheck(st: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        val f = renderer.frames
        val unseen = if (watchedAt == 0L) 0L else now - watchedAt
        watchedAt = now
        if (unseen > 3000) {
            L.i("camera watch: %.0f s went by unwatched (the stereo slept, or this app was held up): its wait begins afresh".format(unseen / 1000.0))
            seenFrames = f; seenAt = now; stalls = 0; return
        }
        if (play != null || !camerasFree || taking || !st.contains("running at")) { seenFrames = f; seenAt = now; return }
        if (f != seenFrames) {
            if (stalls > 0) L.i("camera: pictures arriving again after %d reopening(s)".format(stalls))
            seenFrames = f; seenAt = now; stalls = 0; return
        }
        val wait = when (stalls) { 0 -> 4_000L; 1 -> 10_000L; 2 -> 30_000L; else -> 60_000L }
        if (now - seenAt < wait) return
        stalls++
        L.i("camera: no picture for %.0f s although it says it runs: opening it again (%d)".format((now - seenAt) / 1000.0, stalls))
        seenAt = now
        openSource()
    }

    /** Opens the cameras (taking them from the stock app first). On the main thread. */
    fun start(why: String) {
        if (running || !ready) return
        running = true; tries = 0
        L.i("cameras wanted: $why")
        ui.removeCallbacks(watch); ui.postDelayed(watch, 400)
        if (play != null || keepStock) { camerasFree = true; openSource(); return }
        // the guard first, so the stock app comes back even if this process dies
        try { app.startService(Intent(app, GuardService::class.java).setAction("watch").putExtras(Bundle().apply { putBinder("token", token) })) }
        catch (e: Exception) { L.e("guard not started", e) }
        // opened again while the stock app is still coming up from the last give-back: wait for it, then take
        val wait = Handover.busyFor(app)
        if (wait > 0) { L.i("the stock app is still starting: taking the cameras in %.0f s".format(wait / 1000.0)); source.state = "one moment: the stock app is still starting" }
        ui.postDelayed({ if (running && !camerasFree && !taking) take() }, if (wait > 0) wait + 500 else 0)
    }

    // ---- the player: a drive's recordings in place of the cameras -----------------------------------------------

    @Volatile var playItems: List<String>? = null; private set
    private var playIndex = 0; private var playOffsetMs = 0
    val playing get() = playItems != null

    /**
     * The cameras are let go (the recording stops, the ground memory is kept for later) and the files of a drive
     * are played through the same drawing. On the main thread, with our screen showing.
     */
    fun beginPlayback(files: List<String>, index: Int = 0, offsetMs: Int = 0) {
        if (!ready || files.isEmpty()) return
        val first = playItems == null
        if (first) L.i("player: the cameras are let go and the recording is paused")
        if (running) stop("a recording is to be played", giveBack = false)
        if (first) onGl { renderer.keepFill = false; renderer.reloadFill() }      // what is played is not to be kept as the car's own ground
        else onGl { renderer.fill?.reset() }
        playItems = files; playIndex = index; playOffsetMs = offsetMs
        play = files[index]
        start("playing a recording")
    }

    /** Back to the cameras (if they are wanted: EngineService opens them again, and the recording goes on). */
    fun endPlayback() {
        if (playItems == null) return
        if (running) stop("the player is closed", giveBack = false)
        playItems = null; play = null
        signals.replay = null
        onGl { renderer.keepFill = true; renderer.reloadFill() }
        L.i("player closed: back to the cameras")
    }

    /** True while a start is still waiting for the stock app to finish coming up. */
    val waiting get() = running && !camerasFree

    /**
     * Lets the cameras go: the recording's file is closed, the ground memory kept for next time. `giveBack`: switch
     * the stock app on again (not when this app has the cameras for good, or the stereo is only going to sleep).
     */
    fun stop(why: String, giveBack: Boolean) {
        if (!running) return
        running = false
        L.i("cameras let go: $why")
        ui.removeCallbacks(watch)
        watchedAt = 0L                             // (the camera watch stops with them: its next run is a first one)
        // (recording is switched off first: a picture still arriving before the cameras are closed began a new
        // file of a few pictures; EngineService switches it on again when the cameras are wanted)
        onGl { renderer.record = false; renderer.saveFill(); renderer.endRecording() }
        source.close(); camerasFree = false
        if (giveBack && !keepStock && play == null) try { app.startService(Intent(app, GuardService::class.java).setAction("giveback").putExtra("closed", true)) } catch (e: Exception) { L.e("guard not reached", e) }
    }
}
