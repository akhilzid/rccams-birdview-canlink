package com.rcc.canlink

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Notes in the log when the main thread (the home, its Android Auto picture, the service's ticks) is held up: a
 * ping is posted to it every 100 ms, and when one is not answered within 300 ms the main thread's stack is written
 * down, once for each hold-up, with how long it lasted. For the Android Auto tests, when the Wi-Fi is gone and only
 * the log can tell (the owner, 18 Dec 2026: "Android Auto and other items in screen look frozen").
 */
object StallWatch {
    private const val LATE_MS = 300L
    @Volatile private var answeredAt = 0L
    @Volatile private var started = false

    fun start() {
        if (started) return
        started = true
        val main = Handler(Looper.getMainLooper())
        val mainThread = Looper.getMainLooper().thread
        answeredAt = SystemClock.elapsedRealtime()
        Thread({
            var postedAt = 0L
            var stuckSince = 0L          // when the hold-up began (0: none)
            var where = ""
            var held = 0; var heldMs = 0L; var countedAt = SystemClock.elapsedRealtime()
            while (true) {
                try { Thread.sleep(100) } catch (_: InterruptedException) { return@Thread }
                val now = SystemClock.elapsedRealtime()
                if (answeredAt >= postedAt) {
                    if (stuckSince != 0L) {
                        val ms = now - stuckSince
                        held++; heldMs += ms
                        L.i("main thread held up %d ms, at: %s".format(ms, where))
                        stuckSince = 0L
                    }
                    postedAt = now
                    main.post { answeredAt = SystemClock.elapsedRealtime() }
                } else if (stuckSince == 0L && now - postedAt > LATE_MS) {
                    stuckSince = postedAt
                    where = mainThread.stackTrace.take(8).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                }
                if (now - countedAt > 600_000) {
                    if (held > 0) L.i("main thread: %d hold-ups over 300 ms in the last 10 minutes, %.1f s in all".format(held, heldMs / 1000.0))
                    held = 0; heldMs = 0; countedAt = now
                }
            }
        }, "stall-watch").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }.start()
    }
}
