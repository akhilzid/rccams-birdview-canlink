package com.rcc.canlink

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A home screen: the car's state on the left (charge, speed, doors, lamps, climate), every app on the right, and a
 * way to the stereo's own home screen. First version (17 Dec 2026).
 *
 * Why CAN Link has one at all. When the car is switched off, the stereo force-stops nearly every app, and a
 * force-stopped app gets no "the stereo is awake" notice: on 17 Dec 2026 neither this app nor the bird view came back
 * by itself after a stop (the owner had to tap the icons, 23 minutes into a drive). The app that is the home screen is
 * different: Android itself brings the home screen back whenever it is gone. So as the home screen this app is there
 * after every wake, and its service starts the apps that depend on it (see LinkService.COMPANIONS).
 *
 * It is switched off as shipped (the component is disabled): the switch "Home screen" on the app's own page turns it
 * on and makes it the stereo's home, and off again hands the home back to the stereo's launcher.
 */
class HomeActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var clock: TextView
    private lateinit var date: TextView
    private lateinit var outside: TextView
    private lateinit var volts: TextView
    private lateinit var grid: GridView
    // the car-cluster home (redesign of 18 Dec 2026): three layouts, the apps one and Android Auto large or half
    private var u = 1f                                   // the screen's width over the mock-ups' 1280
    private lateinit var clusterBox: android.widget.FrameLayout
    private lateinit var largeBox: android.widget.FrameLayout
    private lateinit var halfBox: android.widget.FrameLayout
    private lateinit var appsPanel: android.widget.FrameLayout
    private lateinit var segApps: TextView; private lateinit var segAa: TextView; private lateinit var segAll: TextView
    private var allApps = false                 // "All apps" chosen in the top bar: the list of apps over the dashboard's right side
    private lateinit var segLarge: TextView; private lateinit var segHalf: TextView; private lateinit var layoutSwitch: View
    private val energy = ArrayList<EnergyGauge>(); private val power = ArrayList<PowerGauge>(); private val cars = ArrayList<CarClusterView>()
    private val speeds = ArrayList<TextView>(); private val warns = ArrayList<TextView>()
    private val trips = ArrayList<TextView>(); private val climates = ArrayList<TextView>()
    // now playing (NowPlaying): the home card and the half layout's bar
    private val npTitles = ArrayList<TextView>(); private val npArtists = ArrayList<TextView>(); private val npArts = ArrayList<ImageView>(); private val npPlays = ArrayList<MediaButton>()
    private lateinit var npSource: TextView
    // the half layout's bar under Android Auto: hidden while nothing readable plays (Android Auto's own music never
    // shows here: the stereo's Android Auto keeps no media session, so its song is only in its own picture)
    private var halfNpBar: View? = null
    private val nowPlaying by lazy { NowPlaying(this, ui) { ui.post { showTrack() } } }

    private fun showTrack() {
        val t = nowPlaying.track
        for (v in npTitles) v.text = t?.title ?: "Nothing playing"
        for (v in npArtists) v.text = t?.artist ?: ""
        for (v in npArts) v.setImageBitmap(t?.art)
        for (v in npPlays) v.playing = t?.playing == true
        npSource.text = if (t == null) "NOW PLAYING" else "NOW PLAYING · ${t.source.uppercase()}"
        halfNpBar?.visibility = if (t == null) View.INVISIBLE else View.VISIBLE
    }
    private lateinit var tripKm: TextView; private lateinit var tripKwh: TextView; private lateinit var tripWh: TextView
    private lateinit var climTemp: TextView; private lateinit var climText: TextView
    private var large = true                              // Android Auto large (true) or half
    private var apps: List<ResolveInfo> = emptyList()
    private var all: List<ResolveInfo> = emptyList()
    private lateinit var favRow: LinearLayout
    private val prefs by lazy { getSharedPreferences("home", MODE_PRIVATE) }
    private fun keyOf(r: ResolveInfo) = r.activityInfo.packageName + "/" + r.activityInfo.name
    private fun listPref(name: String) = (prefs.getString(name, "") ?: "").split('|').filter { it.isNotEmpty() }
    private fun putList(name: String, v: List<String>) { prefs.edit().putString(name, v.joinToString("|")).apply(); shown = ""; loadApps() }
    private var shown = ""                     // what the list and the favourites were last made from
    private lateinit var aaTile: TextView
    private lateinit var aaView: View
    private var aaDirect = true                 // the setting "Android Auto drawn directly" (aa_direct) this screen was made with
    private var fit = true                      // the setting "Android Auto fits the screen" (aa_fit): one layout, no Large / Half
    private lateinit var fitBox: android.widget.FrameLayout
    private lateinit var fitHint: TextView      // under the picture while this connection still has the other shape
    private var pollWas: Boolean? = null
    private var noBar = true                    // the setting "Home without the bottom bar" (home_no_bar) this screen was made with
    private var more = 0                        // the height that gives, in the mock-ups' units: 60 or 0
    private lateinit var aaNoPhone: TextView    // over Android Auto's place while no phone is connected (else its last picture stays, looking frozen)
    private lateinit var aa: AaLink
    private var want = WANT_AUTO                // the owner's choice: Android Auto or the apps, held until the phone next (dis)connects
    private var showingAa = false
    @Volatile private var phoneOn = false       // a phone connected to Android Auto (AaLink.phoneConnected, asked every 2 s)
    @Volatile private var phoneKnown = false    // the stereo's manager answered at all
    private var phoneWas: Boolean? = null
    private var asking = false; private var askTurn = 0

    /** Android Auto over the apps or as a dot, by the owner's choice and whether pictures come (the phone connected). */
    private fun placeAa() {
        if (++askTurn >= 8 && !asking) {                  // every 2 s, off the main thread
            askTurn = 0; asking = true
            Thread {
                val c = aa.phoneConnected(); if (c != null) { phoneOn = c; phoneKnown = true }
                // a phone has just connected: which picture shape it was told is noted at once (see LinkService.keepAaShape)
                if (c == true && pollWas != true) LinkService.instance?.shapeNow()
                if (c != null) pollWas = c
                asking = false
            }.start()
        }
        // the manager's word; pictures only when it cannot be asked (a picture also comes when the window is made
        // smaller, and the screen flipped between apps and Android Auto every 4 s after the phone left, 18 Dec 2026)
        val connected = if (phoneKnown) phoneOn else android.os.SystemClock.elapsedRealtime() - aa.lastPictureAt < 4000
        // a choice made with the tile holds until the phone connects or disconnects; then it is automatic again
        if (phoneWas != null && phoneWas != connected && want != WANT_AUTO) { want = WANT_AUTO; L.i("home: phone ${if (connected) "connected" else "disconnected"}: Android Auto or the dashboard chosen by itself again") }
        phoneWas = connected
        val allowed = LinkService.prefs(this).getBoolean("aa_home", true)    // the setting "Android Auto in the home"
        // (a phone call whose full screen was kept away: Android Auto here, whatever was chosen, until it ends)
        val show = allowed && (LinkService.callView || want == WANT_AA || (want == WANT_AUTO && connected))
        segAa.visibility = if (allowed) View.VISIBLE else View.GONE
        if (show) allApps = false                     // (Android Auto came by itself, a phone or a call: the list is shut)
        appsPanel.visibility = if (!show && allApps) View.VISIBLE else View.GONE
        seg(segApps, !show && !allApps); seg(segAa, show); seg(segAll, !show && allApps); seg(segLarge, large); seg(segHalf, !large)
        if (show != showingAa) L.i("home: ${if (show) "Android Auto shown" else "dashboard shown"}" + (if (show && LinkService.callView) " (for the call)" else "") + if (want == WANT_AUTO) " (phone ${if (connected) "connected" else "not connected"})" else "")
        // fitted: as high as the shape this connection's phone was told makes it (590 for the fitted shape, 540 for a
        // plain 16:9 one from before the setting, until the phone connects again)
        val fitHigh = AaShape.heightFor(AaShape.W, LinkService.aaSessionRatio).coerceIn(300, AaShape.highMost(noBar))
        val r = if (!show) intArrayOf(0, 0, 1, 1) else if (fit) intArrayOf(AaShape.X, AaShape.Y, AaShape.W, fitHigh)
            else if (large) intArrayOf(304, 70, 960, 540) else intArrayOf(512, 70, 744, 419)
        val waiting = show && fit && phoneKnown && phoneOn && fitHigh < AaShape.highMost(noBar) - 4
        if ((fitHint.visibility == View.VISIBLE) != waiting) fitHint.visibility = if (waiting) View.VISIBLE else View.GONE
        val lp = aaView.layoutParams as android.widget.FrameLayout.LayoutParams
        val want4 = intArrayOf((r[0] * u).toInt(), (r[1] * u).toInt(), if (show) (r[2] * u).toInt() else 1, if (show) (r[3] * u).toInt() else 1)
        // no phone by the manager's word (not when it cannot be asked): a note in place of the last picture
        val noPhone = show && phoneKnown && !phoneOn
        if ((aaNoPhone.visibility == View.VISIBLE) != noPhone) {
            aaNoPhone.visibility = if (noPhone) View.VISIBLE else View.GONE
            L.i("home: " + if (noPhone) "no phone connected: a note over Android Auto's place" else "the note over Android Auto's place taken away")
        }
        if (show == showingAa && lp.leftMargin == want4[0] && lp.topMargin == want4[1] && lp.width == want4[2] && lp.height == want4[3]) return
        showingAa = show
        aaView.layoutParams = android.widget.FrameLayout.LayoutParams(want4[2], want4[3]).apply { leftMargin = want4[0]; topMargin = want4[1] }
        aaNoPhone.layoutParams = android.widget.FrameLayout.LayoutParams(want4[2], want4[3]).apply { leftMargin = want4[0]; topMargin = want4[1] }
        clusterBox.visibility = if (show) View.GONE else View.VISIBLE
        fitBox.visibility = if (show && fit) View.VISIBLE else View.GONE
        largeBox.visibility = if (show && !fit && large) View.VISIBLE else View.GONE
        halfBox.visibility = if (show && !fit && !large) View.VISIBLE else View.GONE
        layoutSwitch.visibility = if (show && !fit) View.VISIBLE else View.GONE
    }

    // While Android Auto shows: every 5 s, how many of its pictures reached the screen and how often the now-playing
    // card was told of a change (the owner, 19 Dec 2026: "frozen while playing"; Android Auto takes the Wi-Fi, so only
    // the log can tell what froze)
    private var reportAt = 0L; private var reportPictures = 0L; private var reportNp = 0L
    private var picturesStopped = false
    private fun aaReport() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!showingAa) { reportAt = 0L; picturesStopped = false; return }
        // the moment the pictures stop and come back, to the ms (19 Dec 2026: frozen in the middle; before or after a tap?)
        if (!aa.direct && aa.lastPictureAt > 0) {
            val gap = now - aa.lastPictureAt
            if (!picturesStopped && gap > 1500) {
                picturesStopped = true
                L.i("android auto: pictures stopped at " + java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date(System.currentTimeMillis() - gap)) +
                    " (phone connected by the manager's word: ${if (phoneKnown) phoneOn else "not known"})")
            } else if (picturesStopped && gap < 500) { picturesStopped = false; L.i("android auto: pictures coming again") }
        }
        if (reportAt == 0L) { reportAt = now; reportPictures = aa.pictures; reportNp = nowPlaying.refreshes; return }
        if (now - reportAt < 5000) return
        val s = (now - reportAt) / 1000.0
        val t = nowPlaying.track
        L.i("android auto: %s, now playing told of %d changes%s, %s".format(
            if (aa.direct) "drawn directly (pictures not counted)" else "%.1f pictures/s shown".format((aa.pictures - reportPictures) / s), nowPlaying.refreshes - reportNp,
            if (t == null) "" else " (${if (t.playing) "playing" else "paused"}, art ${t.art?.let { "${it.width}x${it.height}" } ?: "none"})",
            if (fit) "fitted" else if (large) "large" else "half"))
        reportAt = now; reportPictures = aa.pictures; reportNp = nowPlaying.refreshes
    }

    private fun seg(v: TextView, on: Boolean) {
        v.setTextColor(if (on) Color.WHITE else Cluster.DIM)
        v.background = if (on) GradientDrawable().apply { cornerRadius = 18f * u; setColor(0xFF1F6F4A.toInt()) } else null
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        try { startService(Intent(this, LinkService::class.java)) } catch (e: Exception) { L.i("home: the reader was not started: $e") }
        // this screen is the home: the stereo's own is kept switched off (also after an update of CAN Link that switched it on)
        Thread { val r = stockApp(this, false); if (r.isNotEmpty()) L.i("home:" + r.removePrefix(";")) }.start()
        val d = resources.displayMetrics.density
        fun px(v: Float) = (v * d).toInt()

        u = resources.displayMetrics.widthPixels / 1280f
        noBar = LinkService.prefs(this).getBoolean("home_no_bar", true); more = if (noBar) 60 else 0
        hideBar()
        val root = android.widget.FrameLayout(this).apply {
            background = GradientDrawable().apply { gradientType = GradientDrawable.RADIAL_GRADIENT; gradientRadius = 900f * u; setGradientCenter(0.5f, 0.4f); colors = intArrayOf(0xFF13202C.toInt(), 0xFF0A1118.toInt(), 0xFF070B10.toInt()) }
        }
        fun put(parent: android.view.ViewGroup, v: View, x: Int, y: Int, w: Int, h: Int): View {
            parent.addView(v, android.widget.FrameLayout.LayoutParams(if (w < 0) w else (w * u).toInt(), if (h < 0) h else (h * u).toInt()).apply { leftMargin = (x * u).toInt(); topMargin = (y * u).toInt() }); return v
        }
        fun txt(size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size * u); setTextColor(color); if (bold) typeface = Cluster.bold(); includeFontPadding = false
        }
        fun card() = android.widget.FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF16222D.toInt(), 0xFF0F1820.toInt())).apply { cornerRadius = 18f * u; setStroke((1 * u).toInt().coerceAtLeast(1), Cluster.CARD_EDGE) }
        }
        fun birdOnTap(v: View) = v.apply {
            isClickable = true; contentDescription = "Bird view"
            setOnClickListener { open(BIRD_VIEW) }      // the car opens the bird view (the owner, 18 Dec 2026)
            setOnTouchListener { vv, e -> when (e.actionMasked) { android.view.MotionEvent.ACTION_DOWN -> vv.alpha = 0.7f; android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> vv.alpha = 1f }; false }
        }

        // --- the top bar: clock, date, outside, 12 V; Dashboard | Android Auto | All apps; Large | Half while Android Auto shows; a gear for CAN Link's own page
        clock = txt(40f, Color.WHITE, true); put(root, clock, 28, 14, -2, -2)
        date = txt(17f, Cluster.DIM); put(root, date, 170, 30, -2, -2)
        outside = txt(16f, 0xFF9FB2C4.toInt()); put(root, outside, 290, 31, -2, -2)
        volts = txt(16f, 0xFF9FB2C4.toInt()); put(root, volts, 420, 31, -2, -2)
        // one rounded group of choices; `w` < 0: as wide as its words, else that wide with equal parts
        fun segment(x: Int, w: Int, vararg items: Pair<String, () -> Unit>): List<TextView> {
            val box = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding((4 * u).toInt(), (4 * u).toInt(), (4 * u).toInt(), (4 * u).toInt())
                background = GradientDrawable().apply { cornerRadius = 22f * u; setColor(Cluster.CARD) } }
            val made = items.map { (t, act) ->
                txt(16f, Cluster.DIM, true).apply { text = t; gravity = Gravity.CENTER; maxLines = 1; setPadding((20 * u).toInt(), (10 * u).toInt(), (20 * u).toInt(), (10 * u).toInt()); setOnClickListener { act() } }
                    .also { box.addView(it, if (w < 0) LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT) else LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
            }
            put(root, box, x, 10, w, -2); if (items[0].first == "◧ Large") layoutSwitch = box
            return made
        }
        // Dashboard | Android Auto | All apps (the owner, 19 Dec 2026: "All apps" up here with the rest, "Apps" given a
        // name that says what the screen is; CAN Link's own page as a gear at the far right)
        segment(512, -2,
            "Dashboard" to { want = WANT_APPS; allApps = false; L.i("home: dashboard chosen (until the phone next connects or disconnects)"); placeAa() },
            "Android Auto" to { want = WANT_AA; allApps = false; L.i("home: Android Auto chosen (until the phone next connects or disconnects)"); placeAa() },
            "All apps" to { want = WANT_APPS; allApps = !allApps || showingAa; L.i("home: ${if (allApps) "all apps" else "dashboard"} chosen (until the phone next connects or disconnects)"); placeAa() }
        ).let { segApps = it[0]; segAa = it[1]; segAll = it[2] }
        // (a long press opened the stock Android Auto app, full screen, until 0.16.0; the owner, 19 Dec 2026: opened by hand
        // it showed a broken picture, and "I don't think we need the full screen anymore". It is still in the app list.)
        large = prefs.getBoolean("aa_large", true)
        segment(968, 220, "◧ Large" to { large = true; prefs.edit().putBoolean("aa_large", true).apply(); showingAa = !showingAa; placeAa() },
            "◫ Half" to { large = false; prefs.edit().putBoolean("aa_large", false).apply(); showingAa = !showingAa; placeAa() }).let { segLarge = it[0]; segHalf = it[1] }
        put(root, txt(24f, Color.WHITE).apply {
            text = "⚙"; gravity = Gravity.CENTER; contentDescription = "CAN Link settings"
            background = GradientDrawable().apply { cornerRadius = 22f * u; setColor(Cluster.CARD) }
            setOnClickListener { startActivity(Intent(this@HomeActivity, MainActivity::class.java)) }
        }, 1202, 10, 54, 46)

        // --- the apps layout: energy and power on the left, the car in the middle, trip / playing / climate on the right
        clusterBox = android.widget.FrameLayout(this); put(root, clusterBox, 0, 0, -1, -1)
        EnergyGauge(this, u).also { energy.add(it); put(clusterBox, it, 26, 64, 360, 300) }
        PowerGauge(this, u).also { power.add(it); put(clusterBox, it, 26, 360, 360, 190) }
        CarClusterView(this, u).also { cars.add(it); put(clusterBox, birdOnTap(it), 400, 64, 470, 500 + more) }
        val tripCard = card(); put(clusterBox, tripCard, 890, 64, 366, 132)
        put(tripCard, txt(13f, Cluster.FAINT).apply { text = "TRIP TODAY"; letterSpacing = 0.12f }, 18, 16, -2, -2)
        tripKm = txt(30f, Color.WHITE, true); put(tripCard, tripKm, 18, 46, -2, -2); put(tripCard, txt(13f, Cluster.DIM).apply { text = "km" }, 18, 86, -2, -2)
        tripKwh = txt(30f, Color.WHITE, true); put(tripCard, tripKwh, 128, 46, -2, -2); put(tripCard, txt(13f, Cluster.DIM).apply { text = "kWh used" }, 128, 86, -2, -2)
        tripWh = txt(30f, Color.WHITE, true); put(tripCard, tripWh, 238, 46, -2, -2); put(tripCard, txt(13f, Cluster.DIM).apply { text = "Wh/km" }, 238, 86, -2, -2)
        val playCard = card(); put(clusterBox, playCard, 890, 208, 366, 150)
        fun art() = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF7B4BD1.toInt(), 0xFFD1478C.toInt())).apply { cornerRadius = 14f * u } }
        art().also { npArts.add(it); put(playCard, it, 18, 27, 96, 96) }
        npSource = txt(13f, Cluster.FAINT).apply { text = "NOW PLAYING"; letterSpacing = 0.12f; maxLines = 1 }; put(playCard, npSource, 128, 18, 226, -2)
        txt(19f, Color.WHITE, true).also { npTitles.add(it); it.text = "Nothing playing"; it.maxLines = 1; it.ellipsize = android.text.TextUtils.TruncateAt.END; put(playCard, it, 128, 42, 226, -2) }
        txt(15f, Cluster.DIM).also { npArtists.add(it); it.maxLines = 1; it.ellipsize = android.text.TextUtils.TruncateAt.END; put(playCard, it, 128, 70, 226, -2) }
        fun buttons(parent: android.view.ViewGroup, x: Int, y: Int, size: Int, step: Int) = intArrayOf(0, 1, 2).forEach { k ->
            MediaButton(this, k).also { b -> if (k == 1) npPlays.add(b); b.setOnClickListener { when (k) { 0 -> nowPlaying.previous(); 1 -> nowPlaying.playPause(); else -> nowPlaying.next() } }; put(parent, b, x + k * step, y, size, size) }
        }
        buttons(playCard, 120, 98, 42, 58)
        val climCard = card(); put(clusterBox, climCard, 890, 370, 366, 104)
        put(climCard, txt(13f, Cluster.FAINT).apply { text = "CLIMATE"; letterSpacing = 0.12f }, 18, 18, -2, -2)
        climTemp = txt(30f, Color.WHITE, true); put(climCard, climTemp, 18, 42, -2, -2)
        climText = txt(15f, Cluster.DIM).apply { setLineSpacing(0f, 1.3f) }; put(climCard, climText, 140, 30, 210, -2)
        // the dock: the favourites (All apps and CAN Link's page are in the top bar; the car itself opens the bird view)
        favRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        put(clusterBox, favRow, 26, 570 + more, 920, 84)
        // all the apps, as a panel over the car and the cards ("All apps" in the top bar opens and shuts it)
        appsPanel = card().apply { visibility = View.GONE }; put(clusterBox, appsPanel, 400, 64, 856, 500 + more)
        grid = GridView(this).apply {
            numColumns = 6; verticalSpacing = (6 * u).toInt(); horizontalSpacing = (4 * u).toInt(); stretchMode = GridView.STRETCH_COLUMN_WIDTH
            isVerticalScrollBarEnabled = false; selector = GradientDrawable().apply { cornerRadius = 12f * u; setColor(0x33FFFFFF) }
            setOnItemClickListener { _, _, i, _ -> if (i == apps.size) showHidden() else apps.getOrNull(i)?.let { allApps = false; placeAa(); launch(it) } }
            setOnItemLongClickListener { _, _, i, _ -> apps.getOrNull(i)?.let { appMenu(it) }; true }
            setPadding((10 * u).toInt(), (14 * u).toInt(), (10 * u).toInt(), (10 * u).toInt())
        }
        // the hint for pinning lives here, where the apps are (the owner, 19 Dec 2026: "irrelevant outside")
        appsPanel.addView(TextView(this).apply {
            text = "Long-press an app to pin it to the home (five at most) or to hide it"
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 15f * u); setTextColor(0xFF6F8394.toInt())
        }, android.widget.FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = (20 * u).toInt(); topMargin = (14 * u).toInt() })
        appsPanel.addView(grid, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { topMargin = (36 * u).toInt() })

        // --- Android Auto fitted (the owner, 19 Dec 2026: no Large / Half, "better fit to the screen with everything in
        // place"): the picture from the strip to the right edge and down to the bottom bar, in the shape the phone is
        // asked for (AaShape); in the strip the charge, speed, power, the car (it opens the bird view), climate and trip
        fit = LinkService.prefs(this).getBoolean("aa_fit", true)
        fitBox = android.widget.FrameLayout(this).apply { visibility = View.GONE }; put(root, fitBox, 0, 0, -1, -1)
        EnergyGauge(this, u, compact = true).also { energy.add(it); put(fitBox, it, 22, 62, 260, 186) }
        txt(44f, Color.WHITE, true).also { speeds.add(it); it.gravity = Gravity.CENTER; put(fitBox, it, 16, 244, 272, -2) }
        PowerGauge(this, u, bar = true).also { power.add(it); put(fitBox, it, 28, 298, 248, 68) }
        txt(13f, 0xFFFFB3AD.toInt(), true).also { warns.add(it); put(fitBox, it, 28, 366, 248, -2) }
        // (the warning stands in words above the car here: drawn over this small a car it covered the wheels' speeds, seen 19 Dec 2026)
        CarClusterView(this, u, header = false, chipScale = 0.5f, warning = false).also { cars.add(it); put(fitBox, birdOnTap(it), 62, 386, 180, 156 + more) }
        txt(15f, Cluster.TEXT).also { climates.add(it); put(fitBox, card().apply { addView(it, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { leftMargin = (14 * u).toInt(); topMargin = (13 * u).toInt() }) }, 16, 546 + more, 272, 48) }
        txt(15f, Cluster.TEXT).also { trips.add(it); put(fitBox, card().apply { addView(it, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { leftMargin = (14 * u).toInt(); topMargin = (13 * u).toInt() }) }, 16, 600 + more, 272, 48) }
        fitHint = txt(15f, Cluster.DIM).apply { text = "Connect the phone again once: Android Auto will then fill this space"; gravity = Gravity.CENTER; visibility = View.GONE }
        put(root, fitHint, AaShape.X, 622 + more, AaShape.W, -2)

        // --- Android Auto large: a strip on the left
        largeBox = android.widget.FrameLayout(this).apply { visibility = View.GONE }; put(root, largeBox, 0, 0, -1, -1)
        EnergyGauge(this, u, compact = true).also { energy.add(it); put(largeBox, it, 20, 64, 270, 200) }
        txt(48f, Color.WHITE, true).also { speeds.add(it); it.gravity = Gravity.CENTER; put(largeBox, it, 20, 262, 270, -2) }
        PowerGauge(this, u, bar = true).also { power.add(it); put(largeBox, it, 30, 326, 250, 64) }
        txt(14f, 0xFFFFB3AD.toInt(), true).also { warns.add(it); put(largeBox, it, 30, 392, 250, -2) }
        txt(16f, Cluster.TEXT).also { climates.add(it); put(largeBox, card().apply { addView(it, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { leftMargin = (14 * u).toInt(); topMargin = (14 * u).toInt() }) }, 26, 432, 258, 56) }
        txt(16f, Cluster.TEXT).also { trips.add(it); put(largeBox, card().apply { addView(it, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { leftMargin = (14 * u).toInt(); topMargin = (14 * u).toInt() }) }, 26, 498, 258, 56) }

        // --- Android Auto half: a compact cluster and the car on the left, now playing under Android Auto
        halfBox = android.widget.FrameLayout(this).apply { visibility = View.GONE }; put(root, halfBox, 0, 0, -1, -1)
        EnergyGauge(this, u, compact = true).also { energy.add(it); put(halfBox, it, 10, 64, 240, 200) }
        txt(44f, Color.WHITE, true).also { speeds.add(it); it.gravity = Gravity.CENTER; put(halfBox, it, 10, 262, 240, -2) }
        PowerGauge(this, u, bar = true).also { power.add(it); put(halfBox, it, 26, 324, 210, 64) }
        txt(15f, Cluster.TEXT).also { trips.add(it); put(halfBox, card().apply { addView(it, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { leftMargin = (14 * u).toInt(); topMargin = (14 * u).toInt() }) }, 20, 392, 226, 56) }
        txt(15f, Cluster.TEXT).also { climates.add(it); put(halfBox, card().apply { addView(it, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { leftMargin = (14 * u).toInt(); topMargin = (14 * u).toInt() }) }, 20, 458, 226, 56) }
        CarClusterView(this, u, header = false, chipScale = 0.6f).also { cars.add(it); put(halfBox, birdOnTap(it), 256, 64, 250, 430) }
        val npBar = card(); put(halfBox, npBar, 512, 504, 744, 80); halfNpBar = npBar
        art().also { npArts.add(it); put(npBar, it, 12, 11, 58, 58) }
        txt(17f, Color.WHITE, true).also { npTitles.add(it); it.text = "Nothing playing"; it.maxLines = 1; it.ellipsize = android.text.TextUtils.TruncateAt.END; put(npBar, it, 84, 16, 460, -2) }
        txt(14f, Cluster.DIM).also { npArtists.add(it); it.maxLines = 1; it.ellipsize = android.text.TextUtils.TruncateAt.END; put(npBar, it, 84, 44, 460, -2) }
        buttons(npBar, 570, 18, 44, 56)

        // Android Auto itself (a dot in the corner while the apps show: AaLink)
        aaDirect = LinkService.prefs(this).getBoolean("aa_direct", true)
        aaView = if (aaDirect) android.view.SurfaceView(this) else TextureView(this)
        root.addView(aaView, android.widget.FrameLayout.LayoutParams(1, 1))
        aaNoPhone = txt(22f, Cluster.DIM).apply {
            text = "Phone not connected"; gravity = Gravity.CENTER; setBackgroundColor(Color.BLACK); visibility = View.GONE
        }
        root.addView(aaNoPhone, android.widget.FrameLayout.LayoutParams(1, 1))
        aa = AaLink(this, aaView)
        prefs.edit().remove("aa_want").apply()       // (0.11.0 kept the choice for good)
        setContentView(root, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        showingAa = true; placeAa()                   // (so that the first pass sets everything, not only what changed)
        showTrack()                                   // (nothing yet: the half layout's bar starts hidden)
    }

    override fun onResume() {
        super.onResume()
        // the setting changed on CAN Link's page: this screen is made again with the other kind of view
        if (LinkService.prefs(this).getBoolean("aa_direct", true) != aaDirect || LinkService.prefs(this).getBoolean("aa_fit", true) != fit ||
            LinkService.prefs(this).getBoolean("home_no_bar", true) != noBar) {
            L.i("home: made again for an Android Auto setting"); LinkService.instance?.shapeNow(); recreate(); return
        }
        // however this screen came up (a wake, the Home key, the first start): the reader and its companions are to run
        try { startService(Intent(this, LinkService::class.java)) } catch (_: Exception) {}
        loadApps()
        showing = true
        hideBar()
        // (kept on disk: should the app be stopped without this screen's leave, an install or a crash, it is brought back; see LinkService)
        LinkService.prefs(this).edit().putBoolean("home_in_front", true).apply()
        aa.attach()
        nowPlaying.start()
        ui.post(refresh)
    }
    override fun onPause() {
        showing = false; ui.removeCallbacks(refresh); aa.detach(); nowPlaying.stop()
        LinkService.prefs(this).edit().putBoolean("home_in_front", false).apply()
        super.onPause()
    }
    override fun onDestroy() { aa.release(); super.onDestroy() }
    /**
     * The stereo's bottom bar (Home, Back, the phone, the clock) hidden while this screen shows (the owner, 19 Dec 2026:
     * "those buttons are already on stereo as touch buttons"): this screen then has the whole 720 lines. A swipe up from
     * the bottom edge shows the bar for a moment. Asked for again whenever this window gets the touch back (a dialog
     * or the bar's own showing drops it).
     */
    private fun hideBar() {
        if (!noBar) return
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideBar() }

    override fun onBackPressed() {}                     // a home screen has nothing behind it

    private val refresh = object : Runnable {
        override fun run() {
            val now = Date()
            clock.text = SimpleDateFormat("HH:mm", Locale.US).format(now)
            date.text = SimpleDateFormat("EEE d MMM", Locale.US).format(now)
            val svc = LinkService.instance; val c = svc?.car
            outside.text = c?.outsideC?.let { "$it °C outside" } ?: ""
            volts.text = c?.volts12?.let { "%.1f V".format(it) } ?: ""
            if (c != null) {
                val pc = c.chargePercent
                val wh = listOfNotNull(c.whPerKmA, c.whPerKmB).filter { it > 0 }.minOrNull()
                val est = if (c.rangeKm == null && pc != null && wh != null) Math.round(Math.round(pc) / 100f * Cluster.BATTERY_WH / wh.coerceIn(80, 250)) else null
                for (g in energy) { g.percent = pc; g.rangeKm = c.rangeKm ?: est; g.estimated = c.rangeKm == null; g.invalidate() }
                val kw = Cluster.kw(c)
                for (g in power) { g.kw = kw; g.pedal = c.pedal; g.brake = c.brakePressure; g.invalidate() }
                for (v in cars) { v.car = c; v.invalidate() }
                val kmh = Cluster.kmh(c)
                val sp = android.text.SpannableString("%.0f km/h  %s".format(kmh, c.selector?.toString() ?: ""))
                val unitAt = sp.indexOf(" km/h")
                sp.setSpan(android.text.style.RelativeSizeSpan(0.35f), unitAt, unitAt + 5, 0)
                sp.setSpan(android.text.style.ForegroundColorSpan(Cluster.DIM), unitAt, unitAt + 5, 0)
                sp.setSpan(android.text.style.ForegroundColorSpan(Cluster.BLUE), unitAt + 5, sp.length, 0)
                sp.setSpan(android.text.style.RelativeSizeSpan(0.75f), unitAt + 5, sp.length, 0)
                for (t in speeds) t.text = sp
                val w = Cluster.warnings(c).firstOrNull()
                for (t in warns) t.text = w?.let { "⚠ $it" } ?: ""
                val cl = c.climate
                val climLine = if (cl == null) "Climate –" else if (!cl.on) "Climate off" else "${cl.temperature.removeSuffix(" °C")}°  ·  ${if (cl.auto) "Auto" else "Fan ${cl.fan}"}${if (cl.ac) " · AC" else ""}"
                for (t in climates) t.text = climLine
                climTemp.text = if (cl == null) "–" else if (!cl.on) "OFF" else cl.temperature.replace(" °C", "°")
                climText.text = if (cl == null || !cl.on) "" else "${if (cl.auto) "Auto" else "Manual"} · AC ${if (cl.ac) "on" else "off"}\nFan ${cl.fan}${if (cl.air.isNotEmpty()) " · " + cl.air.replaceFirstChar { it.uppercase() } else ""}"
            }
            svc?.trip?.let { t ->
                tripKm.text = "%.1f".format(t.km); tripKwh.text = "%.1f".format(t.kwh); tripWh.text = t.whPerKm?.let { "%.0f".format(it) } ?: "–"
                val line = "%.1f km  ·  %s Wh/km".format(t.km, t.whPerKm?.let { "%.0f".format(it) } ?: "–")
                for (x in trips) x.text = line
            }
            placeAa()
            aaReport()
            ui.postDelayed(this, 250)                     // four times a second: the power bar follows the pedal
        }
    }

    private var loadingApps = false; private var loadAppsAgain = false

    /**
     * The apps and their names are read off the main thread: sorting them by name asks the system for every app's
     * label, which held this screen up for 0.7 s at the stereo's wake (19 Dec 2026). Shown when read.
     */
    private fun loadApps() {
        if (loadingApps) { loadAppsAgain = true; return }
        loadingApps = true
        val pm = packageManager
        Thread({
            val list = try {
                pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                    .filter { it.activityInfo.packageName != packageName && it.activityInfo.packageName !in BIRD_VIEW }   // the car opens it
                    .sortedBy { it.loadLabel(pm).toString().lowercase(Locale.US) }
            } catch (e: Throwable) { L.e("home: the list of apps", e); null }
            runOnUiThread {
                loadingApps = false
                if (list != null && !isDestroyed) showApps(list)
                if (loadAppsAgain) { loadAppsAgain = false; loadApps() }
            }
        }, "home-apps").start()
    }

    private fun showApps(list: List<ResolveInfo>) {
        val pm = packageManager
        all = list
        val fav = listPref("fav"); val hidden = listPref("hidden")
        val key = all.joinToString(",") { keyOf(it) } + "#" + fav + "#" + hidden
        if (key == shown) return
        shown = key
        apps = all.filter { keyOf(it) !in hidden && keyOf(it) !in fav }
        val d = resources.displayMetrics.density
        // the favourites, in the order the owner put them
        favRow.removeAllViews()
        val favs = fav.mapNotNull { k -> all.firstOrNull { keyOf(it) == k } }
        for (f in favs) favRow.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(ImageView(context).apply { setImageDrawable(try { f.loadIcon(pm) } catch (_: Throwable) { null }) }, LinearLayout.LayoutParams((56 * u).toInt(), (56 * u).toInt()))
            addView(TextView(context).apply { text = f.loadLabel(pm); setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 12f * u); setTextColor(0xFFDCE4EC.toInt()); gravity = Gravity.CENTER; maxLines = 1; setPadding(0, (3 * u).toInt(), 0, 0) },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            setOnClickListener { launch(f) }
            setOnLongClickListener { favMenu(f); true }
            layoutParams = LinearLayout.LayoutParams((88 * u).toInt(), WRAP_CONTENT).apply { setMargins(0, 0, (14 * u).toInt(), 0) }
        })
        val hiddenCount = hidden.count { k -> all.any { keyOf(it) == k } }
        grid.adapter = object : BaseAdapter() {
            override fun getCount() = apps.size + (if (hiddenCount > 0) 1 else 0)
            override fun getItem(i: Int) = apps.getOrNull(i)
            override fun getItemId(i: Int) = i.toLong()
            override fun getView(i: Int, old: View?, parent: ViewGroup?): View {
                val v = (old as? LinearLayout) ?: LinearLayout(this@HomeActivity).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, (8 * d).toInt(), 0, (6 * d).toInt())
                    addView(ImageView(context), LinearLayout.LayoutParams((54 * d).toInt(), (54 * d).toInt()))
                    addView(TextView(context).apply { textSize = 13f; setTextColor(0xFFDCE4EC.toInt()); gravity = Gravity.CENTER; maxLines = 2; setPadding(0, (4 * d).toInt(), 0, 0) },
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }
                val info = apps.getOrNull(i)
                if (info == null) {
                    (v.getChildAt(0) as ImageView).setImageDrawable(null)
                    (v.getChildAt(1) as TextView).text = "Hidden apps ($hiddenCount)"
                } else {
                    (v.getChildAt(0) as ImageView).setImageDrawable(try { info.loadIcon(pm) } catch (_: Throwable) { null })
                    (v.getChildAt(1) as TextView).text = info.loadLabel(pm)
                }
                return v
            }
        }
    }

    /** Long-press on an app in the list: pin it, or hide it from this page. */
    private fun appMenu(r: ResolveInfo) {
        val k = keyOf(r)
        android.app.AlertDialog.Builder(this).setTitle(r.loadLabel(packageManager))
            .setItems(arrayOf("Pin to favourites", "Hide from this page")) { _, w ->
                if (w == 0) { if (listPref("fav").size >= 5) android.widget.Toast.makeText(this, "Five favourites at most: unpin one first", android.widget.Toast.LENGTH_SHORT).show() else putList("fav", listPref("fav") + k) }
                else putList("hidden", listPref("hidden") + k)
            }.setNegativeButton("Cancel", null).show()
    }

    /** Long-press on a favourite: move it, or unpin it. */
    private fun favMenu(r: ResolveInfo) {
        val k = keyOf(r); val fav = listPref("fav").toMutableList(); val at = fav.indexOf(k)
        android.app.AlertDialog.Builder(this).setTitle(r.loadLabel(packageManager))
            .setItems(arrayOf("Move left", "Move right", "Unpin")) { _, w ->
                when (w) {
                    0 -> if (at > 0) { fav.removeAt(at); fav.add(at - 1, k); putList("fav", fav) }
                    1 -> if (at >= 0 && at < fav.size - 1) { fav.removeAt(at); fav.add(at + 1, k); putList("fav", fav) }
                    else -> putList("fav", fav - k)
                }
            }.setNegativeButton("Cancel", null).show()
    }

    /** The hidden apps: tap one to show it on the page again. */
    private fun showHidden() {
        val hidden = listPref("hidden").mapNotNull { k -> all.firstOrNull { keyOf(it) == k } }
        if (hidden.isEmpty()) return
        android.app.AlertDialog.Builder(this).setTitle("Hidden apps: tap one to show it again")
            .setItems(hidden.map { it.loadLabel(packageManager) }.toTypedArray()) { _, w -> putList("hidden", listPref("hidden") - keyOf(hidden[w])) }
            .setNegativeButton("Close", null).show()
    }

    private fun launch(info: ResolveInfo) {
        try {
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(ComponentName(info.activityInfo.packageName, info.activityInfo.name))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        } catch (e: Exception) { L.i("home: ${info.activityInfo.packageName} could not be opened: $e") }
    }

    private fun open(packages: List<String>) {
        for (p in packages) {
            val i = packageManager.getLaunchIntentForPackage(p) ?: continue
            try { startActivity(i); return } catch (e: Exception) { L.i("home: $p could not be opened: $e") }
        }
    }

    companion object {
        val BIRD_VIEW = listOf("com.rcc.birdview", "com.rcc.birdview.sim")
        const val WANT_AUTO = 0; const val WANT_AA = 1; const val WANT_APPS = 2
        /** This screen is in front: it shows the climate itself, so the pop-up row stays away. */
        @Volatile var showing = false

        /** The home screen that is not ours: the stereo's launcher. */
        fun stockHome(ctx: Context): ComponentName? =
            ctx.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
                .map { it.activityInfo }.filter { it.packageName != ctx.packageName }
                .let { all -> all.firstOrNull { it.packageName == STOCK_HOME } ?: all.firstOrNull() }      // the stereo's own before any other home app
                ?.let { ComponentName(it.packageName, it.name) }

        fun isOn(ctx: Context) = ctx.packageManager.getComponentEnabledSetting(ComponentName(ctx, HomeActivity::class.java)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

        /**
         * Makes this screen the stereo's home, or hands the home back to the stereo's launcher. Returns what was done,
         * in words. (The home is set with the system's own "cmd package set-home-activity", which this app may run on
         * the stereo because it is a system app; elsewhere the owner is asked by Android at the next press of Home.)
         */
        fun set(ctx: Context, on: Boolean): String {
            val mine = ComponentName(ctx, HomeActivity::class.java)
            return try {
                // handing the home back: the stereo's own is switched on again first, so that it can be found
                val back = if (!on) stockApp(ctx, true) else ""
                val stock = stockHome(ctx)
                ctx.packageManager.setComponentEnabledSetting(mine,
                    if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
                val want = if (on) mine else stock
                val out = if (want == null) "no other home screen found" else try {
                    val p = Runtime.getRuntime().exec(arrayOf("cmd", "package", "set-home-activity", want.flattenToShortString()))
                    val text = p.inputStream.bufferedReader().readText().trim() + " " + p.errorStream.bufferedReader().readText().trim()
                    p.waitFor(); text.trim()
                } catch (e: Throwable) { "not set by itself (${e.javaClass.simpleName}): Android will ask at the next press of Home" }
                // CAN Link the home: the stereo's own is switched off after (it ran in the background, two processes and
                // about 230 MB, and was only ever reached through a tile here: the owner, 18 Dec 2026)
                val off = if (on) stockApp(ctx, false) else ""
                (if (on) "home screen: CAN Link" else "home screen: back to the stereo's own") + " ($out)" + back + off
            } catch (e: Throwable) { "home screen not changed: ${e.javaClass.simpleName} ${e.message}" }
        }

        /** The stereo's own home app, the launcher, and its widgets' app (also off: the owner, 18 Dec 2026, "if I notice anything missing then I will tell"). */
        const val STOCK_HOME = "com.flyaudio.launcher"
        val STOCK_APPS = listOf(STOCK_HOME, "com.flyaudio.launcher.widget")

        /**
         * The stereo's own home app switched on or off (Android's own "disabled by the owner", as the system user may);
         * returns what changed, in words ("" when nothing did). Switched on again by the same switch going off.
         */
        fun stockApp(ctx: Context, enable: Boolean): String {
            val pm = ctx.packageManager
            val out = StringBuilder()
            for (pkg in STOCK_APPS) {
                val now = try { pm.getApplicationEnabledSetting(pkg) } catch (_: IllegalArgumentException) { continue }
                val off = now == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER || now == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                if (off != enable) continue
                val name = if (pkg == STOCK_HOME) "the stereo's own home" else "its widgets ($pkg)"
                try {
                    pm.setApplicationEnabledSetting(pkg, if (enable) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, 0)
                    out.append("; $name ${if (enable) "switched on again" else "switched off"}")
                } catch (e: Throwable) { out.append("; $name not switched ${if (enable) "on" else "off"}: ${e.javaClass.simpleName} ${e.message}") }
            }
            return out.toString()
        }
    }
}
