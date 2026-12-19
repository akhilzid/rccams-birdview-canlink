package com.rcc.canlink

import android.app.Activity
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * EXPERIMENT (18 Dec 2026, the owner's idea): Android Auto shown inside a window of our own, as the home screen's app
 * area might show it, instead of full screen. Not used by anything else; reached from the button on CAN Link's page.
 *
 * How: a display of our own the size of the window (a virtual display drawn into a TextureView), Android Auto's
 * activity started on it (or its running task moved onto it), and touches on the window passed to that display
 * (Android 9's input forwarder, as its own ActivityView does). CAN Link runs as the system user, which these need.
 * Unknowns this is to settle: does Android 9 let it run there, does it keep drawing while our screen has the focus
 * (Android 9 pauses all but the focused activity), does it take touches, how does it look at this size.
 *
 * While Android Auto is connected the stereo's Wi-Fi is taken, so nobody can watch from outside: everything goes to
 * the log ("aa window: ..."), with how many pictures a second arrive in the window.
 */
class AaWindowTest : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private var vd: VirtualDisplay? = null
    private var surface: Surface? = null
    private var forwarder: Any? = null
    private var forward: java.lang.reflect.Method? = null
    @Volatile private var frames = 0
    private var framesTotal = 0L
    private var touches = 0
    private var newEvent = true                // the "moved copy" did not reach the right place (Settings check, 18 Dec 2026)
    /**
     * Android 9 runs only the focused activity: whenever our own screen had the focus (a touch on it), Android Auto in
     * the window stopped drawing (0 pictures a second in every such sample, 18 Dec 2026). So the focus is
     * handed straight back to the stack on our display after each touch of ours (IActivityManager.setFocusedStack, as
     * the system user).
     */
    private var keepFocus = true
    private lateinit var focusButton: Button
    @Volatile private var ourStack = -1
    private var givenBack = 0
    private lateinit var modeButton: Button
    private lateinit var status: TextView
    private lateinit var view: TextureView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0xFF0C1218.toInt()); setPadding(16, 16, 16, 16) }
        view = TextureView(this)
        root.addView(view, LinearLayout.LayoutParams(W, H))
        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(20, 0, 0, 0) }
        fun button(t: String, f: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; textSize = 16f; setOnClickListener { f() } }.also { side.addView(it) }
        button("Check first: Settings in the window") { start(ComponentName("com.android.settings", "com.android.settings.Settings")) }
        button("Start Android Auto in the window") { start() }
        button("Move the running Android Auto here") { moveHere() }
        modeButton = button("Touch: new event (tap to change)") { newEvent = !newEvent; modeButton.text = if (newEvent) "Touch: new event (tap to change)" else "Touch: moved copy (tap to change)"; L.i("aa window: touches now as ${if (newEvent) "new event" else "moved copy"}") }
        focusButton = button("Keep Android Auto in focus: ON (tap to change)") {
            keepFocus = !keepFocus; focusButton.text = "Keep Android Auto in focus: ${if (keepFocus) "ON" else "OFF"} (tap to change)"
            L.i("aa window: keep Android Auto in focus ${if (keepFocus) "on" else "off"}"); if (keepFocus) giveBackSoon()
        }
        button("Close") { finish() }
        status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f; setPadding(0, 16, 0, 0) }
        side.addView(status)
        root.addView(side, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        setContentView(root)
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { makeDisplay(st) }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { release("window gone"); return true }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) { frames++ }
        }
        view.setOnTouchListener { _, e -> passTouch(e); true }
        L.i("aa window: test screen opened")
        ui.post(tick)
    }

    private fun makeDisplay(st: SurfaceTexture) {
        try {
            st.setDefaultBufferSize(DW, DH)
            val s = Surface(st); surface = s
            val dm = getSystemService(DisplayManager::class.java)
            // PUBLIC | OWN_CONTENT_ONLY, as Android 9's ActivityView makes its display
            val v = dm.createVirtualDisplay("canlink-aa", DW, DH, DPI, s, DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or 8)
            vd = v
            val id = v.display.displayId
            L.i("aa window: display $id made, ${DW}x$DH at $DPI dpi, shown in ${W}x$H")
            try {
                val im = Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)
                val f = im.javaClass.getMethod("createInputForwarder", Int::class.javaPrimitiveType).invoke(im, id)
                // Android 9 names it forwardEvent (its ActivityView calls mInputForwarder.forwardEvent); "forward" was a guess
                val m = listOf("forwardEvent", "forward").firstNotNullOfOrNull { n -> try { f.javaClass.getMethod(n, InputEvent::class.java) } catch (_: NoSuchMethodException) { null } }
                    ?: throw NoSuchMethodException("none of forwardEvent/forward; it has: " + f.javaClass.methods.map { it.name }.filter { "orward" in it }.joinToString())
                forwarder = f; forward = m
                L.i("aa window: touches will be passed on (input forwarder ${f.javaClass.name})")
            } catch (e: Throwable) { L.i("aa window: no input forwarder: ${e.javaClass.simpleName} ${e.cause ?: e.message}") }
        } catch (e: Throwable) { L.e("aa window: display not made", e) }
    }

    private fun start(what: ComponentName = ComponentName(AA, "$AA.MainActivity")) {
        val v = vd ?: run { L.i("aa window: start asked before the display was made"); return }
        try {
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(what)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            val o = ActivityOptions.makeBasic().setLaunchDisplayId(v.display.displayId)
            startActivity(i, o.toBundle())
            L.i("aa window: ${what.packageName} started on display ${v.display.displayId}"); ourStack = -1
        } catch (e: Throwable) { L.e("aa window: ${what.packageName} not started", e) }
    }

    /** Its task already running full screen: moved onto our display (the shell's "am display move-stack", as the system user). */
    private fun moveHere() {
        val v = vd ?: return
        Thread {
            try {
                val list = run(arrayOf("am", "stack", "list"))
                // lines like "Stack id=5 bounds=[...] displayId=0 userId=0" followed by "  taskId=12: com.flyaudio.androidauto/..."
                var stack = -1; var cur = -1
                for (l in list.lines()) {
                    Regex("Stack id=(\\d+)").find(l)?.let { cur = it.groupValues[1].toInt() }
                    if (l.contains(AA) && cur >= 0) { stack = cur; break }
                }
                if (stack < 0) { L.i("aa window: Android Auto's task not found among the stacks"); return@Thread }
                val out = run(arrayOf("am", "display", "move-stack", stack.toString(), v.display.displayId.toString()))
                L.i("aa window: stack $stack moved to display ${v.display.displayId}: ${out.trim().ifEmpty { "ok" }}"); ourStack = stack
            } catch (e: Throwable) { L.e("aa window: not moved", e) }
        }.start()
    }

    /** The stack (top first) that sits on our display, from "am stack list"; -1 if none. */
    private fun findOurStack(): Int {
        val v = vd ?: return -1
        var cur = -1
        for (l in run(arrayOf("am", "stack", "list")).lines()) {
            Regex("Stack id=(\\d+).*displayId=(\\d+)").find(l)?.let { m -> cur = m.groupValues[1].toInt(); if (m.groupValues[2].toInt() == v.display.displayId) return cur }
        }
        return -1
    }

    private fun giveBackSoon() { ui.removeCallbacks(giveBack); ui.postDelayed(giveBack, 300) }
    private val giveBack = Runnable {
        if (!keepFocus || vd == null) return@Runnable
        Thread {
            try {
                if (ourStack < 0) ourStack = findOurStack()
                val st = ourStack
                if (st < 0) return@Thread
                val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
                try { am.javaClass.getMethod("setFocusedStack", Int::class.javaPrimitiveType).invoke(am, st) }
                catch (e: java.lang.reflect.InvocationTargetException) { ourStack = -1; throw e }
                if (++givenBack <= 5 || givenBack % 20 == 0) L.i("aa window: focus given back to the stack on our display ($st), $givenBack times")
            } catch (e: Throwable) { L.i("aa window: focus not given back: ${e.javaClass.simpleName} ${e.cause ?: e.message}") }
        }.start()
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        val r = super.dispatchTouchEvent(e)
        // a touch of ours ended (a button, the dark area; touches in the window go on to Android Auto and move the focus there themselves)
        if (keepFocus && (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL)) giveBackSoon()
        return r
    }

    override fun onWindowFocusChanged(has: Boolean) {
        super.onWindowFocusChanged(has)
        if (has && keepFocus) giveBackSoon()
    }

    private fun run(cmd: Array<String>): String {
        val p = Runtime.getRuntime().exec(cmd)
        val out = p.inputStream.bufferedReader().readText() + p.errorStream.bufferedReader().readText()
        p.waitFor(); return out
    }

    private fun passTouch(e: MotionEvent) {
        val f = forwarder ?: return; val m = forward ?: return
        try {
            // A new event with the places written in, not a copy moved by setLocation: a copy keeps the touch's place on our
            // screen as its "raw" place underneath, and passed on to the other display the taps landed elsewhere (18 Dec 2026)
            val sx = DW.toFloat() / view.width.coerceAtLeast(1); val sy = DH.toFloat() / view.height.coerceAtLeast(1)
            val c: MotionEvent
            if (newEvent) {
                val n = e.pointerCount
                val props = Array(n) { k -> MotionEvent.PointerProperties().also { e.getPointerProperties(k, it) } }
                val coords = Array(n) { k -> MotionEvent.PointerCoords().also { e.getPointerCoords(k, it); it.x = e.getX(k) * sx; it.y = e.getY(k) * sy } }
                c = MotionEvent.obtain(e.downTime, e.eventTime, e.action, n, props, coords, e.metaState, e.buttonState, 1f, 1f, e.deviceId, e.edgeFlags, e.source, e.flags)
            } else {
                // the copy, every pointer scaled (transform), then put where the scaled first pointer belongs
                c = MotionEvent.obtain(e)
                val mx = android.graphics.Matrix(); mx.setScale(sx, sy); c.transform(mx)
            }
            val ok = m.invoke(f, c); c.recycle()
            if (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_UP) L.i("aa window: ${if (newEvent) "new event" else "moved copy"} ${if (e.actionMasked == 0) "down" else "up"} -> ${ok ?: "?"}")
            if (e.actionMasked == MotionEvent.ACTION_DOWN && ++touches <= 6) L.i("aa window: touch at %.0f, %.0f in the window passed on as %.0f, %.0f".format(e.x, e.y, e.x * DW / view.width, e.y * DH / view.height))
        } catch (err: Throwable) { if (touches++ < 3) L.i("aa window: touch not passed: ${err.javaClass.simpleName} ${err.cause ?: err.message}") }
    }

    private var lastLog = 0L
    private val tick = object : Runnable {
        override fun run() {
            val n = frames; frames = 0; framesTotal += n
            status.text = "display ${vd?.display?.displayId ?: "-"}   pictures in the window: $n a second   touches passed: $touches"
            val now = SystemClock.elapsedRealtime()
            if (now - lastLog >= 5000) { lastLog = now; L.i("aa window: $n pictures a second (${framesTotal} so far), touches $touches, focus ${if (hasWindowFocus()) "ours" else "elsewhere"}") }
            ui.postDelayed(this, 1000)
        }
    }

    override fun onPause() { super.onPause(); L.i("aa window: our screen paused") }
    override fun onResume() { super.onResume(); L.i("aa window: our screen resumed") }

    private fun release(why: String) {
        vd?.let { L.i("aa window: display ${it.display.displayId} released ($why); what ran on it goes back to the main screen"); it.release() }
        vd = null; surface?.release(); surface = null
        try { forwarder?.let { it.javaClass.getMethod("dispose").invoke(it) } } catch (_: Throwable) {}
        forwarder = null
    }

    override fun onDestroy() { ui.removeCallbacks(tick); release("test screen closed"); super.onDestroy() }

    companion object {
        const val AA = "com.flyaudio.androidauto"
        const val W = 768; const val H = 432       // the window: 16:9, about the home screen's app area
        // The display behind it is the screen's own size, shown scaled down: Android Auto's screen hands each touch to
        // its service by its place in the view, and the service takes that as a place on a 1280 x 720 screen (seen in
        // FlyAAutoActivity\$2.onTouch -> IServiceInterface.updateTouchScreen; at 768 x 432 the owner's taps went astray).
        const val DW = 1280; const val DH = 720
        const val DPI = 240                        // the stereo's own (wm density)
    }
}
