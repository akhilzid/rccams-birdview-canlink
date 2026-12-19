package com.rcc.canlink

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.SurfaceTexture
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View

/**
 * Android Auto drawn into a view of ours, straight from the Android Auto app's own service (the way its own screen does
 * it; worked out in AaDirectProbe and seen working with the phone on 18 Dec 2026: 21-30 pictures a second, touches
 * "very responsive", the stock app stays away). See AaDirectProbe for the interface.
 *
 * `attach` while the view shows, `detach` when it goes: the picture is then handed back, so the stock app gets it when
 * it is opened. `pictures` counts what arrives: pictures mean the phone is connected.
 *
 * The view is a TextureView (as built and seen working on 18 Dec 2026: its pictures are drawn by the home's own main
 * thread, so they stop whenever that thread is held up) or a SurfaceView (`direct`, the setting "Android Auto drawn
 * directly", 19 Dec 2026, after "Android Auto and other items look frozen": the screen's compositor shows each picture
 * by itself). A SurfaceView gives no word per picture, so `pictures` stays 0 with it.
 *
 * Every call to the service is made on a thread of its own, in order: the service answers the picture's hand-over only
 * after its own set-up, and when the home's start also starts the Android Auto app, that held the home's main thread
 * for 0.7-1.4 s (19 Dec 2026; 10-25 ms when it already runs). Only a SurfaceView's going waits for its hand-back.
 *
 * A hand-over waits until the view has settled for [SETTLE_MS], and only the last one is made: Android Auto froze
 * twice within seconds of three or four quick switches between apps, large and half (19 Dec 2026, twice,
 * in both views; the phone's connection ended 10-15 s later), each of which had handed it the picture
 * at a new size. A hand-back is made at once.
 */
class AaLink(private val ctx: Context, private val view: View) {
    val direct = view is SurfaceView
    @Volatile private var svc: IBinder? = null
    private var surface: Surface? = null
    private var bound = false
    @Volatile private var visible = false
    private val worker = android.os.HandlerThread("android-auto-calls").apply { start() }
    private val calls = android.os.Handler(worker.looper)
    @Volatile var pictures = 0L; private set
    @Volatile var lastPictureAt = 0L; private set

    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) { reply?.writeString(CB); return true }
            data.enforceInterface(CB)
            if (code != 3) L.i("android auto: the service calls ${when (code) { 1 -> "1 (goBack?)"; 2 -> "2 (goHome?)"; 4 -> "4 (resolution ${if (data.dataAvail() >= 4) data.readInt() else "?"})"; else -> "$code" }}")
            reply?.writeNoException(); reply?.writeInt(if (visible) 1 else 0)
            return true
        }
    }
    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName, b: IBinder) {
            svc = b; L.i("android auto: connected to its service")
            calls.post { call(5) { it.writeStrongBinder(callback) } }
            give(visible)
        }
        override fun onServiceDisconnected(n: ComponentName) { svc = null; L.i("android auto: its service went away") }
    }

    init {
        if (view is TextureView) view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { surface = Surface(st); give(visible) }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { give(visible) }
            // handed back first, then let go of on the calls' thread (false: the texture is ours to release)
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                val s = surface; surface = null
                give(false, s); calls.post { s?.release(); st.release() }
                return false
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) { pictures++; lastPictureAt = android.os.SystemClock.elapsedRealtime() }
        }
        if (view is SurfaceView) view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { surface = h.surface; give(visible) }
            override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hh: Int) { surface = h.surface; give(visible) }
            // handed back before the surface goes (the holder owns it: not released here)
            override fun surfaceDestroyed(h: SurfaceHolder) { give(false, wait = true); surface = null }
        })
        L.i("android auto: shown through a " + if (direct) "surface view (drawn directly)" else "texture view (drawn with the home)")
        view.setOnTouchListener { _, e -> touch(e); true }
    }

    /** The view shows: connect (once) and hand the service our picture. */
    fun attach() {
        visible = true
        if (!bound) try {
            bound = ctx.bindService(Intent().setComponent(ComponentName(PKG, "com.autochips.aauto.AAutoAppService")), conn, Context.BIND_AUTO_CREATE)
            if (!bound) L.i("android auto: its service could not be bound")
        } catch (e: Throwable) { L.e("android auto: bind refused", e) }
        give(true)
    }

    /** The view goes away (or the home screen does): the picture is handed back. */
    fun detach() { visible = false; give(false) }

    /**
     * Is a phone connected to Android Auto now? Asked of the stereo's own AndroidAutoManager (in
     * /system/framework/autochips-framework.jar, the one its device manager in com.flyaudio.settings uses):
     * getConnectedDevices() not empty. Null when it cannot be asked. Not on the drawing thread's hot path: a binder call.
     * (Pictures could not tell it: the service sends none into a hidden window, 18 Dec 2026.)
     */
    fun phoneConnected(): Boolean? = try { AaShape.phoneConnected(ctx) } catch (e: Throwable) { if (!askFailed) { askFailed = true; L.i("android auto: cannot ask whether a phone is connected: ${e.javaClass.simpleName} ${e.cause ?: e.message}") }; null }
    private var askFailed = false

    /** The home goes: picture handed back and the service told (waits for that, at most a second), then unbound here. */
    fun release() {
        visible = false
        val done = java.util.concurrent.CountDownLatch(1)
        val sf = surface; val w = view.width; val h = view.height
        if (calls.post { try { giveNow(false, sf, w, h); call(6) {} } finally { done.countDown() } })
            if (!done.await(1, java.util.concurrent.TimeUnit.SECONDS)) L.i("android auto: the service did not answer within a second at the home's end")
        worker.quitSafely()
        if (bound) try { ctx.unbindService(conn) } catch (_: Throwable) {}
        bound = false; svc = null
    }

    /**
     * Hands the service our picture (or takes it back), on the calls' thread. `wait`: until done, at most a second
     * (a SurfaceView's surface must be handed back before it goes).
     */
    private fun give(on: Boolean, s: Surface? = surface, wait: Boolean = false) {
        val w = view.width; val h = view.height
        val job = Runnable { giveNow(on, s, w, h) }
        calls.removeCallbacksAndMessages(SETTLING)                  // a hand-over still waiting is overtaken by this
        if (on && !wait) { calls.postAtTime(job, SETTLING, android.os.SystemClock.uptimeMillis() + SETTLE_MS); return }
        if (!wait) { calls.post(job); return }
        val done = java.util.concurrent.CountDownLatch(1)
        if (!calls.post { try { job.run() } finally { done.countDown() } }) return
        if (!done.await(1, java.util.concurrent.TimeUnit.SECONDS)) L.i("android auto: the picture's hand-back took over a second")
    }

    // what the service holds now (on the calls' thread only): our surface at that size, or nothing
    private var givenSurface: Surface? = null
    private var givenW = 0
    private var givenH = 0

    /**
     * A new size is never handed over on top of the old one: the picture is handed back first. Handed the same
     * surface at a new size, the service's picture froze (19 Dec 2026, half after large, in the direct view)
     * and came back only after a hand-back and a fresh hand-over (the home back from Android Auto's own screen).
     */
    private fun giveNow(on: Boolean, s: Surface?, w: Int, h: Int) {
        if (svc == null) return
        if (on && s == null) return
        if (on && givenSurface === s && givenW == w && givenH == h) return          // it has that already
        val t0 = android.os.SystemClock.elapsedRealtime()
        val first = on && givenSurface != null
        if (first) send(false, givenSurface, givenW, givenH)
        send(on, s, w, h)
        if (on) { givenSurface = s; givenW = w; givenH = h } else givenSurface = null
        val took = android.os.SystemClock.elapsedRealtime() - t0
        L.i("android auto: the picture " + (if (on) "handed over at ${w}x$h" + (if (first) " (handed back first)" else "") else "handed back") + " in $took ms (on its own thread)")
    }

    private fun send(on: Boolean, s: Surface?, w: Int, h: Int) {
        call(1) { p ->
            if (s != null) { p.writeInt(1); s.writeToParcel(p, 0) } else p.writeInt(0)
            p.writeInt(w); p.writeInt(h); p.writeInt(if (on) 1 else 0)
        }
        call(2) { it.writeInt(if (on) 1 else 0) }
    }

    private fun touch(e: MotionEvent) {
        if (!visible) return
        val c = MotionEvent.obtain(e)            // the view's own event is used again after this returns
        calls.post { try { call(3) { it.writeInt(1); c.writeToParcel(it, 0) } } finally { c.recycle() } }
    }

    private fun call(code: Int, write: (Parcel) -> Unit): Boolean {
        val b = svc ?: return false
        val d = Parcel.obtain(); val r = Parcel.obtain()
        return try { d.writeInterfaceToken(SVC); write(d); b.transact(code, d, r, 0); r.readException(); true }
        catch (e: Throwable) { L.i("android auto: call $code failed: ${e.javaClass.simpleName} ${e.message}"); false }
        finally { d.recycle(); r.recycle() }
    }

    companion object {
        const val PKG = "com.flyaudio.androidauto"
        const val SVC = "com.autochips.aauto.IServiceInterface"
        const val CB = "com.autochips.aauto.IActivityCallback"
        const val SETTLE_MS = 500L
        private val SETTLING = Any()
    }
}
