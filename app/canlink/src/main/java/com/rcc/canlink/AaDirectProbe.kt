package com.rcc.canlink

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * PROBE (18 Dec 2026, the owner: "start the direct service probe"): Android Auto's picture asked for straight from the
 * Android Auto app's own service, into a window of ours, with no second display and no moving of the stock screen.
 *
 * Read from the stock app (/system/app/FlyAndroidAuto, dexdump): its screen (com.autochips.aauto.AAutoActivity) binds
 * com.autochips.aauto.AAutoAppService in com.flyaudio.androidauto and talks to it through
 * "com.autochips.aauto.IServiceInterface": 1 onSurfaceAvailableChanged(Surface, int width, int height, boolean),
 * 2 onUiVisibilityChanged(boolean), 3 updateTouchScreen(MotionEvent, in the view's own places), 4 sendKeyEvent(KeyEvent),
 * 5 registerActivityCallback(IActivityCallback), 6 unregisterActivityCallback(). The callback
 * ("com.autochips.aauto.IActivityCallback") is asked goBack, goHome, isActivityResumed and onDeviceSelecResolution(int)
 * (codes 1-4 in that order, by the stub's switch). Both apps run as the system user, so the service may be bound.
 *
 * Everything goes to the log ("aa direct: ..."): the Wi-Fi is gone while Android Auto is connected.
 */
class AaDirectProbe : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private var svc: IBinder? = null
    private var surface: Surface? = null
    private var bound = false
    @Volatile private var frames = 0
    private var framesTotal = 0L
    private var touches = 0
    private var visible = false
    private lateinit var view: TextureView
    private lateinit var status: TextView

    /** Our side of IActivityCallback: every call answered, "resumed" while our window shows. */
    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) { reply?.writeString(CB); return true }
            data.enforceInterface(CB)
            val arg = if (code == 4 && data.dataAvail() >= 4) data.readInt() else null
            L.i("aa direct: the service asks ${when (code) { 1 -> "goBack"; 2 -> "goHome"; 3 -> "isActivityResumed"; 4 -> "onDeviceSelecResolution($arg)"; else -> "code $code" }}" +
                if (code == 3) " -> ${if (visible) "yes" else "no"}" else "")
            reply?.writeNoException()
            reply?.writeInt(if (visible) 1 else 0)          // only isActivityResumed reads it; the others ignore it
            return true
        }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName, b: IBinder) {
            svc = b; L.i("aa direct: connected to ${n.flattenToShortString()} (${b.interfaceDescriptor})")
            call(5, "registerActivityCallback") { it.writeStrongBinder(callback) }
            giveSurface(true)
        }
        override fun onServiceDisconnected(n: ComponentName) { svc = null; L.i("aa direct: the service went away") }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val root = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0xFF0C1218.toInt()); setPadding(16, 16, 16, 16) }
        view = TextureView(this); root.addView(view, LinearLayout.LayoutParams(W, H))
        val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(20, 0, 0, 0) }
        fun button(t: String, f: () -> Unit) = Button(this).apply { text = t; isAllCaps = false; textSize = 16f; setOnClickListener { f() } }.also { side.addView(it) }
        button("Connect to Android Auto's service") { connect() }
        button("Back key to Android Auto") { key(KeyEvent.KEYCODE_BACK) }
        button("Give the picture back") { giveSurface(false) }
        button("Close") { finish() }
        status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f; setPadding(0, 16, 0, 0) }; side.addView(status)
        root.addView(side, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        setContentView(root)
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { surface = Surface(st); L.i("aa direct: window ready, ${w}x$h"); giveSurface(true) }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { giveSurface(true) }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { giveSurface(false); surface?.release(); surface = null; return true }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) { frames++ }
        }
        view.setOnTouchListener { _, e -> touch(e); true }
        L.i("aa direct: probe opened")
        ui.post(tick)
    }

    private fun connect() {
        if (bound) { L.i("aa direct: already connected"); return }
        try {
            val i = Intent().setComponent(ComponentName("com.flyaudio.androidauto", "com.autochips.aauto.AAutoAppService"))
            bound = bindService(i, conn, Context.BIND_AUTO_CREATE)
            L.i("aa direct: bind asked: $bound")
        } catch (e: Throwable) { L.e("aa direct: bind refused", e) }
    }

    /** onSurfaceAvailableChanged with our window, and the visibility with it. */
    private fun giveSurface(on: Boolean) {
        val s = surface
        if (svc == null) return
        if (on && s == null) return
        call(1, "onSurfaceAvailableChanged($on, ${view.width}x${view.height})") {
            if (s != null) { it.writeInt(1); s.writeToParcel(it, 0) } else it.writeInt(0)
            it.writeInt(view.width); it.writeInt(view.height); it.writeInt(if (on) 1 else 0)
        }
        visible = on
        call(2, "onUiVisibilityChanged($on)") { it.writeInt(if (on) 1 else 0) }
    }

    private fun touch(e: MotionEvent) {
        if (svc == null) return
        val ok = call(3, null) { it.writeInt(1); e.writeToParcel(it, 0) }
        if (e.actionMasked == MotionEvent.ACTION_DOWN && ++touches <= 8) L.i("aa direct: touch at %.0f, %.0f -> %s".format(e.x, e.y, ok))
    }

    private fun key(code: Int) {
        val t = SystemClock.uptimeMillis()
        for (a in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val k = KeyEvent(t, t, a, code, 0)
            call(4, "sendKeyEvent($code ${if (a == 0) "down" else "up"})") { it.writeInt(1); k.writeToParcel(it, 0) }
        }
    }

    /** One call on the service's interface; logged by name (null: quiet). False when it failed. */
    private fun call(code: Int, name: String?, write: (Parcel) -> Unit): Boolean {
        val b = svc ?: return false
        val d = Parcel.obtain(); val r = Parcel.obtain()
        return try {
            d.writeInterfaceToken(SVC); write(d)
            b.transact(code, d, r, 0); r.readException()
            if (name != null) L.i("aa direct: $name done")
            true
        } catch (e: Throwable) { L.i("aa direct: ${name ?: "call $code"} failed: ${e.javaClass.simpleName} ${e.message}"); false }
        finally { d.recycle(); r.recycle() }
    }

    private var lastLog = 0L
    private val tick = object : Runnable {
        override fun run() {
            val n = frames; frames = 0; framesTotal += n
            status.text = "connected: ${svc != null}   pictures in the window: $n a second   touches: $touches"
            val now = SystemClock.elapsedRealtime()
            if (now - lastLog >= 5000) { lastLog = now; L.i("aa direct: $n pictures a second ($framesTotal so far), touches $touches, connected ${svc != null}, visible $visible") }
            ui.postDelayed(this, 1000)
        }
    }

    override fun onDestroy() {
        ui.removeCallbacks(tick)
        giveSurface(false)
        call(6, "unregisterActivityCallback") {}
        if (bound) try { unbindService(conn) } catch (_: Throwable) {}
        L.i("aa direct: probe closed")
        super.onDestroy()
    }

    companion object {
        const val SVC = "com.autochips.aauto.IServiceInterface"
        const val CB = "com.autochips.aauto.IActivityCallback"
        const val W = 768; const val H = 432
    }
}
