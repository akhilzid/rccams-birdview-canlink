package com.rcc.canlink

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One place for what the app has to say: the system log, the last lines for the screen, and a file to fetch. */
object L {
    private const val TAG = "CanLink"
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val last = ArrayDeque<String>()
    @Volatile var file: File? = null

    @Synchronized
    fun i(msg: String) {
        try { Log.i(TAG, msg) } catch (_: Throwable) {}          // no Android log in the tests on a computer
        val line = clock.format(Date()) + " " + msg
        last.addLast(line)
        while (last.size > 12) last.removeFirst()
        try { file?.appendText(line + "\n") } catch (_: Exception) {}
    }

    fun e(msg: String, t: Throwable? = null) =
        i("ERROR " + msg + (if (t != null) ": " + t.javaClass.simpleName + " " + (t.message ?: "") else ""))

    @Synchronized
    fun lines(): List<String> = last.toList()
}
