package com.rcc.birdview

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log

/**
 * Runs in a process of its own. The main screen hands it a token when it takes the cameras; when the main
 * process dies, or asks for it, the stock app is switched on again from here.
 */
class GuardService : Service() {
    @Volatile private var watched: IBinder? = null
    @Volatile private var busy = false

    private fun giveBack(why: String) {
        if (busy) return
        busy = true
        Thread {
            val r = Handover.giveBack(applicationContext) { watched != null }
            Log.i("Birdview", "guard ($why): $r")
            busy = false
            if (watched == null) stopSelf()
        }.start()
    }

    private val death = IBinder.DeathRecipient { watched = null; giveBack("the app's process ended") }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "watch" -> {
                val b = intent.extras?.getBinder("token")
                try { watched?.unlinkToDeath(death, 0) } catch (_: Exception) {}
                watched = b
                try { b?.linkToDeath(death, 0) } catch (e: Exception) { watched = null; giveBack("the app's process was gone already") }
            }
            "giveback" -> {
                // The screen was left. While a give-back is already under way, a screen that merely got covered
                // (by the stock app's own start-up screens, or by our sending them away) still counts as wanted:
                // only one that was really closed is given up.
                if (busy && !intent.getBooleanExtra("closed", true)) return START_NOT_STICKY
                try { watched?.unlinkToDeath(death, 0) } catch (_: Exception) {}
                watched = null
                giveBack("asked")
            }
            else -> if (watched == null) giveBack("started without a task")
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

/** When the stereo starts: start the reverse watcher, and if the stock app is still off from an earlier run of ours, switch it on. */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        // (only the two it is entered for: a broadcast addressed to it by name could carry anything)
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != "autochips.intent.action.QB_POWERON") return
        try { ctx.startService(Intent(ctx, ReverseService::class.java)) } catch (e: Exception) { Log.i("Birdview", "reverse watch not started: $e") }
        // the engine is started too: with "always on" it takes the cameras at once; otherwise it only gets itself
        // ready (tables read, drawing context made), so that the picture is there sooner when reverse comes
        try { ctx.startService(Intent(ctx, EngineService::class.java)) } catch (e: Exception) { Log.i("Birdview", "engine service not started: $e") }
        if (!Handover.stockOff(ctx) || EngineService.always(ctx)) return
        Log.i("Birdview", "${intent.action}: the stock app was left off, switching it on")
        try { ctx.startService(Intent(ctx, GuardService::class.java).setAction("giveback")) } catch (e: Exception) { Log.i("Birdview", "guard not started: $e") }
    }
}
