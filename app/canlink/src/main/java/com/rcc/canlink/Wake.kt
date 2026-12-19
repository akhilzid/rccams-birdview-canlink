package com.rcc.canlink

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * Back by itself after the car has been switched off and on.
 *
 * When the car is switched off, the stereo's quick-boot manager (com.autochips.quickbootmanager) force-stops nearly
 * every app, this one among them, and Android gives a force-stopped app no notice of anything: on 17 Dec 2026 this app
 * was away for the first 23 minutes of a drive, until its icon was tapped. The same manager keeps a list of apps to
 * start when the stereo wakes, and takes entries for it in two ways (read from its code, QuickBootReceiver):
 *   - the broadcast `autochips.intent.action.RESUME_APPS` with the text extra "startapp";
 *   - the system property `sys.qb.startapp_onresume`, read again at every switch-off.
 * The text: entries parted by "%", each made of parts parted by "#"; a part is a letter, one more character, then its
 * value: P the package, A an activity of it (without A: the package's main screen). So this app enters
 * "P:<package>#A:<WakeActivity>" both ways, every time its service starts, and at the wake the stereo opens
 * WakeActivity: nothing to see, it starts the service and is gone.
 * (The manager also acts on `autochips.intent.action.TEST_APPS`: it then starts what is on the list at once.)
 */
object Wake {
    const val MANAGER = "com.autochips.quickbootmanager"
    const val PROPERTY = "sys.qb.startapp_onresume"

    fun entry(ctx: Context) = "P:" + ctx.packageName + "#A:" + WakeActivity::class.java.name

    /** Puts this app on the stereo's start-at-wake list. Returns what was done, in words. */
    fun register(ctx: Context): String {
        try { ctx.packageManager.getPackageInfo(MANAGER, 0) } catch (_: Exception) { return "no quick-boot manager here: nothing to enter this app in" }
        val mine = entry(ctx)
        val said = ArrayList<String>()
        try {
            ctx.sendBroadcast(Intent("autochips.intent.action.RESUME_APPS").setPackage(MANAGER).putExtra("startapp", mine))
            said.add("told the quick-boot manager")
        } catch (e: Throwable) { said.add("the quick-boot manager could not be told (${e.javaClass.simpleName})") }
        try {
            val sp = Class.forName("android.os.SystemProperties")
            val now = sp.getMethod("get", String::class.java, String::class.java).invoke(null, PROPERTY, "") as String
            // somebody else's entries are kept; ours is added once
            val want = if (now.isEmpty() || now == mine) mine else if (now.split("%").contains(mine)) now else "$now%$mine"
            if (want != now) sp.getMethod("set", String::class.java, String::class.java).invoke(null, PROPERTY, want)
            val after = sp.getMethod("get", String::class.java, String::class.java).invoke(null, PROPERTY, "") as String
            said.add(if (after.split("%").contains(mine)) "the system's setting holds it" else "the system's setting would not take it")
        } catch (e: Throwable) { said.add("the system's setting could not be written (${(e.cause ?: e).javaClass.simpleName})") }
        return "start at the stereo's wake: " + said.joinToString(", ")
    }
}

/** Opened by the stereo's quick-boot manager at its wake (see Wake). */
class WakeActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        try {
            startService(Intent(this, LinkService::class.java).putExtra("woken", true))
        } catch (e: Throwable) { L.i("woken by the stereo, but the reader was not started: $e") }
        finish()
    }
}
