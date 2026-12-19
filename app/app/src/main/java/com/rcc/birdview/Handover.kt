package com.rcc.birdview

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * Taking the cameras from the stock 360 app and giving them back.
 *
 * The stock app (com.baony.avm360) is a permanent system app and holds the four-camera picture whenever the stereo
 * is awake; the camera service ranks it above any app on the screen, so it has to be out of the way. Measured on
 * the unit (15 Dec 2026): switched off and its process ended, it comes back idle and leaves the cameras alone;
 * switched on and its process ended, it comes back, takes the cameras, records again and shows its own screen.
 * Both need a system app: this one is signed with the unit's platform key and shares the system's user id, which
 * is also why it may end the stock app's process (same user id).
 */
object Handover {
    const val STOCK = "com.baony.avm360"
    private const val STOCK_SERVICE = "com.baony.ui.service.AVMCanBusService"
    private const val TAG = "Birdview"

    /** The task that was in front when reverse opened our screen (set by ReverseService): gone back to afterwards. */
    @Volatile var returnTo = -1


    fun stockOff(ctx: Context): Boolean = try {
        val s = ctx.packageManager.getApplicationEnabledSetting(STOCK)
        s == PackageManager.COMPONENT_ENABLED_STATE_DISABLED || s == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
    } catch (e: Exception) { false }

    private fun stockPids(ctx: Context): List<Int> {
        val out = ArrayList<Int>()
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            for (p in am.runningAppProcesses ?: emptyList()) if (p.processName == STOCK || p.processName.startsWith("$STOCK:")) out.add(p.pid)
        } catch (_: Exception) {}
        if (out.isEmpty()) try {
            for (d in File("/proc").listFiles() ?: emptyArray()) {
                val pid = d.name.toIntOrNull() ?: continue
                val name = try { File(d, "cmdline").readText().substringBefore('\u0000') } catch (_: Exception) { continue }
                if (name == STOCK || name.startsWith("$STOCK:")) out.add(pid)
            }
        } catch (_: Exception) {}
        return out
    }

    private fun endStock(ctx: Context): List<Int> {
        val pids = stockPids(ctx)
        for (pid in pids) Process.killProcess(pid)
        return pids
    }

    /** Switches the stock app off and ends its process. Returns a line saying what happened. */
    fun take(ctx: Context): String {
        return try {
            if (ctx.packageManager.getApplicationInfo(STOCK, 0) == null) return "no stock app here"
            ctx.packageManager.setApplicationEnabledSetting(STOCK, PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, 0)
            val pids = endStock(ctx)
            // No waiting for the old process to be gone (that cost over a second, measured 15 Dec 2026): the engine
            // tries the cameras at once and again every 200 ms until they are free.
            "stock app switched off (ended process ${pids.joinToString()})"
        } catch (e: PackageManager.NameNotFoundException) {
            "no stock app here"
        } catch (e: Throwable) {
            "stock app could not be switched off: ${e.javaClass.simpleName} ${e.message}"
        }
    }

    /** How long the stock app shows its own screens after it starts (a welcome screen, then the 360 view), ms. */
    private const val STARTING = 9500L

    private fun busyFile(ctx: Context) = File(ctx.filesDir, "giveback_until")

    /**
     * Milliseconds for which the stock app is still starting up after a give-back (0 when none is under way). Our
     * screen, opened in that time, waits before it takes the cameras: taken at once, the two starts crossed and
     * the screen ended up behind the stock app's or on the home screen (seen on the unit, three tries).
     */
    fun busyFor(ctx: Context): Long = try {
        (busyFile(ctx).readText().trim().toLong() - System.currentTimeMillis()).coerceIn(0, STARTING + 2000)
    } catch (_: Exception) { 0 }

    private fun setBusy(ctx: Context, forMs: Long) {
        try { busyFile(ctx).writeText((if (forMs > 0) System.currentTimeMillis() + forMs else 0).toString()) } catch (_: Exception) {}
    }

    /**
     * Switches the stock app back on if it is off, restarts it, and sends its own screens away to the home screen
     * as they come up. Does nothing when the stock app is on already, so it is safe to call twice.
     * `openAgain`: our screen has been opened again since this was asked for. Before the stock app is switched on
     * that simply calls it off; after, the stock app is let through its start, its screens are left alone, and our
     * screen is brought forward when it has settled.
     */
    fun giveBack(ctx: Context, openAgain: () -> Boolean = { false }): String {
        return try {
            if (!stockOff(ctx)) return "stock app is on"
            if (openAgain()) return "our screen is open again: stock app left off"
            setBusy(ctx, STARTING)
            ctx.packageManager.setApplicationEnabledSetting(STOCK, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, 0)
            Thread.sleep(300)
            val pids = endStock(ctx)                         // a permanent app: the system starts it again at once
            if (pids.isEmpty()) try { ctx.startService(Intent().setComponent(ComponentName(STOCK, STOCK_SERVICE))) } catch (e: Exception) { Log.i(TAG, "starting the stock app: $e") }
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val began = SystemClock.elapsedRealtime()
            var sent = 0
            val homePkg = try { ctx.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName } catch (_: Exception) { null }
            while (SystemClock.elapsedRealtime() < began + 25000 && sent < 4) {
                Thread.sleep(500)
                val now = SystemClock.elapsedRealtime()
                // Opened again: either the screen told the guard so, or (when the stock app's screen landed on it
                // before it was even created, seen with a reopen 8 s after closing) its task lies above the home
                // screen's in the list of what was last in front.
                @Suppress("DEPRECATION")
                val tasks = try { am.getRunningTasks(6) } catch (_: Exception) { emptyList() }
                val ours = tasks.indexOfFirst { it.baseActivity?.packageName == ctx.packageName }
                val home = tasks.indexOfFirst { it.baseActivity?.packageName == homePkg }
                if (openAgain() || (ours >= 0 && (home < 0 || ours < home))) {
                    if (now < began + STARTING) continue
                    ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    return "stock app switched on again; our screen had been opened again meanwhile: brought it forward"
                }
                if (now < began + 5000) continue
                val top = tasks.firstOrNull()?.topActivity
                if (top?.packageName == STOCK) {
                    if (Reverse.active) continue                 // reversing: the stock app's view is wanted now, leave it
                    Thread.sleep(1200)
                    if (openAgain() || Reverse.active) continue
                    // back to what was in front before reverse opened our screen, else to the home screen
                    var back = false
                    if (returnTo >= 0) try {
                        @Suppress("DEPRECATION")
                        if (am.getRunningTasks(12).any { it.id == returnTo }) { am.moveTaskToFront(returnTo, 0); back = true }
                    } catch (_: Exception) {}
                    if (!back) ctx.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    sent++
                }
            }
            "stock app switched on again (ended process ${pids.joinToString()})" + (if (sent > 0) ", its screen sent away $sent time(s)" else "")
        } catch (e: Throwable) {
            "stock app could not be switched on: ${e.javaClass.simpleName} ${e.message}"
        } finally {
            setBusy(ctx, 0)
            returnTo = -1
        }
    }
}
