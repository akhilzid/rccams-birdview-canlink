package com.rcc.birdview

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One place for what the app has to say: the system log, the last lines for the screen, and a file to fetch. */
object L {
    private const val TAG = "Birdview"
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val last = ArrayDeque<String>()
    @Volatile var file: File? = null
    @Volatile var onLine: (() -> Unit)? = null

    @Synchronized
    fun i(msg: String) {
        Log.i(TAG, msg)
        val line = clock.format(Date()) + " " + msg
        last.addLast(line)
        while (last.size > 7) last.removeFirst()
        file?.let { append(it, line) }
        onLine?.invoke()
    }

    /**
     * A line onto a log file that is kept to about 2 MB: the full one becomes "<name>.old" (the one before that goes).
     * The files grew without end before (6 MB in four days, 19 Dec 2026): with "Always on" the app writes two lines
     * every ten seconds for as long as the car is on.
     */
    @Synchronized
    fun append(f: File, line: String) {
        try {
            var n = sizes[f.path] ?: f.length()
            if (n > LOG_MOST) { val old = File(f.path + ".old"); old.delete(); f.renameTo(old); n = 0 }
            f.appendText(line + "\n")
            sizes[f.path] = n + line.length + 1
        } catch (_: Exception) {}
    }
    const val LOG_MOST = 2L * 1024 * 1024
    private val sizes = HashMap<String, Long>()

    fun e(msg: String, t: Throwable? = null) {
        if (t != null) Log.e(TAG, msg, t)
        i("ERROR " + msg + (if (t != null) ": " + t.javaClass.simpleName + " " + (t.message ?: "") else ""))
    }

    @Synchronized
    fun lines(): List<String> = last.toList()
}
