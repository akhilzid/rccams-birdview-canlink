package com.rcc.birdview

import android.app.ActivityManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What is known about reverse gear, in the process that asks.
 *
 * Two sources. The stereo's own notices, which its other apps listen to as well: android.backcar.action
 * PREPARE_START, STARTED and FINISH. And the car's message 0x11, where one bit says reverse (CarSignals).
 * Which of the two comes first, and whether the bit is right on this car, was not yet seen when this was written
 * (15 Dec 2026): the watcher below writes both, with the stereo's "runtime.backcar" values, into reverse.log.
 */
object Reverse {
    @Volatile var noticed = false                 // between the stereo's STARTED and FINISH notices
    @Volatile var active = false                  // either source says reverse (kept up to date by ReverseService in its process)
    const val LINGER_MS = 8000L                   // an app opened by reverse closes this long after reverse is left

    val filter get() = IntentFilter().apply {
        addAction("android.backcar.action.PREPARE_START"); addAction("android.backcar.action.STARTED"); addAction("android.backcar.action.FINISH")
    }

    /** A system value by name ("" when it cannot be read). */
    fun prop(name: String): String = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as String
    } catch (_: Throwable) { "" }

    private fun file(ctx: Context) = File(ctx.filesDir, "open_in_reverse")
    /** The owner's choice "open by itself in reverse" (on unless switched off). A file, because two processes read it. */
    fun auto(ctx: Context): Boolean = try { file(ctx).readText().trim() != "0" } catch (_: Exception) { true }
    fun setAuto(ctx: Context, on: Boolean) { try { file(ctx).writeText(if (on) "1" else "0") } catch (_: Exception) {} }
}

/**
 * Stays running in the background (in the guard's process) and opens the app's screen when reverse is engaged.
 * The screen then shows the rear view, and closes itself a few seconds after reverse is left (MainActivity).
 */
class ReverseService : Service() {
    private lateinit var signals: CarSignals
    private val handler = Handler(Looper.getMainLooper())
    private val clock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var log: File? = null
    private var lastCan = false; private var lastStatus = ""; private var lastType = ""; private var lastFlags = -2

    private fun note(msg: String) {
        Log.i("Birdview", "reverse watch: $msg")
        try { log?.appendText(clock.format(Date()) + " " + msg + "\n") } catch (_: Exception) {}
    }

    private val notices = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val extras = i.extras?.keySet()?.joinToString { "$it=${i.extras?.get(it)}" } ?: ""
            note("notice ${i.action}" + (if (extras.isNotEmpty()) " ($extras)" else ""))
            when (i.action) {
                "android.backcar.action.PREPARE_START", "android.backcar.action.STARTED" -> { val was = Reverse.active; Reverse.noticed = true; Reverse.active = true; if (!was) engaged("the stereo's notice") }
                "android.backcar.action.FINISH" -> { Reverse.noticed = false; Reverse.active = lastCan }
            }
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            val can = signals.reverse
            if (signals.flags != lastFlags) { lastFlags = signals.flags; note("car flags %02x".format(lastFlags and 0xFF)) }
            if (can != lastCan) {
                lastCan = can
                val was = Reverse.active
                Reverse.active = can || Reverse.noticed
                if (can && !was) engaged("the car's reverse flag")
            }
            val st = Reverse.prop("runtime.backcar.status"); val ty = Reverse.prop("runtime.backcar.type")
            if (st != lastStatus || ty != lastType) { lastStatus = st; lastType = ty; note("stereo values: status '$st', type '$ty'") }
            handler.postDelayed(this, 250)
        }
    }

    private fun engaged(by: String) {
        if (!Reverse.auto(this)) { note("reverse engaged ($by): opening by itself is switched off"); return }
        // remember what was in front, to go back to it afterwards
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            @Suppress("DEPRECATION")
            val top = am.getRunningTasks(1).firstOrNull()
            if (top != null && top.topActivity?.packageName != packageName && top.topActivity?.packageName != Handover.STOCK) Handover.returnTo = top.id
        } catch (_: Exception) {}
        note("reverse engaged ($by): opening the screen")
        // the engine's service is told as well (it may not be up yet, and then has not heard the stereo's notice itself)
        try { startService(Intent(this, EngineService::class.java).putExtra("reverse", true)) } catch (e: Exception) { note("engine service not started: $e") }
        try { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("reverse", true)) }
        catch (e: Exception) { note("could not open the screen: $e") }
    }

    override fun onCreate() {
        super.onCreate()
        log = try { File(Pack.home(this), "reverse.log") } catch (_: Exception) { null }
        signals = CarSignals(this)
        signals.start()
        registerReceiver(notices, Reverse.filter)
        handler.post(poll)
        note("watching (opening by itself: ${if (Reverse.auto(this)) "on" else "off"})")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        try { unregisterReceiver(notices) } catch (_: Exception) {}
        signals.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
