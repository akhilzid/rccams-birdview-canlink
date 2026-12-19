package com.rcc.birdview

import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The recordings as drives. The recorder writes one file a minute; here the files that follow one another without
 * a break are one drive, from where the recording began to where it stopped (the owner, 16 Dec 2026: "list the
 * files in player per drive (start to stop) as single file than each segments in 1min").
 */
object Drives {
    /** One of the recorder's files, named without its ending: BV_yyyyMMdd_HHmmss or ..._star. */
    class Segment(val base: File, val start: Long, val starred: Boolean) {
        var ms = 60_000L                                  // how long it runs (from its table's last row)
        val video get() = File(base.path + ".mp4")
    }

    class Drive(val segments: List<Segment>) {
        val start get() = segments.first().start
        val ms get() = segments.sumOf { it.ms }
        val starred get() = segments.any { it.starred }
        val key get() = segments.first().base.name.removeSuffix("_star")
    }

    private val NAME = Regex("""^BV_(\d{8}_\d{6})(_star)?\.mp4$""")
    private val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    /** How long a file runs: the last row of its table (picture, video_ms, ...). 60 s when that cannot be read. */
    private fun length(base: File): Long {
        try {
            val f = File(base.path + ".csv")
            if (!f.isFile || f.length() < 80) return 60_000L
            RandomAccessFile(f, "r").use { r ->
                val n = Math.min(400L, f.length()).toInt()
                r.seek(f.length() - n)
                val b = ByteArray(n); r.readFully(b)
                val last = String(b).trim().substringAfterLast('\n')
                return (last.split(',')[1].toDouble()).toLong().coerceIn(1_000L, 600_000L) + 40
            }
        } catch (_: Exception) { return 60_000L }
    }

    /** All recordings under the recorder's folders (the disk's day folders and the stereo's own storage), newest drive first. */
    fun scan(roots: List<File>): List<Drive> {
        val all = ArrayList<Segment>()
        fun take(dir: File, deeper: Boolean) {
            for (f in dir.listFiles() ?: return) {
                if (f.isDirectory) { if (deeper && f.name.length == 8) take(f, false); continue }
                val m = NAME.matchEntire(f.name) ?: continue
                if (f.length() < 50_000) continue                      // cut short before anything was in it
                val t = try { stamp.parse(m.groupValues[1])!!.time } catch (_: Exception) { continue }
                all.add(Segment(File(f.path.removeSuffix(".mp4")), t, m.groupValues[2].isNotEmpty()))
            }
        }
        for (r in roots) take(r, true)
        all.sortBy { it.start }
        for (s in all) s.ms = length(s.base)
        val drives = ArrayList<Drive>()
        var run = ArrayList<Segment>()
        for (s in all) {
            // the next file of the same drive begins where the one before ended (within a few seconds)
            if (run.isNotEmpty() && Math.abs(s.start - (run.last().start + run.last().ms)) > 4_000) { drives.add(Drive(run)); run = ArrayList() }
            run.add(s)
        }
        if (run.isNotEmpty()) drives.add(Drive(run))
        drives.removeAll { it.ms < 3_000 }                     // a few pictures caught as the cameras were closing: nothing to watch
        drives.reverse()
        return drives
    }

    /** Stars or un-stars every file of a drive: "_star" in the names, which the turning over of recordings leaves alone. */
    fun star(d: Drive, on: Boolean): Drive {
        val out = ArrayList<Segment>()
        for (s in d.segments) {
            val plain = s.base.name.removeSuffix("_star")
            val to = File(s.base.parentFile, if (on) plain + "_star" else plain)
            if (to.name != s.base.name) for (ext in listOf(".mp4", ".csv", ".can")) {
                val f = File(s.base.path + ext)
                if (f.isFile) f.renameTo(File(to.path + ext))
            }
            out.add(Segment(to, s.start, on).also { it.ms = s.ms })
        }
        return Drive(out)
    }

    /**
     * Deletes one drive: exactly the files of its own list, by name, and nothing else. Starred drives are refused
     * (un-star first). Returns how many videos went.
     */
    fun delete(d: Drive): Int {
        if (d.starred) return 0
        var gone = 0
        for (s in d.segments) {
            if (!NAME.matches(s.base.name + ".mp4")) continue
            for (ext in listOf(".mp4", ".csv", ".can")) {
                val f = File(s.base.path + ext)
                if (f.isFile && f.delete()) { if (ext == ".mp4") gone++; Storage.letGo(f) }
            }
            s.base.parentFile?.let { p -> if (p.name.length == 8 && p.list()?.isEmpty() == true) p.delete() }
        }
        return gone
    }

    /** The table of one file: for every picture its time in the video, steering, flags, speed, indicators. */
    class Table(base: File) {
        private val t = ArrayList<Int>(); private val steer = ArrayList<Float>(); private val flags = ArrayList<Int>()
        private val kmh = ArrayList<Float>(); private val ind = ArrayList<Int>(); private val clock = ArrayList<Long>()
        private val parkAt = ArrayList<Long>(); private val park = ArrayList<Int>()      // the parking sensors: clock time of each change, value (0 while not measuring)
        private fun readPark(f: File) {
            f.forEachLine { line ->
                val k = line.indexOf(',')
                if (k < 0 || line.length < k + 31 || !line.regionMatches(k + 1, "5aa5", 0, 4, true) || !line.regionMatches(k + 7, "41", 0, 2)) return@forEachLine
                val h = line.substring(k + 1)
                fun b(i: Int) = h.substring(i * 2, i * 2 + 2).toInt(16)
                val v = if (b(14) == 1) CarSignals.parkPacked(b(4), b(5), b(6), b(7)) else 0
                if (park.isEmpty() || park.last() != v) { parkAt.add(line.substring(0, k).toLong()); park.add(v) }
            }
        }
        init {
            try {
                // The sensors speak only when something changes: what they said last in the file before this one
                // (the same drive's minute before) still holds when this one begins.
                val own = File(base.path + ".can")
                val before = own.parentFile?.listFiles()?.filter { it.name.endsWith(".can") && it.name.startsWith("BV_") && it.name < own.name }?.maxByOrNull { it.name }
                fun began(f: File): Long = try { java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).parse(f.name.substring(3, 18))?.time ?: 0L } catch (_: Exception) { 0L }
                if (before != null && began(own) - began(before) in 1..150_000) {
                    readPark(before)
                    if (park.isNotEmpty()) { val v = park.last(); parkAt.clear(); park.clear(); parkAt.add(0L); park.add(v) }
                }
                readPark(own)
            } catch (_: Exception) {}
            try {
                File(base.path + ".csv").forEachLine { line ->
                    val c = line.split(',')
                    if (c.size < 8 || c[0] == "picture") return@forEachLine
                    t.add(c[1].toDouble().toInt()); clock.add(c[2].toLongOrNull() ?: 0L)
                    steer.add(c[4].toFloatOrNull() ?: Float.NaN); flags.add(c[5].toIntOrNull() ?: -1)
                    kmh.add(c[6].toFloatOrNull() ?: Float.NaN); ind.add(c[7].trim().toIntOrNull() ?: 0)
                }
            } catch (_: Exception) {}
        }
        private fun at(ms: Int): Int {
            if (t.isEmpty()) return -1
            var lo = 0; var hi = t.size - 1
            while (lo < hi) { val mid = (lo + hi + 1) / 2; if (t[mid] <= ms) lo = mid else hi = mid - 1 }
            return lo
        }
        private fun parkOf(time: Long): Int {
            // the last change before this moment (a change to "not measuring" is kept as 0)
            var lo = 0; var hi = parkAt.size - 1
            if (hi < 0 || parkAt[0] > time) return 0
            while (lo < hi) { val mid = (lo + hi + 1) / 2; if (parkAt[mid] <= time) lo = mid else hi = mid - 1 }
            return park[lo]
        }
        fun replay(ms: Int): CarSignals.Replay? { val i = at(ms); return if (i < 0) null else CarSignals.Replay(steer[i].toDouble(), flags[i], ind[i], kmh[i], parkOf(clock[i])) }
        fun clockAt(ms: Int): Long { val i = at(ms); return if (i < 0) 0L else clock[i] }
    }
}

/**
 * The player: the list of drives on the left, the picture (the same drawing as live, fed from the recording) on
 * the right, and under it the bar with place, play and pause, the choice of view, star, delete and close.
 * The layout is the picture the owner agreed to (a mock-up, not included).
 *
 * While it is open the recorder is paused and the cameras are let go (the owner: "Pause the recorder while
 * playing as like normal dashboard cams do"); Engine.beginPlayback / endPlayback do that.
 */
class PlayerPanel(private val act: MainActivity, private val root: FrameLayout, private val pane: FrameLayout) {
    private val ui = Handler(Looper.getMainLooper())
    private fun px(v: Int) = Ui.px(act, v)
    private val listW = px(330)
    private val list = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(act).apply { setBackgroundColor(Ui.PANEL); addView(list) }
    private val bar = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF0F1318.toInt()); setPadding(px(22), px(10), px(22), px(8)) }
    private val whenText = Ui.text(act, "", 18f, 0xFFCFD6DE.toInt())
    private val whatText = Ui.text(act, "", 18f, 0xFFCFD6DE.toInt())
    private val posText = Ui.text(act, "", 18f, 0xFFCFD6DE.toInt())
    private val seek = SeekBar(act)
    private val playBtn = IconButton(act, IconButton.PAUSE).apply { solid = true }
    private val rateKey = Ui.key(act, "1×")
    private val starBtn = IconButton(act, IconButton.STAR).apply { plain = true }
    private val deleteKey = Ui.key(act, "Delete")
    private val viewKeys = LinkedHashMap<String, TextView>()
    private var drives: List<Drives.Drive> = emptyList()
    private var drive: Drives.Drive? = null
    private var rows = HashMap<String, View>()
    private var table: Drives.Table? = null
    private var tableOf = -1
    private var dragging = false
    private var rate = 1f
    private val dayFmt = SimpleDateFormat("EEEE d MMM", Locale.US)
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.US)
    private val clockFmt = SimpleDateFormat("d MMM · HH:mm:ss", Locale.US)
    var closed = false; private set

    init {
        // the picture moves to the right of the list and keeps its shape
        val w = root.width - listW
        val h = w * 720 / 1280
        pane.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.TOP or Gravity.START).apply { leftMargin = listW }
        root.addView(scroll, FrameLayout.LayoutParams(listW, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(bar, FrameLayout.LayoutParams(w, root.height - h, Gravity.BOTTOM or Gravity.START).apply { leftMargin = listW })

        val top = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        top.addView(whenText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(whatText.apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f))
        top.addView(posText.apply { gravity = Gravity.END }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(top)
        seek.max = 1000
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) drive?.let { posText.text = clock(p.toLong() * it.ms / 1000) + " / " + clock(it.ms) } }
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar) { dragging = false; drive?.let { goTo(s.progress.toLong() * it.ms / 1000) } }
        })
        bar.addView(seek, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(44)))

        val keys = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fun add(v: View, w: Int, gap: Int = 8) = keys.addView(v, LinearLayout.LayoutParams(if (w > 0) px(w) else LinearLayout.LayoutParams.WRAP_CONTENT, px(60)).apply { rightMargin = px(gap) })
        add(IconButton(act, IconButton.BACK).apply { plain = true; setOnClickListener { jump(-10_000) } }, 54, 6)
        add(playBtn.apply { setOnClickListener { toggle() } }, 72, 6)
        add(IconButton(act, IconButton.FORTH).apply { plain = true; setOnClickListener { jump(10_000) } }, 54, 6)
        add(rateKey.apply { setOnClickListener { nextRate() } }, 54, 14)
        for ((label, v) in listOf("Auto" to "auto", "Front" to "front", "Rear" to "rear", "Left" to "left", "Right" to "right", "3D" to "3d")) {
            val k = Ui.key(act, label, 19f).apply { setPadding(px(10), 0, px(10), 0) }
            k.setOnClickListener { act.chooseView(v); marks() }
            viewKeys[v] = k
            add(k, 0, 6)
        }
        keys.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
        add(starBtn.apply { setOnClickListener { star() } }, 54, 6)
        add(deleteKey.apply { setPadding(px(10), 0, px(10), 0); setOnClickListener { delete() } }, 0, 6)
        add(Ui.key(act, "Close").apply { setPadding(px(12), 0, px(12), 0); setOnClickListener { act.closePlayer("closed") } }, 0, 0)
        bar.addView(keys)

        marks()
        refresh(null)
        ui.postDelayed({ tick.run() }, 250)
    }

    private fun clock(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
    private fun length(ms: Long): String { val m = Math.round(ms / 60000.0); return if (ms < 50_000) "${Math.max(1, ms / 1000)} s" else if (m >= 60) "%d h %02d min".format(m / 60, m % 60) else "$m min" }

    private fun marks() {
        val now = act.viewChoice()
        for ((v, k) in viewKeys) Ui.select(k, v == now)
    }

    /** Reads the folders again (in the background: a full disk has many files) and shows the list. */
    private fun refresh(select: String?) {
        Thread {
            val r = Engine.recorder
            val found = try { Drives.scan(listOfNotNull(r.disk, r.dir)) } catch (e: Throwable) { L.e("listing recordings", e); emptyList() }
            ui.post {
                if (closed) return@post
                drives = found
                build()
                val d = found.firstOrNull { it.key == select } ?: found.firstOrNull()
                if (d != null) open(d, hold = true) else { drive = null; whenText.text = "No recordings yet"; whatText.text = ""; posText.text = "" }
            }
        }.start()
    }

    private fun build() {
        list.removeAllViews(); rows.clear()
        var day = ""
        for (d in drives) {
            val dn = dayFmt.format(Date(d.start))
            if (dn != day) {
                day = dn
                list.addView(Ui.text(act, dn.uppercase(Locale.US), 15f, Ui.DIM).apply { setPadding(px(22), px(16), 0, px(6)) })
            }
            val line = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(px(22), 0, px(18), 0) }
            line.addView(Ui.text(act, timeFmt.format(Date(d.start)) + " – " + timeFmt.format(Date(d.start + d.ms)), 20f), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            line.addView(Ui.text(act, length(d.ms), 16f, Ui.DIM))
            if (d.starred) line.addView(IconButton(act, IconButton.STAR).apply { bare = true; on = true }, LinearLayout.LayoutParams(px(30), px(30)).apply { leftMargin = px(8) })
            line.setOnClickListener { open(d, hold = false) }
            rows[d.key] = line
            list.addView(line, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(56)))
            list.addView(View(act).apply { setBackgroundColor(0xFF1B222B.toInt()) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, px(1))))
        }
    }

    private fun open(d: Drives.Drive, hold: Boolean) {
        drive = d; table = null; tableOf = -1
        for ((k, v) in rows) v.setBackgroundColor(if (k == d.key) Ui.ROW else 0)
        starBtn.on = d.starred
        deleteKey.alpha = if (d.starred) 0.35f else 1f
        Engine.beginPlayback(d.segments.map { it.video.path })
        if (hold) Engine.source.pausePlay()
        Engine.source.setRate(rate)
    }

    private fun place(): Long {
        val d = drive ?: return 0
        val src = Engine.source
        if (src.ended) return d.ms
        var ms = 0L
        for (i in 0 until src.segment.coerceAtMost(d.segments.size)) ms += d.segments[i].ms
        return ms + src.positionMs
    }

    private fun goTo(ms: Long) {
        val d = drive ?: return
        var left = ms.coerceIn(0, Math.max(0, d.ms - 500))
        var i = 0
        while (i < d.segments.size - 1 && left >= d.segments[i].ms) { left -= d.segments[i].ms; i++ }
        Engine.source.seek(i, left.toInt())
    }

    private fun jump(by: Long) = goTo(place() + by)

    private fun toggle() {
        val src = Engine.source
        if (src.held || src.ended) src.resumePlay() else src.pausePlay()
    }

    private fun nextRate() {
        rate = if (rate < 2f) 2f else if (rate < 4f) 4f else 1f
        rateKey.text = "%.0f×".format(rate)
        Engine.source.setRate(rate)
    }

    private fun star() {
        val d = drive ?: return
        val src = Engine.source
        val at = place(); val was = src.held
        // the files change their names: let go of them first, then go on where it was
        src.close()
        val now = Drives.star(d, !d.starred)
        L.i(if (now.starred) "player: drive ${now.key} starred" else "player: star taken off drive ${now.key}")
        drives = drives.map { if (it.key == now.key) now else it }
        build()
        open(now, hold = was)
        ui.postDelayed({ if (!closed && drive?.key == now.key) goTo(at) }, 400)
    }

    private fun delete() {
        val d = drive ?: return
        if (d.starred) { act.say("Starred recordings are kept. Take the star off first."); return }
        Ask.show(root, "Delete this recording?", clockFmt.format(Date(d.start)) + ", " + length(d.ms) + ". It cannot be brought back.", null, "Delete", danger = true) {
            Engine.source.close()
            Thread {
                val n = try { Drives.delete(d) } catch (e: Throwable) { L.e("deleting a recording", e); 0 }
                L.i("player: drive ${d.key} deleted by the user ($n files of video)")
                ui.post { if (!closed) refresh(null) }
            }.start()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (closed) return
            val d = drive
            val src = Engine.source
            if (d != null) {
                val at = place()
                if (!dragging) { seek.progress = if (d.ms > 0) (at * 1000 / d.ms).toInt() else 0; posText.text = clock(at) + " / " + clock(d.ms) }
                playBtn.sign = if (src.held || src.ended) IconButton.PLAY else IconButton.PAUSE
                val i = src.segment.coerceIn(0, d.segments.size - 1)
                if (i != tableOf) { tableOf = i; val s = d.segments[i]; Thread { val t = Drives.Table(s.base); ui.post { if (tableOf == i) table = t } }.start() }
                val t = table
                val r = t?.replay(src.positionMs)
                Engine.signals.replay = r ?: CarSignals.Replay(Double.NaN, -1, 0, Float.NaN)
                val c = t?.clockAt(src.positionMs) ?: 0L
                whenText.text = clockFmt.format(Date(if (c > 0) c else d.start + at))
                whatText.text = if (src.state.startsWith("player error") || src.state.startsWith("recording:")) "This recording cannot be played" else if (r == null) "" else listOfNotNull(
                    if (r.flags >= 0 && (r.flags and 4) != 0) "reverse" else null,
                    if (!r.kmh.isNaN()) "%.0f km/h".format(r.kmh) else null,
                    when (r.indicator) { 1 -> "indicator right"; 2 -> "indicator left"; 4 -> "hazard lights"; else -> null }).joinToString(" · ")
            }
            marks()
            ui.postDelayed(this, 250)
        }
    }

    /** Takes the player's parts off the screen and gives the picture its whole place back. */
    fun close() {
        if (closed) return
        closed = true
        ui.removeCallbacks(tick)
        root.removeView(scroll); root.removeView(bar)
        pane.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
    }
}
