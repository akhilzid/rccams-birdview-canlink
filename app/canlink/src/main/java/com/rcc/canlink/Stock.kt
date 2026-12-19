package com.rcc.canlink

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import java.io.File

/**
 * The stereo's own reader of the adapter's line: the service `DataService` of com.flyaudio.carservice, in a process
 * of its own (":dataService"). Two readers on one serial line would split the bytes between them, so while this app
 * reads the line that service is switched off and its process ended; switched on again, it starts when one of the
 * stereo's apps next asks for it (seen 17 Dec 2026: started cold it does not read; it reads once an app connects).
 * Needs a system app (same user id as that service).
 */
object Stock {
    const val PKG = "com.flyaudio.carservice"
    private const val SERVICE = "com.flyaudio.carservice.DataService"
    private const val PROCESS = "$PKG:dataService"

    fun present(ctx: Context) = try { ctx.packageManager.getApplicationInfo(PKG, 0); true } catch (_: Exception) { false }

    fun isOff(ctx: Context): Boolean = try {
        ctx.packageManager.getComponentEnabledSetting(ComponentName(PKG, SERVICE)) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    } catch (_: Exception) { false }

    /** The reader's process ids, asked of the system (one call); the scan of /proc when it cannot be asked. */
    private fun readerPids(ctx: Context): List<Int> {
        val list = try { (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).runningAppProcesses } catch (_: Exception) { null }
        return if (list.isNullOrEmpty()) readerPids() else list.filter { it.processName == PROCESS }.map { it.pid }
    }

    private fun readerPids(): List<Int> {
        val out = ArrayList<Int>()
        for (d in File("/proc").listFiles() ?: emptyArray()) {
            val pid = d.name.toIntOrNull() ?: continue
            val name = try { File(d, "cmdline").readText().substringBefore('\u0000') } catch (_: Exception) { continue }
            if (name == PROCESS) out.add(pid)
        }
        return out
    }

    /** Switches the stereo's reader off and ends its process. Returns a line saying what happened. */
    fun off(ctx: Context): String = try {
        if (!present(ctx)) "no car service of the stereo's here" else {
            ctx.packageManager.setComponentEnabledSetting(ComponentName(PKG, SERVICE), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            // Ending the process is not enough: other apps of the stereo hold connections to the service, and Android
            // starts it again for them, switched off or not (seen on the stereo, 17 Dec 2026: back within a second
            // and reading the line beside us). Stopping the whole package drops those connections.
            val pids = readerPids(ctx)
            val how = stopPackage(ctx)
            for (p in readerPids(ctx)) Process.killProcess(p)
            "the stereo's own reader switched off" + (if (pids.isEmpty()) " (it was not running)" else " (process ${pids.joinToString()})") + ", its package stopped $how"
        }
    } catch (e: Throwable) { "the stereo's own reader could not be switched off: ${e.javaClass.simpleName} ${e.message}" }

    private fun stopPackage(ctx: Context): String = try {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        android.app.ActivityManager::class.java.getMethod("forceStopPackage", String::class.java).invoke(am, PKG)
        "by the system"
    } catch (e: Throwable) {
        try { Runtime.getRuntime().exec(arrayOf("am", "force-stop", PKG)).waitFor(); "by command" } catch (e2: Throwable) { "FAILED (${e.javaClass.simpleName}, ${e2.javaClass.simpleName})" }
    }

    /** True while the stereo's reader is running although it should be off: two readers would split the line's bytes. */
    fun readerRunning() = readerPids().isNotEmpty()

    /**
     * The same, asked of the system (one call) instead of reading every process's command line: the scan of /proc
     * read about 400 files and filled the system log with ~450 refused-access lines each time (seen 18 Dec 2026,
     * every 2 s, on the main thread). The scan is kept for when the system cannot be asked.
     */
    fun readerRunning(ctx: Context): Boolean = try {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val list = am.runningAppProcesses
        if (list.isNullOrEmpty()) readerRunning() else list.any { it.processName == PROCESS }
    } catch (_: Throwable) { readerRunning() }

    /** Switches the stereo's reader on again; it starts when one of the stereo's apps next connects to it. */
    fun on(ctx: Context): String = try {
        if (!present(ctx)) "no car service of the stereo's here" else {
            ctx.packageManager.setComponentEnabledSetting(ComponentName(PKG, SERVICE), PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
            "the stereo's own reader switched on again"
        }
    } catch (e: Throwable) { "the stereo's own reader could not be switched on: ${e.javaClass.simpleName} ${e.message}" }
}
