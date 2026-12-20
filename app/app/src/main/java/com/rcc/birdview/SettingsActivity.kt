package com.rcc.birdview

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The settings: everything that is chosen once and then left alone, off the main screen (the owner's wish,
 * 16 Dec 2026; the layout is the picture they agreed to, a mock-up not included).
 *
 * Choices live in the app's preferences ("settings"), except the few the guard's process reads too, which are
 * files (always on, open in reverse, the clock correction). Most take effect at once.
 */
class SettingsActivity : Activity() {
    private lateinit var pane: LinearLayout
    private lateinit var nav: LinearLayout
    private val sections = listOf("Behaviour", "Look", "Recording", "Car", "About", "Diagnostics")
    private var current = 0
    private val prefs get() = Engine.prefs

    private fun px(v: Int) = Ui.px(this, v)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        Engine.init(this)
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF0B0D10.toInt()) }
        nav = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.PANEL); setPadding(0, px(18), 0, 0) }
        nav.addView(Ui.text(this, "Bird view", 24f, bold = true).apply { setPadding(px(26), px(6), 0, px(18)) })
        sections.forEachIndexed { i, name ->
            nav.addView(Ui.text(this, name, 22f).apply {
                setPadding(px(26), 0, 0, 0); gravity = Gravity.CENTER_VERTICAL
                setOnClickListener { show(i) }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(62)))
        }
        root.addView(nav, FrameLayout.LayoutParams(px(300), FrameLayout.LayoutParams.MATCH_PARENT))
        pane = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(34), px(20), px(34), px(30)) }
        root.addView(ScrollView(this).apply { addView(pane) }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT).apply { leftMargin = px(300) })
        root.addView(Ui.key(this, "Done").apply { setOnClickListener { finish() } },
            FrameLayout.LayoutParams(px(110), px(50), Gravity.END or Gravity.TOP).apply { rightMargin = px(22); topMargin = px(16) })
        setContentView(root)
        root.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        show(sections.indexOf(intent.getStringExtra("section") ?: "Behaviour").coerceAtLeast(0))
    }

    // The settings page counts as our screen: the cameras stay with this app while it is open.
    override fun onStart() { super.onStart(); EngineService.screen(true) }
    override fun onStop() { EngineService.screen(false); super.onStop() }

    private fun show(i: Int) {
        current = i
        for (k in sections.indices) {
            val v = nav.getChildAt(k + 1) as TextView
            v.setBackgroundColor(if (k == i) Ui.ROW else 0)
            v.setTextColor(if (k == i) Ui.TEXT else 0xFFAAB4C0.toInt())
        }
        pane.removeAllViews()
        when (sections[i]) {
            "Behaviour" -> behaviour()
            "Look" -> look()
            "Recording" -> recording()
            "Car" -> car()
            "About" -> about()
            else -> diagnostics()
        }
    }

    // ---- the rows ---------------------------------------------------------------------------------------------

    private fun head(s: String) {
        pane.addView(Ui.text(this, s.uppercase(Locale.US), 16f, Ui.TEAL, bold = true).apply { setPadding(0, px(if (pane.childCount == 0) 4 else 22), 0, px(4)); letterSpacing = 0.06f })
    }

    private fun row(title: String, sub: String?, right: View?, onTap: (() -> Unit)? = null): LinearLayout {
        val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = px(66) }
        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        words.addView(Ui.text(this, title, 22f))
        if (sub != null) words.addView(Ui.text(this, sub, 15f, Ui.DIM).apply { setPadding(0, px(2), 0, 0) })
        line.addView(words, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (right != null) line.addView(right)
        if (onTap != null) line.setOnClickListener { onTap() }
        pane.addView(line)
        pane.addView(View(this).apply { setBackgroundColor(0xFF222A35.toInt()) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, px(1))))
        return line
    }

    private fun switch(title: String, sub: String?, get: () -> Boolean, set: (Boolean) -> Unit) {
        val t = Toggle(this); t.on = get()
        val flip = { val v = !t.on; set(v); t.on = get() }
        t.setOnClickListener { flip() }
        row(title, sub, t.also { it.layoutParams = LinearLayout.LayoutParams(px(64), px(34)) }) { flip() }
    }

    private fun <T> choice(title: String, sub: String?, options: List<Pair<String, T>>, get: () -> T, set: (T) -> Unit) {
        fun label() = options.firstOrNull { it.second == get() }?.first ?: get().toString()
        val k = Ui.key(this, label(), 20f)
        val pick = {
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle(title)
                .setSingleChoiceItems(options.map { it.first }.toTypedArray(), options.indexOfFirst { it.second == get() }) { d, which ->
                    set(options[which].second); k.text = label(); d.dismiss()
                }.setNegativeButton("Cancel", null).show()
            Unit
        }
        k.setOnClickListener { pick() }
        row(title, sub, k.also { it.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(46)) }) { pick() }
    }

    private fun action(title: String, sub: String?, button: String, act: (TextView) -> Unit) {
        val k = Ui.key(this, button, 20f)
        k.setOnClickListener { act(k) }
        row(title, sub, k.also { it.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(46)) })
    }

    private fun info(title: String, value: String) { row(title, value, null) }

    private fun pref(key: String, def: Boolean, apply: (Boolean) -> Unit = {}): Pair<() -> Boolean, (Boolean) -> Unit> =
        Pair({ prefs.getBoolean(key, def) }, { v -> prefs.edit().putBoolean(key, v).apply(); apply(v); Engine.requestRender() })

    // ---- the pages --------------------------------------------------------------------------------------------

    private fun behaviour() {
        head("Behaviour")
        switch("Always on", "This app keeps the cameras and records whenever the ignition is on; the stock 360 app stays off", { EngineService.always(this) }) { on ->
            EngineService.setAlways(this, on)
            L.i(if (on) "always on: this app keeps the cameras; the stock app stays off" else "always on switched off: the stock app gets the cameras back when our screen is left")
        }
        switch("Open in reverse", "The rear view comes up by itself when reverse is engaged", { Reverse.auto(this) }) { Reverse.setAuto(this, it) }
        pref("sides", true).let { (g, s) -> switch("Side view with the indicator", null, g, s) }
        choice("Side view stays after the indicator", null, listOf("goes at once" to 0, "1 s" to 1, "2 s" to 2, "3 s" to 3, "5 s" to 5),
            { prefs.getInt("side_linger_s", 0) }) { prefs.edit().putInt("side_linger_s", it).apply() }
        pref("float", true).let { (g, s) -> switch("Floating window over other apps", "Rear view in reverse, side view with the indicator, while another app is in front", g, s) }
        pref("door_warn", true).let { (g, s) -> switch("Warn when a door is open while moving", "A red notice over the screen, also over other apps, when a door or the boot is open above 5 km/h", g, s) }
    }

    private fun look() {
        choice("Rest when the stereo is hot", "Cameras, recording and screen off above this at the stereo's processor, back ten degrees lower. Never in reverse. Now: " + (EngineService.cpuC.let { if (it.isNaN()) "not read yet" else "%.0f °C".format(it) }),
            listOf("Off" to 0, "75 °C" to 75, "80 °C" to 80, "85 °C" to 85, "90 °C" to 90, "95 °C" to 95),
            { prefs.getInt("heat_limit", EngineService.HEAT_LIMIT_DEFAULT) }) { prefs.edit().putInt("heat_limit", it).apply() }
        head("Look")
        pref("car_shown", true) { Engine.renderer.carOpacity = if (it) 1f else 0f }.let { (g, s) -> switch("Car's picture in the bird view", "Off: only its white outline, so all the ground remembered under the car shows", g, s) }
        pref("car_auto", true) { Engine.renderer.carAuto = it }.let { (g, s) -> switch("... making way for the ground under it", "The car's picture fades out when the ground under the car is remembered (slow), and is back when it is not (driving)", g, s) }
        pref("fill", true) { Engine.renderer.fillOn = it }.let { (g, s) -> switch("Ground under the car from memory", "What the cameras saw a moment ago, where none of them sees now", g, s) }
        pref("fill_wheels", true) { Engine.renderer.fill?.wheelsWanted = it }.let { (g, s) -> switch("Follow the car by its wheels", "The remembered ground moves by the car's own wheels and steering (through CAN Link). Off, or CAN Link not running: by the pictures", g, s) }
        pref("fill_lit", true) { Engine.renderer.fillLit = it }.let { (g, s) -> switch("Without the car's own shadow", "The remembered ground keeps the look it had in the light, not the one in the car's shadow", g, s) }
        pref("even", true) { Engine.renderer.evenOut = it }.let { (g, s) -> switch("Even out the cameras' brightness", null, g, s) }
    }

    private fun recording() {
        head("Recording")
        pref("record", true) { EngineService.recordOverride = null }.let { (g, s) -> switch("Record", "One file a minute; with \"Always on\" from ignition on to ignition off", g, s) }
        pref("rec_slow", true) { Engine.renderer.recordSlowly = it }.let { (g, s) -> switch("Fewer pictures while nothing happens", "One picture in four while the car stands and nothing moves around it; every picture again at once when the car rolls, a door opens or the cameras see movement", g, s) }
        choice("Keep free on the disk", "The oldest recordings go first; starred ones never", listOf("1 GB" to 1024, "1.5 GB" to 1536, "3 GB" to 3072, "5 GB" to 5120),
            { prefs.getInt("keep_free_mb", 1536) }) { prefs.edit().putInt("keep_free_mb", it).apply() }
        choice("Quality", "Takes effect when the next recording starts", listOf("High · about 5.4 GB an hour" to 12, "Medium · about 3.6 GB an hour" to 8, "Low · about 2.3 GB an hour" to 5),
            { prefs.getInt("bitrate_mbit", 12) }) { v ->
            prefs.edit().putInt("bitrate_mbit", v).apply()
            Engine.recorder.bitrate = v * 1_000_000
            if (Engine.recorder.active) Engine.onGl { Engine.renderer.endRecording() }          // it starts again by itself, at the new quality
        }
        val r = Engine.recorder
        val d = r.disk
        info("Where", if (d != null) "$d   ·   %.1f GB free of %.1f".format(d.usableSpace / 1e9, d.totalSpace / 1e9) else "No external disk found: on the stereo's own storage")
    }

    private fun car() {
        head("Car")
        choice("Mirrors", "Folded, the mirror cameras look elsewhere and the view is joined up differently. The car does not say which; the app tells by the picture",
            listOf("Told by the picture" to 0, "Always taken as out" to 1, "Always taken as folded" to 2),
            { Engine.prefs.getInt("mirrors", 0) }) { v -> Engine.prefs.edit().putInt("mirrors", v).apply(); Engine.renderer.foldMode = v }
        switch("Still picture while the mirrors swing", "With the fold motors' wires on the stereo's inputs: for the two seconds of a fold or unfold the ground the mirror cameras show stands still without colour (and the 3D view or a side view), the front and rear stay live. Off: the live picture all through, sweeping across the ground",
            { Engine.prefs.getBoolean("freeze_swing", true) }) { on -> Engine.prefs.edit().putBoolean("freeze_swing", on).apply(); Engine.renderer.freezeSwing = on }
        switch("Correct the car's clock in the afternoon", "On a 12-hour clock the stereo tells the car the wrong hour after 1 pm; this app sends the right one after it",
            { try { File(filesDir, "clock_fix").readText().trim() != "0" } catch (_: Exception) { true } }) { on ->
            try { File(filesDir, "clock_fix").writeText(if (on) "1" else "0") } catch (_: Exception) {}
        }
        val p = Engine.pack
        fun centreText() = if (p == null) "" else "Straight ahead is at steering number %.0f".format(p.steerCentre) + (if (prefs.contains("steer_centre")) " (set by you; built in: %.0f)".format(p.steerCentreBuiltIn) else " (built in)")
        var line: LinearLayout? = null
        fun refresh() { ((line?.getChildAt(0) as? LinearLayout)?.getChildAt(1) as? TextView)?.text = centreText() }
        val k = Ui.key(this, "Set it now", 20f)
        k.setOnClickListener {
            val raw = Engine.signals.steeringRaw
            if (p == null || raw.isNaN()) { k.text = "No steering signal"; return@setOnClickListener }
            if (Math.abs(raw - p.steerCentreBuiltIn) > 80) { k.text = "Too far from straight"; return@setOnClickListener }
            p.steerCentre = raw; prefs.edit().putFloat("steer_centre", raw.toFloat()).apply()
            L.i("steering: straight ahead set to %.0f by the user".format(raw)); k.text = "Set"; refresh()
        }
        line = row("Steering is straight now", centreText(), k.also { it.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(46)) })
        if (prefs.contains("steer_centre")) action("Back to the built-in straight-ahead", null, "Reset") { b ->
            prefs.edit().remove("steer_centre").apply(); p?.let { it.steerCentre = it.steerCentreBuiltIn }; b.text = "Done"; refresh()
        }
    }

    private fun about() {
        head("About")
        val pm = packageManager.getPackageInfo(packageName, 0)
        info("Bird view", "Version ${pm.versionName}")
        val p = Engine.pack
        val credit = p?.info?.optString("car_picture") ?: ""
        if (credit.isNotEmpty()) info("The car's model and picture", credit)
        if (p != null) info("Camera calibration", p.info.optString("calibration") + "   ·   tables " + p.source)
        info("Cameras", Engine.source.state)
    }

    private fun diagnostics() {
        head("Diagnostics")
        pref("info", false).let { (g, s) -> switch("Status text and log on the screen", null, g, s) }
        val sig = Engine.signals
        switch("Write the car's signals to a file", "For looking into what the car's adapter sends", { sig.csv != null }) { on ->
            if (on) {
                val f = File(File(Engine.home, "captures").also { it.mkdirs() }, "signals_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.csv")
                sig.csv = f; L.i("writing ${f.name}")
            } else { sig.csv = null; L.i("log closed") }
        }
        action("Save a full-size picture of the four cameras", null, "Save") { b ->
            val f = File(File(Engine.home, "captures").also { it.mkdirs() }, "cameras_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.jpg")
            val r = Engine.renderer
            r.sourceW = Engine.source.size.width; r.sourceH = Engine.source.size.height
            r.capture = f; Engine.requestRender(); b.text = "Saved"
        }
        info("Files", Engine.home.path)
        for (s in L.lines().takeLast(8)) pane.addView(Ui.text(this, s, 13f, Ui.DIM).apply { setPadding(0, px(4), 0, 0) })
    }
}

/** An on/off switch drawn as a pill. */
class Toggle(ctx: Context) : View(ctx) {
    var on = false; set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        r.set(0f, 0f, w, h)
        p.color = if (on) Ui.TEAL else 0xFF394452.toInt()
        c.drawRoundRect(r, h / 2, h / 2, p)
        p.color = if (on) 0xFFFFFFFF.toInt() else 0xFFCFD6DE.toInt()
        c.drawCircle(if (on) w - h / 2 else h / 2, h / 2, h / 2 - h * 0.12f, p)
    }
}
