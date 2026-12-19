package com.rcc.canlink

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.ResultReceiver
import android.util.Log

/**
 * Day or night told to the phone, for Android Auto's "Automatic" day/night (the owner, 19 Dec 2026: set by hand it
 * works, on automatic it "always stays in day mode"). The stereo's Android Auto receiver
 * (com.autochips.androidauto.service, build 28) announces a night sensor to the phone and never reports it: its
 * `SensorSource.reportNightModeData` is called from nowhere, and the service offers nothing to other apps for it.
 *
 * This service is a part of CAN Link that runs inside the receiver's process (`android:process` in the manifest: both
 * belong to the system user and are signed alike, so Android lets them share one). From there it finds the
 * receiver's running session and calls that report on the session's own thread, only while the session is in its
 * connected state. The stereo's program is not changed; with the setting off this service is never started and
 * nothing of CAN Link is loaded there.
 *
 * Started by LinkService with `night` (true/false) and `reply` (a ResultReceiver: what was done, for CAN Link's log).
 */
class AaNight : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        val reply = i?.getParcelableExtra<ResultReceiver>("reply")
        fun say(s: String) { Log.i("CanLink", "android auto night: $s"); try { reply?.send(0, Bundle().apply { putString("said", s) }) } catch (_: Throwable) {} }
        try {
            val night = i?.getBooleanExtra("night", false) ?: false
            val build = try { packageManager.getPackageInfo(AaNightFeed.PACKAGE, 0).versionCode } catch (_: Throwable) { -1 }
            if (build != AaNightFeed.KNOWN_BUILD) say("the stereo's receiver is build $build, not the one this was written for (${AaNightFeed.KNOWN_BUILD}): left alone")
            else {
                val roots = AaNightFeed.servicesHere()
                if (roots.isEmpty()) say("the receiver's service is not running in this process")
                else AaNightFeed.tell(roots, night, ::say)
            }
        } catch (t: Throwable) { say("failed: ${t.javaClass.simpleName} ${t.message ?: ""}") }
        stopSelf(startId)
        return START_NOT_STICKY
    }
}

/** The finding and the telling, apart from the Android service so that the finding can be tried on a computer. */
object AaNightFeed {
    const val PACKAGE = "com.autochips.androidauto.service"
    const val KNOWN_BUILD = 28
    const val GAL = "com.google.android.projection.sink.GalIntegration"
    const val CONNECTED = "q"                // the session's "ConnectedState" in build 28 (its four states are q, r, s, t)

    /** The services running in this process that belong to the receiver (by reflection: Android's list of this process's services). */
    fun servicesHere(): List<Any> {
        val c = Class.forName("android.app.ActivityThread")
        val at = c.getMethod("currentActivityThread").invoke(null) ?: return emptyList()
        val all = c.getDeclaredField("mServices").apply { isAccessible = true }.get(at) as? Map<*, *> ?: return emptyList()
        return all.values.filterNotNull().filter { it.javaClass.name.startsWith(PACKAGE) }
    }

    /**
     * Every object, reachable from `roots` through objects of the receiver's own classes (`own`: their names' start),
     * that holds one of class `gal`: pairs of (holder, the held one). At most four steps deep; lists, maps and arrays
     * on the way are looked into.
     */
    fun sessions(roots: List<Any>, own: String = PACKAGE, gal: String = GAL): List<Pair<Any, Any>> {
        val found = ArrayList<Pair<Any, Any>>()
        val seen = java.util.IdentityHashMap<Any, Boolean>()
        var level = roots
        for (depth in 0..4) {
            val next = ArrayList<Any>()
            for (o in level) {
                if (seen.put(o, true) != null) continue
                var k: Class<*>? = o.javaClass
                while (k != null && k.name.startsWith(own)) {
                    for (f in k.declaredFields) {
                        if (f.type.isPrimitive) continue
                        val v = try { f.isAccessible = true; f.get(if (java.lang.reflect.Modifier.isStatic(f.modifiers)) null else o) } catch (_: Throwable) { null } ?: continue
                        val inside: Iterable<Any?> = when (v) { is Map<*, *> -> v.values; is Iterable<*> -> v; is Array<*> -> v.asList(); else -> listOf(v) }
                        for (x in inside) {
                            if (x == null) continue
                            if (x.javaClass.name == gal) { if (found.none { it.first === o && it.second === x }) found.add(o to x) }
                            else if (x.javaClass.name.startsWith(own)) next.add(x)
                        }
                    }
                    k = k.superclass
                }
            }
            level = next
        }
        return found
    }

    /** Looked for in the class and the classes it is made from. */
    private fun field(o: Any, name: String): Any? {
        var k: Class<*>? = o.javaClass
        while (k != null) { try { return k.getDeclaredField(name).apply { isAccessible = true }.get(o) } catch (_: NoSuchFieldException) { k = k.superclass } }
        return null
    }
    private fun method(o: Any, name: String, vararg types: Class<*>): java.lang.reflect.Method? {
        var k: Class<*>? = o.javaClass
        while (k != null) { try { return k.getDeclaredMethod(name, *types).apply { isAccessible = true } } catch (_: NoSuchMethodException) { k = k.superclass } }
        return null
    }

    /**
     * Each session found is told on its own thread (where its states change, so it cannot leave the connected state
     * between the check and the call), and only when connected and with the receiver's native part made.
     */
    fun tell(roots: List<Any>, night: Boolean, say: (String) -> Unit) {
        val all = sessions(roots)
        if (all.isEmpty()) { say("no session found in the receiver"); return }
        var posted = 0
        for ((session, gal) in all) {
            val handler = method(session, "getHandler")?.invoke(session) as? Handler ?: continue      // (none: that session has ended)
            posted++
            handler.post {
                try {
                    val state = method(session, "getCurrentState")?.invoke(session)?.javaClass?.simpleName
                    val sensors = field(gal, "sensors")
                    val native = (sensors?.let { field(it, "mNativeSensorSource") } as? Long) ?: 0L
                    when {
                        state != CONNECTED -> say("no phone in the connected state (state ${state ?: "none"})")
                        sensors == null || native == 0L -> say("connected, but the receiver's sensors are not made yet")
                        else -> {
                            method(sensors, "reportNightModeData", java.lang.Boolean.TYPE)!!.invoke(sensors, night)
                            say("the phone was told " + if (night) "night" else "day")
                        }
                    }
                } catch (t: Throwable) { say("failed: ${t.javaClass.simpleName} ${(t.cause ?: t).message ?: ""}") }
            }
        }
        if (posted == 0) say("no running session in the receiver")
    }
}
