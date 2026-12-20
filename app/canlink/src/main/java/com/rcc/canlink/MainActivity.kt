package com.rcc.canlink

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

/**
 * The app's own page (redesign of 18 Dec 2026, mock-ups page_settings / page_cardata): a menu on the left and four
 * sections. Settings: the switches. Car data: every reading as a tile. Adapter: its program and the update. Diagnostics:
 * the line's state, the change list, the log, every raw value and the Android Auto test screens.
 */
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private var u = 1f
    private lateinit var body: FrameLayout
    private val sections = LinkedHashMap<String, View>()
    private val menu = LinkedHashMap<String, TextView>()
    private var current = "Settings"
    private lateinit var status: TextView
    private val tiles = LinkedHashMap<String, Array<TextView>>()     // value, note
    private lateinit var adapter: TextView
    private var writeButton: TextView? = null
    private lateinit var state: TextView
    private lateinit var signals: TextView
    private lateinit var log: TextView

    private fun txt(size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, size * u); setTextColor(color); if (bold) typeface = Cluster.bold()
    }
    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF16222D.toInt(), 0xFF0F1820.toInt())).apply { cornerRadius = 18f * u; setStroke((1 * u).toInt().coerceAtLeast(1), Cluster.CARD_EDGE) }
        setPadding((22 * u).toInt(), (10 * u).toInt(), (22 * u).toInt(), (10 * u).toInt())
    }
    private fun label(t: String) = txt(13f, Cluster.FAINT).apply { text = t.uppercase(); letterSpacing = 0.12f; setPadding(0, (10 * u).toInt(), 0, (2 * u).toInt()) }
    private fun lp(w: Int = MATCH_PARENT, h: Int = WRAP_CONTENT, top: Float = 0f) = LinearLayout.LayoutParams(w, h).apply { topMargin = (top * u).toInt() }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        // (a recording in the car's place only where this app is not part of the system: this screen is open to every app)
        val replay = if (android.os.Process.myUid() == android.os.Process.SYSTEM_UID) null else intent?.getStringExtra("replay")
        startService(Intent(this, LinkService::class.java).apply { if (replay != null) { putExtra("replay", replay); putExtra("speed", intent.getIntExtra("speed", 1)) } })
        u = resources.displayMetrics.widthPixels / 1280f
        val root = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0xFF0A1118.toInt()) }
        val nav = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF0A1016.toInt()); setPadding((16 * u).toInt(), (24 * u).toInt(), (16 * u).toInt(), (16 * u).toInt()) }
        nav.addView(txt(24f, Color.WHITE, true).apply { text = "CAN Link"; setPadding((10 * u).toInt(), 0, 0, 0) })
        nav.addView(txt(13f, Cluster.DIM).apply { text = packageManager.getPackageInfo(packageName, 0).versionName; setPadding((10 * u).toInt(), (4 * u).toInt(), 0, (24 * u).toInt()) })
        for ((name, icon) in listOf("Settings" to "⚙", "Car data" to "◉", "Adapter" to "⇄", "Diagnostics" to "≣")) {
            val t = txt(18f, Cluster.DIM, true).apply { text = "$icon   $name"; setPadding((16 * u).toInt(), (14 * u).toInt(), (16 * u).toInt(), (14 * u).toInt()); setOnClickListener { show(name) } }
            menu[name] = t; nav.addView(t, lp(top = 6f))
        }
        root.addView(nav, LinearLayout.LayoutParams((250 * u).toInt(), MATCH_PARENT))
        body = FrameLayout(this).apply { setPadding((30 * u).toInt(), (22 * u).toInt(), (30 * u).toInt(), (16 * u).toInt()) }
        root.addView(body, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        setContentView(root)
        buildSettings(); buildCarData(); buildAdapter(); buildDiagnostics()
        show(intent?.getStringExtra("section") ?: "Settings")
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); i.getStringExtra("section")?.let { show(it) } }

    private fun show(name: String) {
        current = if (name in sections) name else "Settings"
        for ((n, v) in sections) v.visibility = if (n == current) View.VISIBLE else View.GONE
        for ((n, t) in menu) {
            val on = n == current
            t.setTextColor(if (on) Color.WHITE else Cluster.DIM)
            t.background = if (on) GradientDrawable().apply { cornerRadius = 14f * u; setColor(0xFF1F6F4A.toInt()) } else null
        }
    }

    private fun section(name: String, content: View) {
        val s = ScrollView(this).apply { addView(content); isVerticalScrollBarEnabled = false }
        sections[name] = s; body.addView(s, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    // --- Settings
    private fun buildSettings() {
        val p = LinkService.prefs(this)
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val a = card(); val bcard = card()
        row.addView(a, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = (10 * u).toInt() })
        row.addView(bcard, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = (10 * u).toInt() })
        page.addView(row)
        fun item(into: LinearLayout, title: String, note: String, on: Boolean, change: (Boolean) -> Unit) {
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, (12 * u).toInt(), 0, (12 * u).toInt()) }
            val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            words.addView(txt(18f, Color.WHITE, true).apply { text = title })
            words.addView(txt(14f, Cluster.DIM).apply { text = note; setPadding(0, (3 * u).toInt(), 0, 0) })
            line.addView(words, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            line.addView(Switch(this).apply { isChecked = on; setOnCheckedChangeListener { _, v -> change(v) } }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = (14 * u).toInt() })
            into.addView(line)
        }
        fun pref(into: LinearLayout, title: String, key: String, def: Boolean, note: String) =
            item(into, title, note, p.getBoolean(key, def)) { v -> p.edit().putBoolean(key, v).apply(); LinkService.instance?.apply() }
        a.addView(label("Home & screens"))
        item(a, "Home screen", "CAN Link as the stereo's home; the stereo's own launcher and widgets off", HomeActivity.isOn(this)) { v -> L.i(HomeActivity.set(this, v)) }
        pref(a, "Android Auto in the home", "aa_home", true, "Shown in the home screen while a phone is connected, down to the screen's edge with the car's readings beside it; the phone is asked for a picture of that shape when it next connects")
        pref(a, "Home without the bottom bar", "home_no_bar", true, "The stereo's bar with Home and Back is hidden while the home shows (its own touch buttons do the same); a swipe up from the bottom edge shows it for a moment. Android Auto then reaches the screen's edge, in a new shape the phone is told when it next connects")
        pref(a, "Night look", "night_look", true, "The home is drawn dimmer while the car's park lamps or headlamps are on, or after sunset; Android Auto's own picture is left as the phone sends it")
        pref(a, "Android Auto's day and night by the car", "aa_night", false, "A trial: the phone is told day or night (the car's lamps, or sunset) through the stereo's Android Auto receiver, which announces that signal and never sends it, so \"Automatic\" on the phone stays on day. A part of CAN Link then runs inside that receiver")
        pref(a, "Android Auto drawn directly", "aa_direct", true, "Its picture goes straight to the screen, not through the home's own drawing (smooth while the home is busy); off: drawn with the home, its pictures counted in the log; applies when the home opens again")
        pref(a, "Calls leave the screen alone", "call_gate", true, "At a phone call Android Auto's own full screen is kept away: the home shows Android Auto for it, other apps (the cameras too) a notice to tap; opening it by hand works as before")
        pref(a, "Door alert", "door_alert", true, "The car with its open doors, over other apps (not over the bird view)")
        pref(a, "Climate display", "climate", true, "A row at the bottom for a few seconds when the climate changes")
        pref(a, "Climate row with a bar", "climate_bar", true, "A see-through bar behind the climate row; off: the icons alone")
        pref(a, "Button light at a touch", KeyLight.PREF_TOUCH, true, "While the stereo's button light is off (it follows the car's lamps), a press on any of its buttons lights them for ten seconds")
        a.addView(txt(18f, Color.WHITE, true).apply { text = "Pop-ups' see-through"; setPadding(0, (12 * u).toInt(), 0, 0) })
        val alphaNote = txt(14f, Cluster.DIM)
        a.addView(alphaNote)
        a.addView(SeekBar(this).apply {
            max = 100; progress = (p.getFloat("popup_alpha", 0.5f) * 100).toInt()
            alphaNote.text = "Tint $progress % (the app behind shows through the rest)"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) { alphaNote.text = "Tint $v % (the app behind shows through the rest)"; if (user) p.edit().putFloat("popup_alpha", v / 100f).apply() }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }, lp(top = 4f))
        bcard.addView(label("Car & adapter"))
        pref(bcard, "Read the car's raw bus", "sniff", LinkService.RAW_AS_SHIPPED, "Lock, brake, gear, speed and more, through the adapter")
        pref(bcard, "Read the adapter directly", "direct", false, "Takes the line from the stereo's car service")
        pref(bcard, "Record the line", "record", false, "Keeps everything the adapter sends, for later study (up to 500 MB)")
        bcard.addView(txt(18f, Color.WHITE, true).apply { text = "Battery"; setPadding(0, (12 * u).toInt(), 0, 0) })
        bcard.addView(txt(14f, Cluster.DIM).apply { text = "24 kWh Long Range · charge % fitted to 6 cluster readings"; setPadding(0, (3 * u).toInt(), 0, (12 * u).toInt()) })
        status = txt(16f, Cluster.TEXT)
        page.addView(card().apply { setPadding((22 * u).toInt(), (14 * u).toInt(), (22 * u).toInt(), (14 * u).toInt()); addView(status) }, lp(top = 18f))
        page.addView(txt(13f, 0xFF8899AA.toInt()).apply { text = "Car pictures: from the 3D model \"Tata Tiago\" by BHP3D (Sketchfab), CC-BY 4.0, recoloured."; setPadding((4 * u).toInt(), (18 * u).toInt(), 0, 0) })
        section("Settings", page)
    }

    // --- Car data
    private fun buildCarData() {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun group(title: String, names: List<String>) {
            page.addView(label(title), lp(top = if (page.childCount == 0) 0f else 10f))
            val g = GridLayout(this).apply { columnCount = 6 }
            for (n in names) {
                val c = card().apply { setPadding((16 * u).toInt(), (12 * u).toInt(), (12 * u).toInt(), (12 * u).toInt()) }
                c.addView(txt(13f, Cluster.FAINT).apply { text = n.uppercase(); letterSpacing = 0.12f })
                val v = txt(26f, Color.WHITE, true).apply { maxLines = 1 }; c.addView(v, lp(top = 4f))
                val note = txt(12f, Cluster.DIM).apply { maxLines = 1 }; c.addView(note, lp(top = 2f))
                tiles[n] = arrayOf(v, note)
                g.addView(c, GridLayout.LayoutParams().apply { width = (152 * u).toInt(); setMargins(0, 0, (11 * u).toInt(), (11 * u).toInt()) })
            }
            page.addView(g, lp(top = 8f))
        }
        group("Driving", listOf("Speed", "Gear", "Pedal", "Torque", "Steering", "Brake"))
        group("Energy", listOf("Charge", "Range", "Power", "Pack", "12 V", "Trip"))
        group("Body & comfort", listOf("Doors", "Lamps", "Belts", "Climate", "Cabin", "Outside"))
        section("Car data", page)
    }

    private fun tile(n: String, v: String?, note: String = "", color: Int = Color.WHITE) {
        val t = tiles[n] ?: return
        t[0].text = v ?: "–"; t[0].setTextColor(color); t[1].text = note
    }

    // --- Adapter
    private fun buildAdapter() {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val c = card(); page.addView(c)
        c.addView(label("The adapter's program"))
        adapter = txt(16f, Cluster.TEXT).apply { setLineSpacing(0f, 1.3f); setPadding(0, (6 * u).toInt(), 0, (10 * u).toInt()) }; c.addView(adapter)
        fun button(t: String, act: () -> Unit) = txt(16f, Color.WHITE, true).apply {
            text = t; gravity = Gravity.CENTER; setPadding((20 * u).toInt(), (14 * u).toInt(), (20 * u).toInt(), (14 * u).toInt())
            background = GradientDrawable().apply { cornerRadius = 14f * u; setColor(0xFF1E2C38.toInt()) }; setOnClickListener { act() }
        }.also { page.addView(it, lp(WRAP_CONTENT, top = 14f)) }
        // the update buttons only where the build has the adapter tools (the owner's own: see AdapterTools)
        if (AdapterTools.available) button("Try the update route (writes nothing)") {
            val said = LinkService.instance?.let { it.adapterTools?.start(false) ?: "not in this build" } ?: "the app's service is not running"
            L.i("adapter update asked for on the screen (try): $said")
        }
        if (AdapterTools.available) writeButton = button("Write the program file to the adapter") {
            val tools = LinkService.instance?.adapterTools ?: return@button
            val f = tools.programFile()
            val image = try { f.readBytes() } catch (e: Exception) { null }
            val wrong = if (image == null) "there is no program file (${f.path})" else tools.checkProgram(image)
            val b = android.app.AlertDialog.Builder(this)
            if (wrong != null) b.setTitle("Not written").setMessage(wrong).setPositiveButton("OK", null)
            else b.setTitle("Write a new program to the adapter?")
                .setMessage("The adapter's program is erased and written anew; that takes about 15 seconds. Keep the car standing and switched on meanwhile. " +
                    "Until it is done the stereo gets nothing from the car (steering-wheel keys, reverse, doors).\n\nFile: ${f.name}, ${tools.describeProgram(image!!)}")
                .setNegativeButton("No", null)
                .setPositiveButton("Write it") { _, _ -> L.i("adapter update asked for on the screen (write): " + tools.start(true)) }
            b.show()
        }
        section("Adapter", page)
    }

    // --- Diagnostics
    private fun buildDiagnostics() {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        state = txt(14f, Cluster.TEXT).apply { typeface = Typeface.MONOSPACE }
        left.addView(card().apply { addView(label("The line")); addView(state) })
        log = txt(13f, Cluster.DIM).apply { typeface = Typeface.MONOSPACE }
        left.addView(card().apply { addView(label("Changes and log")); addView(log) }, lp(top = 14f))
        fun button(t: String, act: () -> Unit) = txt(15f, Color.WHITE, true).apply {
            text = t; setPadding((18 * u).toInt(), (12 * u).toInt(), (18 * u).toInt(), (12 * u).toInt())
            background = GradientDrawable().apply { cornerRadius = 14f * u; setColor(0xFF1E2C38.toInt()) }; setOnClickListener { act() }
        }.also { left.addView(it, lp(WRAP_CONTENT, top = 12f)) }
        button("Probe: Android Auto straight from its service") { startActivity(Intent(this, AaDirectProbe::class.java)) }
        button("Test: Android Auto in a window") { startActivity(Intent(this, AaWindowTest::class.java)) }
        row.addView(left, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = (10 * u).toInt() })
        signals = txt(14f, Cluster.TEXT).apply { typeface = Typeface.MONOSPACE }
        row.addView(card().apply { addView(label("Every value")); addView(signals) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = (10 * u).toInt() })
        page.addView(row)
        section("Diagnostics", page)
    }

    override fun onResume() { super.onResume(); ui.post(refresh) }
    override fun onPause() { ui.removeCallbacks(refresh); super.onPause() }

    private val refresh = object : Runnable {
        override fun run() {
            ui.postDelayed(this, 500)
            val s = LinkService.instance
            if (s == null) { status.text = "starting…"; return }
            val c = s.car; val port = s.port
            val reading = c.rawSeen > 0
            status.text = (if (reading) "● " else "○ ") + listOfNotNull(
                s.status, if (port != null) "${s.rawPerSecond} messages/s" else null,
                if (c.motionSeen > 0) "motion ${c.motionSeen}, gaps ${c.motionMissed}" else null,
                if (s.recordingTo != null) "recording" else "recording off").joinToString(" · ")
            status.setTextColor(if (reading) Cluster.TEXT else Cluster.AMBER)
            when (current) {
                "Car data" -> carData(c, s)
                "Adapter" -> {
                    adapter.text = buildString {
                        append("adapter: ${c.adapterVersion ?: "no version message yet"}\n")
                        append(when (val v = c.snifferVersion) { null -> "Added program: not heard from yet"; 1 -> "Added program: version 1 (every changed message in turn)"
                            else -> "Added program: version $v" + when ((c.snifferMode ?: 0)) { 0x13 -> ", sending the car's movement and the ${c.listCount} listed messages"; 0x11 -> ", sending the car's movement and every message"; 0 -> ", off"; else -> ", mode ${c.snifferMode}" } })
                        if (c.motionSeen > 0) append("\nmotion messages ${c.motionSeen}, gaps ${c.motionMissed}")
                        s.adapterTools?.progress?.let { append("\nNOW: $it") }
                        s.adapterTools?.said?.takeIf { it.isNotEmpty() }?.let { append("\n").append(it) }
                    }
                    writeButton?.visibility = if (s.adapterTools?.programFile()?.exists() == true) View.VISIBLE else View.GONE
                }
                "Diagnostics" -> {
                    state.text = buildString {
                        append(s.status).append('\n')
                        if (port != null) append("bytes read ${port.bytesIn}, raw bus messages ${s.rawPerSecond} a second\n")
                        if (s.recordingTo != null) append("recording into ${s.recordingTo}\n")
                        append("recorded so far: ${s.recordedBytes / 1024} KB")
                    }
                    log.text = (synchronized(s.changes) { s.changes.toList() } + listOf("") + L.lines().takeLast(5)).joinToString("\n")
                    signals.text = everyValue(c)
                }
            }
        }
    }

    private fun carData(c: Car, s: LinkService) {
        tile("Speed", "%.0f".format(Cluster.kmh(c)), "km/h")
        tile("Gear", c.selector?.toString(), when { c.gearEngaged == 'R' || c.reverseEngaged == true -> "reverse engaged"; c.gearEngaged == 'D' || (c.gearEngaged == null && c.driveEngaged == true) -> "drive engaged"; c.ready == true -> "ready"; else -> "" }, Cluster.BLUE)
        tile("Pedal", c.pedal?.let { "%.0f %%".format(it / 2f) }, "", Cluster.AMBER)
        tile("Torque", c.torque?.let { "%+d".format(it) }, c.torque?.let { "about %+.1f kN".format(it * 1.9 / 1000) } ?: "")
        tile("Steering", c.steeringRaw?.let { "%.0f°".format(it / 10f) })
        tile("Brake", c.brake?.let { if (it) "on" else "off" }, c.brakePressure?.let { "pressure $it" } ?: "")
        tile("Charge", c.chargePercent?.let { "%.0f %%".format(it) }, c.chargeRaw?.let { "raw $it" } ?: "", Cluster.GREEN)
        tile("Range", c.rangeKm?.let { "$it km" }, "car's own")
        val kw = Cluster.kw(c)
        tile("Power", "%.1f kW".format(Math.abs(kw)), if (kw < 0f) "taken back" else "drawn", if (kw < 0f) Cluster.GREEN else Cluster.BLUE)
        tile("Pack", c.packVolts?.let { "%.1f V".format(it) }, c.batteryC?.let { "$it °C" } ?: "")
        tile("12 V", c.volts12?.let { "%.1f V".format(it) })
        tile("Trip", "%.1f km".format(s.trip.km), s.trip.whPerKm?.let { "%.0f Wh/km".format(it) } ?: "")
        val doors = c.doors ?: 0
        tile("Doors", if (doors == 0) "shut" else "open", if (doors != 0) (Alert.names(doors) ?: "") else c.locked?.let { if (it) "locked" else "unlocked" } ?: "", if (doors != 0) Cluster.AMBER else Color.WHITE)
        tile("Lamps", when { c.highBeam -> "high beam"; c.headlamps == true -> if (c.lampsByAuto == true) "head (auto)" else "head"; c.lights == true -> "park"; c.drlOn == true -> "DRL"; else -> "off" }, if (c.rearDemist == true) "rear demister on" else "")
        val belt = when { c.driverBelt == false -> "driver"; c.passengerUnbelted == true -> "passenger"; else -> "ok" }
        tile("Belts", belt, if (belt == "ok") "fastened" else "not fastened", if (belt == "ok") Color.WHITE else Cluster.AMBER)
        val cl = c.climate
        tile("Climate", if (cl == null) null else if (!cl.on) "off" else cl.temperature.replace(" °C", "°"), if (cl != null && cl.on) "${if (cl.auto) "auto" else "manual"} · fan ${cl.fan}${if (cl.ac) " · AC" else ""}" else "")
        tile("Cabin", c.cabinC?.let { "%.1f°".format(it) }, c.evaporatorC?.let { "evaporator %.1f °C".format(it) } ?: "")
        tile("Outside", c.outsideC?.let { "$it °C" })
    }

    private fun everyValue(c: Car) = buildString {
        fun line(name: String, v: Any?) { append(name.padEnd(18)).append(v?.toString() ?: "–").append('\n') }
        line("doors", c.doors?.let { Alert.text(it) ?: "all shut" }); line("locked", yes(c.locked))
        line("selector", c.selector); line("reverse engaged", yes(c.reverseEngaged)); line("drive engaged", yes(c.driveEngaged)); line("gear engaged", c.gearEngaged)
        line("charging lid", c.lidOpen?.let { if (it) "open" else "not seen open" }); line("charging gun", c.gunIn?.let { if (it) "in" else "out" }); line("charging", if (c.chargeState == null) null else if (c.charging) "yes" else "no"); line("time to full", c.chargeLeftMin?.let { "%d:%02d".format(it / 60, it % 60) })
        line("handbrake", yes(c.handbrake)); line("brake pedal", yes(c.brake)); line("brake pressure", c.brakePressure)
        line("lights (park)", yes(c.lights)); line("headlamps", yes(c.headlamps)); line("lit by AUTO", yes(c.lampsByAuto)); line("high beam", yes(c.highBeam)); line("daytime lamps", yes(c.drlOn))
        line("indicators", c.indicators?.let { when (it) { 0x10 -> "right"; 0x80 -> "left"; 0x90 -> "hazard"; else -> "off" } })
        line("driver's belt", c.driverBelt?.let { if (it) "fastened" else "NOT fastened" }); line("passenger", c.passengerUnbelted?.let { if (it) "belt off" else "ok" })
        line("wheel speeds", c.wheels?.joinToString(" ")); line("wheel pulses", c.wheelPulses?.joinToString(" "))
        line("steering", c.steeringRaw); line("turning rate", c.turnRateRaw); line("ready", yes(c.ready)); line("standstill", yes(c.standstill))
        line("12 V", c.volts12?.let { "%.1f V".format(it) }); line("charge", c.chargePercent?.let { "%.0f %% (raw ${c.chargeRaw})".format(it) })
        line("range", c.rangeKm?.let { "$it km" }); line("pack", c.packVolts?.let { "%.1f V".format(it) }); line("battery temp.", c.batteryC?.let { "$it °C" })
        line("pedal", c.pedal?.let { "%.0f %% ($it of 200)".format(it / 2f) }); line("torque", c.torque)
        line("drawn / back", "${c.drawnRaw ?: "–"} / ${c.regenRaw ?: "–"}"); line("A/C", c.acRunning?.let { if (it) "running, load ${c.acLoadRaw}" else "off" })
        line("cabin / evap.", "${c.cabinC ?: "–"} / ${c.evaporatorC ?: "–"}"); line("A/C side temp. (raw)", c.acSideRaw)
        line("outside", c.outsideC); line("odometer", c.odometerKm?.let { "$it km" }); line("trip (metres)", c.tripMetres)
        line("Wh/km A / B", if (c.whPerKmA != null) "${c.whPerKmA} / ${c.whPerKmB}" else null); line("car's clock", c.carClock); line("vertical", c.verticalMg)
        line("climate", c.climate?.text())
        line("parking cm", c.parkCm?.joinToString(" ")); line("own flags", c.ownFlags); line("own steering", c.ownSteering)
    }

    private fun yes(b: Boolean?) = b?.let { if (it) "yes" else "no" }
}
