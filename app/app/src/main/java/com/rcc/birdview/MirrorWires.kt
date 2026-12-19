package com.rcc.birdview

import android.content.SharedPreferences
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Parcel

/**
 * The mirrors' fold motors, through the stereo's two turn-signal inputs (wired by the owner on 18 Dec 2026 in place of
 * the indicator wires the 360 kit had there; the indicators now come from the car's bus). Each mirror's motor has two
 * wires (red, black): one carries the battery's 13 V and the other ground while it folds, the other way round while it
 * unfolds, for the 2-3 s it moves. One wire of the LEFT mirror, the one at 13 V while FOLDING, goes to the LEFT input;
 * one wire of the RIGHT mirror, the one at 13 V while UNFOLDING, to the RIGHT input (each through a diode). So:
 * left input on = the mirrors are folding, right input on = they are unfolding. The last of the two is what the
 * mirrors are, kept across restarts. The mirrors fold by a switch and relays only: the car's bus says nothing of it
 * (searched over 31 folds on 18 Dec 2026).
 *
 * The inputs are read by the stereo's controller service (flyaudio's McuService in the system server, service name
 * "flyaudio_mcu_service", read from /system/framework/flyaudio-core.jar): IMcuService call 28 registers an
 * IMcuCallback, whose call 1 `onTurnEnableChange(left, right)` comes at every change; calls 26 and 27 ask each
 * input now. Seen working on the car with the indicator still on the left input (18 Dec 2026:
 * "getTurnStatusCb callback name leftstatus:1", steady while the indicator blinked).
 */
class MirrorWires(private val prefs: SharedPreferences) {
    @Volatile var left = false; private set
    @Volatile var right = false; private set
    /** What the wires last said: 1 folded, -1 out, 0 never said. */
    @Volatile var said = prefs.getInt(KEY, 0); private set
    /** Goes up by one at each start of a fold or unfold (the drawing thread follows it). */
    @Volatile var seq = 0; private set
    /** Goes up by one each time the mirrors have stopped moving. */
    @Volatile var stopSeq = 0; private set
    @Volatile var connected = false; private set
    val moving: Boolean get() = left || right

    private val thread = HandlerThread("mirror wires").apply { start() }
    private val h = Handler(thread.looper)
    private var service: IBinder? = null

    private val callback = object : Binder() {
        init { attachInterface(null, D_CALLBACK) }
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != 1) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(D_CALLBACK)
            val l = data.readInt() != 0; val r = data.readInt() != 0
            reply?.writeNoException()
            h.post { changed(l, r) }
            return true
        }
    }
    private val death = IBinder.DeathRecipient { h.post { connected = false; service = null; L.i("mirror wires: the stereo's controller service went away; asking again in 10 s"); h.postDelayed({ connect() }, 10_000) } }

    fun start() { h.post { connect() } }

    private fun connect() {
        try {
            val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, SERVICE) as IBinder?
            if (b == null) { L.i("mirror wires: no \"$SERVICE\" on this unit (not the stereo?)"); return }
            b.linkToDeath(death, 0)
            call(b, REGISTER) { it.writeStrongBinder(callback) }
            service = b; connected = true
            val l = ask(b, LEFT_NOW); val r = ask(b, RIGHT_NOW)
            left = l; right = r
            L.i("mirror wires: listening (left input ${if (l) "on" else "off"}, right ${if (r) "on" else "off"}; last said: ${when (said) { 1 -> "folded"; -1 -> "out"; else -> "nothing yet" }})")
        } catch (e: Throwable) { L.e("mirror wires", e); h.postDelayed({ connect() }, 30_000) }
    }

    private fun call(b: IBinder, code: Int, write: (Parcel) -> Unit) {
        val d = Parcel.obtain(); val r = Parcel.obtain()
        try { d.writeInterfaceToken(D_SERVICE); write(d); b.transact(code, d, r, 0); r.readException() } finally { d.recycle(); r.recycle() }
    }
    private fun ask(b: IBinder, code: Int): Boolean {
        val d = Parcel.obtain(); val r = Parcel.obtain()
        try { d.writeInterfaceToken(D_SERVICE); b.transact(code, d, r, 0); r.readException(); return r.readInt() != 0 } finally { d.recycle(); r.recycle() }
    }

    /** On this class's own thread. Exposed for the tests. */
    fun changed(l: Boolean, r: Boolean) {
        val wasMoving = left || right
        if (l && !left) say(1, "left input on: the mirrors are folding")
        if (r && !right) say(-1, "right input on: the mirrors are unfolding")
        left = l; right = r
        if (wasMoving && !l && !r) { stopSeq++; L.i("mirror wires: the mirrors have stopped") }
    }

    private fun say(v: Int, what: String) {
        said = v; seq++
        prefs.edit().putInt(KEY, v).apply()
        L.i("mirror wires: $what")
    }

    companion object {
        const val SERVICE = "flyaudio_mcu_service"
        const val D_SERVICE = "flyaudio.mcu.IMcuService"
        const val D_CALLBACK = "flyaudio.mcu.IMcuCallback"
        const val LEFT_NOW = 26
        const val RIGHT_NOW = 27
        const val REGISTER = 28
        const val KEY = "mirror_wire"
    }
}
