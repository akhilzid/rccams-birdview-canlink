package com.rcc.canlink

import android.content.Context
import java.util.Locale

/**
 * The shape of Android Auto's picture (19 Dec 2026).
 *
 * The stereo's Android Auto service offers the phone picture sizes made from the stereo's whole screen (1280x720) each
 * time a phone connects, so the phone always draws 16:9, and whatever area is handed over only gets that picture
 * scaled into it. The service also reads the setting `persist.androidauto.pixelAspectRatio` at each connection and
 * passes it on to the phone: the picture's pixels are then taken as that much wider than high, and the phone lays
 * Android Auto out for a screen of another shape. Stretched into an area of that shape the picture looks right. The
 * stock Android Auto app writes the value itself from the screen's size when its service is made (1280x720: "1",
 * 1280x800: "0.895", 1024x600: "0.93"): about the area's width to height against 16:9.
 *
 * The phone does honour it (seen 19 Dec 2026: told 0.915, shown 960x590, Android Auto's round buttons 50 x 50 px).
 *
 * So: this app writes the value for its own area and keeps it written (the stock app writes "1" again whenever its
 * process starts); the phone is told at its next connection. One value holds for a whole connection, which is why
 * there is one layout for it and not two.
 */
object AaShape {
    const val PROP = "persist.androidauto.pixelAspectRatio"
    const val PLAIN = "1"
    // the home's one layout for Android Auto: from the strip of readings to the right edge, from the top bar to the bottom bar
    // (the bottom bar is 60 high; the home can hide it: the setting "Home without the bottom bar")
    const val X = 304; const val Y = 70; const val W = 960
    fun highMost(noBar: Boolean) = (if (noBar) 720 else 660) - Y

    /** The value for an area: its width to height against the picture's own 16:9. */
    fun ratioFor(w: Int, h: Int): String = String.format(Locale.US, "%.3f", (w.toDouble() / h) / (16.0 / 9.0))

    /** The height at which a picture drawn for `ratio` looks right when shown `w` wide. */
    fun heightFor(w: Int, ratio: Float): Int = Math.round(w / (16f / 9f * ratio))

    /**
     * The value to keep written: the home's own area's while the home shows Android Auto (`fitted`), else the plain
     * one, so that the stock Android Auto app's own full screen gets the picture it is made for.
     */
    fun wanted(fitted: Boolean, noBar: Boolean): String = if (fitted) ratioFor(W, highMost(noBar)) else PLAIN

    fun read(): String? = try {
        (Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, PROP) as? String)?.takeIf { it.isNotEmpty() }
    } catch (_: Throwable) { null }

    /** Null when written, else why not. */
    fun write(v: String): String? = try {
        Class.forName("android.os.SystemProperties").getMethod("set", String::class.java, String::class.java).invoke(null, PROP, v); null
    } catch (e: Throwable) { "${e.javaClass.simpleName} ${e.cause ?: e.message}" }

    /**
     * Is a phone connected to Android Auto now? Asked of the stereo's own AndroidAutoManager (in
     * /system/framework/autochips-framework.jar, the one its device manager in com.flyaudio.settings uses):
     * getConnectedDevices() not empty. Null when it cannot be asked. A binder call: not on the main thread.
     */
    fun phoneConnected(ctx: Context): Boolean? {
        val c = Class.forName("com.autochips.androidauto.AndroidAutoManager")
        val m = manager ?: c.getMethod("getDefaultManager", Context::class.java).invoke(null, ctx.applicationContext).also { manager = it }
        return (c.getMethod("getConnectedDevices").invoke(m) as? List<*>)?.isNotEmpty()
    }
    @Volatile private var manager: Any? = null
}
