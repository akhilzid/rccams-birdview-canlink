package com.rcc.canlink

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File

/**
 * The light of the stereo's own buttons (20 Dec 2026, the user: "light the backlight if that was off and touched any
 * buttons in it", then "Is there any option to control the back light brightness too?").
 *
 * What the stereo has, read from its system (flyaudio.jar, FlySettings) and tried on it:
 *  - On and off: `McuServiceManager.setPanelKeyLightEnable(c)` (part of the system, on the boot class path) sends
 *    FF 55 04 03 0A c to the stereo's own control chip: 0 off, 1 on, 2 follow the car's lamps. Settings puts its own
 *    choice back by sending "on" or "off" as the headlamps are, then 1 (its mode 1, always on) or 2 (any other mode, the
 *    default: with the lamps). Tried from adb on 20 Dec 2026 19:58: on for 5 s, then off and 2; the user saw it light.
 *  - A press on the panel: the buttons are one wire read by voltage, and the control chip reports each reading as
 *    FF 55 06 00 AD 00 <hi> <lo> <sum>: about 0x09xx while volume down was held, 0x0CE4 when let go (seen 19:54:35).
 *    The stereo gives these to no app outside its "learn the keys" mode (which switches the buttons' work off), but its
 *    service writes every message from the chip into the system log (tag McuDataAnalysisManager), and this app, being
 *    the system's own user, may read that log.
 *  - No brightness: the stereo has no call for it. Settings writes a colour into /sys/class/leds/{red,green,blue}/brightness
 *    (0-255, all 255), but a strength slider scaling those (CAN Link 0.34.0-0.34.1) changed nothing the user could see,
 *    even at 13 of 255 (20 Dec 2026 20:11): taken out again, the three put back to 255.
 */
class KeyLight(private val prefs: SharedPreferences) {
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    private var reader: Thread? = null
    @Volatile private var proc: Process? = null
    private var lit = false
    private var presses = 0
    private var saidPress = false

    fun start() {
        if (running) return
        running = true
        reader = Thread({ readLog() }, "key light").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try { proc?.destroy() } catch (_: Exception) {}
        ui.removeCallbacks(restore)
        if (lit) restore.run()
    }

    private fun readLog() {
        while (running) {
            try {
                val p = ProcessBuilder("logcat", "-v", "raw", "-T", "1", "-s", "$LOG_TAG:I", "$KEY_TAG:D").redirectErrorStream(true).start()
                proc = p
                L.i("button light: watching the stereo's buttons")
                p.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (!running) break
                        val k = panelKeyOf(line)
                        if (k != null) { ui.post { pressed(0x10000 or k) }; continue }
                        val v = adOf(line) ?: continue
                        if (v < PRESSED_BELOW) ui.post { pressed(v) }
                    }
                }
            } catch (e: Exception) {
                L.i("button light: the system log could not be read (${e.javaClass.simpleName} ${e.message})")
            }
            if (running) try { Thread.sleep(10_000) } catch (_: InterruptedException) {}
        }
    }

    /** A button of the stereo is held (its voltage [v]). */
    fun pressed(v: Int) {
        presses++
        if (!saidPress) { saidPress = true; L.i("button light: first press seen (" + (if (v >= 0x10000) "panel key ${v and 0xFFFF}" else "reading %04X".format(v)) + ")") }
        if (!prefs.getBoolean(PREF_TOUCH, true)) return
        if (!lit) {
            val head = headLamp()
            val mode = mode()
            if (mode == 1 || head == true) return          // the light is on already
            if (!setKey(1)) return
            lit = true
        }
        ui.removeCallbacks(restore); ui.postDelayed(restore, LIT_MS)
    }

    /** The owner's own choice back, as the stereo's Settings sends it. */
    private val restore = Runnable {
        lit = false
        val head = headLamp() == true
        setKey(if (head) 1 else 0)
        setKey(if (mode() == 1) 1 else 2)
    }

    private fun mcu(): Any? = try { Class.forName("com.flyaudio.mcu.McuServiceManager").getMethod("getIns").invoke(null) } catch (e: Throwable) { said("the stereo's control service", e); null }

    private fun setKey(v: Int): Boolean = try {
        val m = mcu()
        if (m == null) false else { m.javaClass.getMethod("setPanelKeyLightEnable", Char::class.javaPrimitiveType).invoke(m, v.toChar()); true }
    } catch (e: Throwable) { said("setting the light", e); false }

    private fun headLamp(): Boolean? = try { mcu()?.let { it.javaClass.getMethod("getHeadLampStatus").invoke(it) as? Boolean } } catch (e: Throwable) { said("the headlamps", e); null }

    /** Settings' light mode: 1 always on; anything else (0 when never chosen) with the car's lamps. */
    private fun mode(): Int {
        val json = try {
            val db = Class.forName("com.flyaudio.config.ConfigDbManager").getMethod("getIns").invoke(null)
            db?.javaClass?.getMethod("getCurrentConfig", String::class.java)?.invoke(db, "ButtonLightConfig") as? String
        } catch (e: Throwable) { said("Settings' light choice", e); null }
            ?: try { File(DEFAULT_CONFIG).readText() } catch (_: Exception) { null }
        return try { if (json == null) 0 else JSONObject(json).optInt("buttonLightMode", 0) } catch (_: Exception) { 0 }
    }

    private val saidWhat = HashSet<String>()
    private fun said(what: String, e: Throwable) { if (saidWhat.add(what)) L.i("button light: $what: ${e.javaClass.simpleName} ${e.message}") }

    fun line() = "button light: ${if (lit) "lit by a press" else "as set"}, $presses readings of a press"

    companion object {
        const val PREF_TOUCH = "keylight_touch"
        const val LIT_MS = 10_000L
        /** Readings below this are a button held; 0x0CE4 is none. */
        const val PRESSED_BELOW = 0x0C00
        const val LOG_TAG = "McuDataAnalysisManager"
        /** The stereo's key service: every key it sees ("intercept keyCode = 324     policyFlags = 570425344"). */
        const val KEY_TAG = "PwmKeyEventIntercept"
        private const val FLAG_INJECTED = 0x01000000
        const val DEFAULT_CONFIG = "/system/etc/config/8257_Public/ButtonLightConfig/ButtonLightConfig.flyconf"

        /** The panel's reading from a line of the stereo's log ("... ff550600ad000933ef"), or null when the line is no such message. */
        fun adOf(line: String): Int? {
            val i = line.indexOf("ff550600ad")
            if (i < 0 || line.length < i + 18) return null
            val h = line.substring(i, i + 18)
            val b = try { IntArray(9) { h.substring(it * 2, it * 2 + 2).toInt(16) } } catch (_: NumberFormatException) { return null }
            if (b.slice(2..7).sum() and 0xFF != b[8]) return null   // the chip's sum: the bytes after FF 55 (06+00+AD+00+09+33 = EF)
            return (b[6] shl 8) or b[7]
        }

        /**
         * A key of the stereo's own panel from a line of its key service, or null. The panel's buttons come as keys of
         * their own (322-324 seen, then Back and Home) with flags 0x22000000; the steering wheel's, already seen through
         * the control chip, come again as keys the system made (0x2B000000, the "injected" flag): left out (seen
         * 20 Dec 2026 20:06-20:07).
         */
        fun panelKeyOf(line: String): Int? {
            if (!line.contains("intercept keyCode")) return null
            val m = Regex("""keyCode = (\d+)\s+policyFlags = (-?\d+)""").find(line) ?: return null
            val flags = m.groupValues[2].toLongOrNull()?.toInt() ?: return null
            if (flags and FLAG_INJECTED != 0) return null
            return m.groupValues[1].toIntOrNull()
        }

    }
}
