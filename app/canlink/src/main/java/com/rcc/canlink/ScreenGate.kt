package com.rcc.canlink

import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps Android Auto's own full screen from taking the screen at a phone call (19 Dec 2026).
 *
 * The stereo's Android Auto app (com.flyaudio.androidauto, read with dexdump, not changed) opens its full screen
 * `FlyAAutoActivity` by itself whenever a call is dialling, ringing or answered while a phone is connected to Android
 * Auto: its service listens to "android.bluetooth.InCallService.AG_CALL_CHANGED" (sent by the stereo's in-call
 * service, com.flyaudio.btservice) and calls `FlyAAutoActivity.start` for the states 1, 2 and 4. Seen 19 Dec 2026:
 * over the home at the ringing and again at the answer, each time until the owner pressed Home;
 * it would cover the cameras' picture the same way. That start cannot be switched off in the app, and with the screen
 * disabled the start would throw inside the app's receiver (nothing catches it there).
 *
 * So the start is refused where Android asks before any screen opens: an activity controller (the hook of `am
 * monitor` and the monkey; open to this app as part of the system). A refused start does not happen and gives the
 * starter no error. `FlyAAutoActivity.start` has three callers, all with the same plain start: that receiver, the
 * app's launcher (`MainActivity`, which closes itself and starts it) and a row of its device list. The last two are
 * the owner's own asking and are let through: see [Rule].
 *
 * What the hook costs: Android asks this app before every screen start, and of a screen coming back to the front,
 * holding its own lock meanwhile. The answers are given on a binder thread from two fields, with no lock and no
 * file. Crashes and "not responding" are also told to a controller: answered so that Android does what it does
 * without one. Android holds one controller only (a later `am monitor` replaces this one), and forgets it when this
 * app's process is gone.
 */
object ScreenGate {
    const val AA_PKG = AaLink.PKG
    const val FULL_SCREEN = "com.flyaudio.androidauto.modifyatc.FlyAAutoActivity"
    private const val DESC = "android.app.IActivityController"
    private val METHODS = setOf("activityStarting", "activityResuming", "appCrashed", "appEarlyNotResponding", "appNotResponding", "systemNotResponding")

    /**
     * May Android Auto's full screen open now? Only when the owner asked for it: one of the app's own other screens
     * was started within the last [BY_HAND_MS] (its launcher closes itself and starts the full screen at once), or one
     * of them is the screen in front (a tap in its device list). Anything else is the app's own doing.
     */
    class Rule(private val clock: () -> Long = android.os.SystemClock::elapsedRealtime) {
        @Volatile var on = true
        @Volatile private var front: String? = null
        @Volatile private var ownAt = Long.MIN_VALUE / 2

        fun starting(pkg: String?, cls: String?): Boolean {
            if (pkg == AA_PKG && cls == FULL_SCREEN) {
                val ok = !on || front == AA_PKG || clock() - ownAt < BY_HAND_MS
                if (ok) front = pkg
                return ok
            }
            if (pkg == AA_PKG) ownAt = clock()
            if (pkg != null) front = pkg
            return true
        }

        /** A screen comes back to the front (the one above it closed). */
        fun resuming(pkg: String?) { if (pkg != null) front = pkg }

        val inFront: String? get() = front

        companion object { const val BY_HAND_MS = 5000L }
    }

    val rule = Rule()
    val asked = AtomicLong(); val refused = AtomicLong()
    /** Called (on a binder thread: hand it on, do nothing there) after the full screen was refused or let through. */
    @Volatile var onDecision: ((refused: Boolean, front: String?) -> Unit)? = null
    @Volatile var registered = false; private set
    private var gate: Binder? = null

    private class Gate(private val codes: Map<String, Int>) : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) { reply?.writeString(DESC); return true }
            // what Android does without a controller: screens start and come back, a crash and "not responding" are
            // handled as usual (true, 0), a system that hangs is restarted by its watchdog (-1)
            var answer = when (code) {
                codes["activityStarting"], codes["activityResuming"], codes["appCrashed"] -> 1
                codes["appEarlyNotResponding"], codes["appNotResponding"] -> 0
                codes["systemNotResponding"] -> -1
                else -> return super.onTransact(code, data, reply, flags)
            }
            try {
                data.enforceInterface(DESC)
                if (code == codes["activityStarting"]) {
                    val intent = if (data.readInt() != 0) Intent.CREATOR.createFromParcel(data) else null
                    val pkg = data.readString()
                    val cls = intent?.component?.className
                    asked.incrementAndGet()
                    val before = rule.inFront
                    val ok = rule.starting(pkg, cls)
                    if (!ok) { answer = 0; refused.incrementAndGet() }
                    if (pkg == AA_PKG && cls == FULL_SCREEN) onDecision?.invoke(!ok, before)
                } else if (code == codes["activityResuming"]) rule.resuming(data.readString())
            } catch (_: Throwable) { }                    // never an error back into Android's own code: the usual answer
            reply?.writeNoException(); reply?.writeInt(answer)
            return true
        }
    }

    /** Registers with Android (again: harmless). Returns a line for the log. */
    @Synchronized fun register(): String = try {
        val stub = Class.forName("$DESC\$Stub")
        val codes = stub.declaredFields.filter { it.name.startsWith("TRANSACTION_") }
            .associate { f -> f.isAccessible = true; f.name.removePrefix("TRANSACTION_") to f.getInt(null) }
        if (codes.keys != METHODS) "screen gate: NOT set, this Android's controller has other questions than expected: ${codes.keys.sorted()}"
        else {
            val g = gate ?: Gate(codes).also { gate = it }
            set(stub.getMethod("asInterface", IBinder::class.java).invoke(null, g))
            registered = true
            "screen gate: set (Android Auto's full screen opens only when asked for by hand)"
        }
    } catch (e: Throwable) { registered = false; "screen gate: could not be set: ${e.javaClass.simpleName} ${e.cause ?: e.message}" }

    @Synchronized fun unregister(): String = if (!registered) "screen gate: was not set" else try {
        set(null); registered = false; "screen gate: taken away"
    } catch (e: Throwable) { "screen gate: could not be taken away: ${e.javaClass.simpleName} ${e.cause ?: e.message}" }

    private fun set(controller: Any?) {
        val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
        am.javaClass.getMethod("setActivityController", Class.forName(DESC), Boolean::class.javaPrimitiveType).invoke(am, controller, false)
    }
}
