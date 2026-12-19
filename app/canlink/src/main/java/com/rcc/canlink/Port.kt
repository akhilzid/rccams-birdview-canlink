package com.rcc.canlink

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * The adapter's serial line on the stereo, or a recording of it played back.
 *
 * On the Tiago EV's stereo the adapter is on /dev/ttyS3 at 38400 baud, and the device file is open to every app.
 * The line must be set by exact numbers: this stereo's `stty` leaves stray high bits in the input flags when
 * given flag words, and its serial driver takes those as its own software flow control, which swallows every
 * byte 0x11 (found 17 Dec 2026: the adapter's version message came out one byte short).
 */
/** `before`: run on the line's own thread before it is opened (the stereo's own reader is switched off there, which takes up to 2-3 s). */
class Port(private val path: String, private val replayBytesPerSecond: Int = 0, private val before: (() -> Unit)? = null, private val onBytes: (ByteArray, Int) -> Unit) {
    @Volatile var open = false; private set
    @Volatile var error: String? = null; private set
    @Volatile var bytesIn = 0L; private set
    @Volatile private var stopping = false
    private var input: FileInputStream? = null
    private var output: FileOutputStream? = null
    private var thread: Thread? = null

    fun start() {
        stopping = false
        thread = Thread({ run() }, "adapter-line").apply { isDaemon = true; start() }
    }

    private fun run() {
        val buf = ByteArray(2048)
        try {
            before?.invoke()
            if (stopping) return
            if (replayBytesPerSecond <= 0) {
                val said = setUp(path)
                if (said != null) { error = said; L.i("adapter's line: $said"); return }
                output = FileOutputStream(path)
            }
            val inp = FileInputStream(path); input = inp
            open = true; error = null
            L.i(if (replayBytesPerSecond > 0) "playing the recording $path at $replayBytesPerSecond bytes a second" else "adapter's line $path open")
            val t0 = System.nanoTime(); var played = 0L
            while (!stopping) {
                val n = if (replayBytesPerSecond > 0) inp.read(buf, 0, minOf(buf.size, maxOf(16, replayBytesPerSecond / 20))) else inp.read(buf)
                if (n < 0) { if (replayBytesPerSecond > 0) L.i("the recording has ended"); break }
                if (n == 0) continue
                bytesIn += n
                onBytes(buf, n)
                if (replayBytesPerSecond > 0) {
                    played += n
                    val due = t0 + played * 1_000_000_000L / replayBytesPerSecond
                    val wait = (due - System.nanoTime()) / 1_000_000L
                    if (wait > 0) Thread.sleep(wait)
                }
            }
        } catch (e: Throwable) {
            if (!stopping) { error = e.javaClass.simpleName + " " + (e.message ?: ""); L.e("adapter's line", e) }
        } finally {
            open = false
            try { input?.close() } catch (_: Exception) {}
            try { output?.close() } catch (_: Exception) {}
            input = null; output = null
        }
    }

    /** Sends a whole message to the adapter. False if the line is not open (or this is a recording). */
    @Synchronized
    fun write(b: ByteArray): Boolean = try {
        val o = output
        if (o == null) false else { o.write(b); o.flush(); true }
    } catch (e: Throwable) { L.e("writing to the adapter", e); false }

    fun stop() {
        stopping = true
        try { input?.close() } catch (_: Exception) {}
        thread = null
    }

    companion object {
        const val TTY = "/dev/ttyS3"
        /** 38400 baud, 8 bits, no parity, nothing translated, nothing swallowed: the line's settings as `stty -g` prints them. */
        const val SETTINGS = "0:0:8bf:0:3:1c:7f:15:4:0:1:0:11:13:1a:0:12:f:17:16:0:0:0"

        /** Sets the line and checks that the settings took. Returns null when all is well, else what went wrong. */
        fun setUp(path: String): String? {
            if (!File(path).exists()) return "no $path on this device"
            return try {
                val set = Runtime.getRuntime().exec(arrayOf("stty", "-F", path, SETTINGS)); set.waitFor()
                val p = Runtime.getRuntime().exec(arrayOf("stty", "-F", path, "-g"))
                val now = p.inputStream.bufferedReader().readText().trim(); p.waitFor()
                if (now == SETTINGS) null else "the line's settings did not take (now \"$now\")"
            } catch (e: Throwable) { "the line could not be set: ${e.javaClass.simpleName} ${e.message}" }
        }
    }
}
