package com.rcc.birdview

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View

/**
 * Guide lines, distance marks and the status text, drawn over the camera picture.
 * It is drawn again only when something it shows has changed: drawing it on every screen refresh kept the
 * app's main thread busy and the camera picture fell to 4 a second (measured on the stereo, 15 Dec 2026).
 */
private const val FOLDED_HALF_MM = 862.0      // half the car's width with its mirrors folded (the folded car picture)

class OverlayView(ctx: Context, private val pack: Pack?, private val signals: CarSignals, private val mini: Boolean = false) : View(ctx) {
    // mini: over the small floating window, which shows one camera's view alone: only the right part's drawing, stretched to fit
    @Volatile var direction = -1               // -1 rear view and reversing lines, +1 front
    @Volatile var raw = false
    @Volatile var mode3d = false               // the right part shows the 3D view: no lines drawn over it
    @Volatile var side: String? = null         // "left" or "right" while that indicator is on: the right part shows that side
    @Volatile var both = false                 // the right part shows the two side views side by side (both chosen, or the hazard lights)
    @Volatile var showInfo = true
    @Volatile var status: () -> String = { "" }
    /** A short mark under the view's name when the status text is off: "REC 12:34", "Recording paused". Empty for none. */
    @Volatile var mark: () -> String = { "" }
    @Volatile var markColor = 0xFFE5383B.toInt()
    /** Whether the buttons at the right edge are on show: what is drawn there moves aside for them. */
    @Volatile var railShown: () -> Boolean = { false }
    private val chipBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
    private val chipDot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chipText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 18f }
    private val chipRect = android.graphics.RectF()
    private fun chip(c: Canvas, s: String, x: Float, y: Float, dot: Int?) {
        val w = chipText.measureText(s) + (if (dot != null) 50f else 28f)
        chipRect.set(x, y, x + w, y + 34f)
        c.drawRoundRect(chipRect, 17f, 17f, chipBg)
        if (dot != null) { chipDot.color = dot; c.drawCircle(x + 20f, y + 17f, 6.5f, chipDot) }
        c.drawText(s, x + (if (dot != null) 36f else 14f), y + 23.5f, chipText)
    }
    @Volatile var seeThrough = true            // draw the car's white outline in the bird view (always on: with the car's picture, or alone)
    private val doorBits get() = signals.vDoors// the car's door byte: open doors are drawn on the bird view, and views of a camera that moved are covered
    @Volatile var scene: Scene3D? = null       // gets the guide lines for the 3D view
    private var guideKey = ""
    private var smooth = Double.NaN
    /**
     * Above the ground memory's speed the guide lines, rulers and side lines are of no use (the owner, 18 Dec 2026): left
     * out from 15 km/h, back under 10 (the memory's own bounds, EngineService), whatever the memory is doing.
     */
    @Volatile private var guidesOff = false
    private var speedOff = false
    /**
     * Standing with the steering wheel untouched for IDLE_MS, they are left out too (the owner, 18 Dec 2026); back at once
     * when the wheel turns, the car rolls, or the direction changes. Not while rolling ("I don't think someone can drive
     * that steady while moving").
     */
    private var activeAt = 0L; private var activeSteer = Double.NaN; private var activeDir = 0
    private val IDLE_MS = 5000L
    private val STEER_MOVED = 3.0          // degrees of the steering wheel that count as turning it (it flickers by less)
    private var lastStep = 0L
    private var shown = ""                     // what the last drawing was made from
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val thin = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.DEFAULT_BOLD }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; typeface = Typeface.DEFAULT_BOLD }
    private val bar = Paint().apply { color = 0xFF1E1E1E.toInt() }
    private val ribbon = Path(); private val centre = Path()

    /** Follows the steering smoothly and asks for a new drawing when what is shown has changed. */
    private val step = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val dt = if (lastStep == 0L) 0.04 else (now - lastStep) / 1000.0
            lastStep = now
            val kmhNow = signals.vKmh
            if (!kmhNow.isNaN()) { if (kmhNow > 15f) speedOff = true else if (kmhNow < 10f) speedOff = false } else speedOff = false
            val sr = signals.vSteering
            val standing = !kmhNow.isNaN() && kmhNow == 0f
            if (activeAt == 0L || !standing || direction != activeDir || (!sr.isNaN() && (activeSteer.isNaN() || Math.abs(sr - activeSteer) >= STEER_MOVED))) {
                activeAt = now; activeDir = direction; if (!sr.isNaN()) activeSteer = sr
            }
            guidesOff = speedOff || (standing && now - activeAt > IDLE_MS)
            if (!sr.isNaN()) smooth = if (smooth.isNaN()) sr else smooth + (sr - smooth) * (1 - Math.exp(-dt / 0.093))
            val key = "%.0f|%d|%b|%b|%b|%s|%d|%d|%b|%s|%d|%d|%s|%d".format(smooth, direction, raw, mode3d, seeThrough, side, signals.vIndicator, doorBits, showInfo, status(), signals.vFlags, signals.speed,
                if (sr.isNaN()) "" else "%.0f".format(sr), L.lines().size) + (L.lines().lastOrNull() ?: "") + mark() + "%.0f".format(signals.vKmh) + "|" + signals.vPark + "|" + signals.vParkCm?.joinToString(",") + railShown() + (Engine.ready && Engine.renderer.folded) + both + guidesOff + "|" + (if (Engine.ready) Math.round(Engine.renderer.carShownNow * 20) else 20)
            if (key != shown) { shown = key; invalidate() }
            // the 3D view's lines, made again only when the steering or the direction has moved
            val sc = scene; val p = pack
            if (sc != null && p != null) {
                if (!mode3d) { if (sc.guide != null) { sc.guide = null; guideKey = "" } }
                else {
                    val park = signals.vPark; val cm = signals.vParkCm
                    val gk = "%.0f|%d|%d|%s|%b".format(if (smooth.isNaN()) 0.0 else smooth, direction, park, cm?.joinToString(","), guidesOff)
                    if (gk != guideKey) { guideKey = gk; sc.guide = Guide.bands((if (guidesOff) emptyList() else Guide.lines(direction, if (smooth.isNaN()) 0.0 else p.curve(smooth), p)) + Guide.parking(park, p, cm = cm)) }
                }
            }
            postDelayed(this, 40)
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(step) }
    override fun onDetachedFromWindow() { removeCallbacks(step); super.onDetachedFromWindow() }

    private fun label(c: Canvas, s: String, x: Float, y: Float, size: Float) {
        text.textSize = size; edge.textSize = size; edge.strokeWidth = size / 5
        c.drawText(s, x, y, edge); c.drawText(s, x, y, text)
    }

    private val shape = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f; color = Color.WHITE }
    private val box = Paint().apply { color = 0xFF141414.toInt() }
    private val hatch = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 6f; color = 0xFF34312E.toInt() }
    private val doorPath = Path()

    /** Open doors and the boot lid on the bird view: the shapes and names the simulator wrote (sim/doors.py). */
    private fun drawDoors(c: Canvas, p: Pack, open: List<Pack.Door>) {
        val named = HashSet<String>()
        // the coloured shapes only for a car model whose doors cannot move: otherwise the model's own doors stand open there
        if (p.carParts.size <= 1) for (d in open) {
            doorPath.rewind()
            var ok = true
            for (k in 0 until d.poly.size / 2) {
                val q = p.topPixel(d.poly[k * 2], d.poly[k * 2 + 1]) ?: run { ok = false; floatArrayOf(0f, 0f) }
                if (k == 0) doorPath.moveTo(q[0], q[1]) else doorPath.lineTo(q[0], q[1])
            }
            if (ok) { doorPath.close(); shape.color = d.color; c.drawPath(doorPath, shape); c.drawPath(doorPath, outline) }
        }
        text.textSize = 15f
        for (d in open) {
            val at = p.topPixel(d.labelAt[0].coerceIn(-p.ext[1] + 200, p.ext[0] - 200), d.labelAt[1].coerceIn(-p.ext[2] + 100, p.ext[2] - 100)) ?: continue
            val w = text.measureText(d.label)
            val x = (at[0] - w / 2).coerceIn(4f, p.left - w - 4f); val y = at[1]
            if (!named.add("${d.label}|${(x / 40).toInt()}|${(y / 40).toInt()}")) continue
            c.drawRect(x - 5, y - 17, x + w + 5, y + 6, box)
            text.color = d.color; c.drawText(d.label, x, y, text); text.color = Color.WHITE
        }
    }

    /** The right part covered, when the camera it would show has moved with its door. */
    private fun coverView(c: Canvas, p: Pack, title: String, sub: String) {
        val l = p.left.toFloat()
        c.save(); c.clipRect(l, 0f, 1280f, 720f)
        c.drawColor(0xFF22201E.toInt())
        var x = l - 720f
        while (x < 1280f) { c.drawLine(x, 720f, x + 720f, 0f, hatch); x += 44f }
        val cx = (l + 1280f) / 2
        text.textSize = 46f; var w = text.measureText(title)
        c.drawRect(cx - w / 2 - 18, 310f, cx + w / 2 + 18, 372f, box)
        text.color = 0xFFEB3C3C.toInt(); c.drawText(title, cx - w / 2, 357f, text); text.color = Color.WHITE
        text.textSize = 22f; w = text.measureText(sub)
        c.drawRect(cx - w / 2 - 14, 382f, cx + w / 2 + 14, 418f, box)
        c.drawText(sub, cx - w / 2, 407f, text)
        c.restore()
    }

    /** A warning band across the right part, which stays on show (the rear view with the boot open). */
    private fun warnBand(c: Canvas, p: Pack, title: String, sub: String) {
        val l = p.left.toFloat(); val cx = (l + 1280f) / 2
        shape.color = 0xD2A01414.toInt()
        c.drawRect(l, 60f, 1280f, 150f, shape)
        text.textSize = 40f; var w = text.measureText(title)
        c.drawText(title, cx - w / 2, 108f, text)
        text.textSize = 17f; w = text.measureText(sub)
        c.drawText(sub, cx - w / 2, 138f, text)
    }

    private val gaugeRect = android.graphics.RectF()
    /**
     * The parking sensors as two columns of six bars at the sides of the right part: the nearer the thing behind,
     * the further down the bars are lit (green, yellow, orange, red). It says "how near" in steps, as the car does:
     * no distance is claimed. The rear view is a mirror's, so the left sensor's column is on the left.
     */
    /**
     * A gauge of the sensor steps at each side of the rear view, and with the car's own distances (`cm`: left, right)
     * the distance in figures above it; then the steps follow the cm.
     */
    private fun drawGauge(c: Canvas, p: Pack, park: Int, cm: IntArray?) {
        val steps = if (cm != null) intArrayOf(Guide.parkStepOfCm(cm[0]), Guide.parkStepOfCm(cm[1]))
            else intArrayOf(maxOf0(CarSignals.parkStep(park, 0), CarSignals.parkStep(park, 1)), maxOf0(CarSignals.parkStep(park, 3), CarSignals.parkStep(park, 2)))
        for (sideIx in 0..1) {
            val step = steps[sideIx]
            if (step == 0) continue
            val x = if (sideIx == 0) p.left + 14f else if (!mini && railShown()) 1090f else 1280f - 14f - 58f
            if (cm != null) {
                val s = "${cm[sideIx]} cm"; text.textSize = 26f
                val tx = if (sideIx == 0) x - 6f else x + 64f - text.measureText(s)
                gaugeRect.set(tx - 8f, 404f, tx + text.measureText(s) + 8f, 440f); c.drawRoundRect(gaugeRect, 10f, 10f, chipBg)
                label(c, s, tx, 431f, 26f)
            }
            gaugeRect.set(x - 8f, 448f, x + 66f, 648f); c.drawRoundRect(gaugeRect, 12f, 12f, chipBg)
            for (k in 1..6) {                          // 6 at the top (far), 1 at the bottom (closest)
                val y = 460f + (6 - k) * 30f
                val wide = 30f + (6 - k) * 5.6f          // the bars widen towards the car
                gaugeRect.set(x + 29f - wide / 2, y, x + 29f + wide / 2, y + 22f)
                shape.color = if (k >= step) Guide.parkColor(k) else 0x55FFFFFF
                c.drawRoundRect(gaugeRect, 5f, 5f, shape)
            }
        }
    }
    /** The nearer of two steps, where 0 means "nothing". */
    private fun maxOf0(a: Int, b: Int) = if (a == 0) b else if (b == 0) a else Math.min(a, b)

    /** Is a side view the one that looks back along the car's side (the mirrors are folded)? */
    private fun looksBack(p: Pack, n: String) = Engine.ready && Engine.renderer.folded && p.foldViews[n] != null
    private fun sideLinesOf(p: Pack, n: String) = if (looksBack(p, n)) p.foldSideLines[n] else p.sideLines[n]

    /**
     * The two side views side by side in the right part (BirdRenderer draws of each the half towards the car): their
     * lines, their names, a bar between them, and a cover over the half whose front door is open.
     */
    private fun drawTwo(c: Canvas, p: Pack, open: List<Pack.Door>) {
        val l = p.left.toFloat(); val w = (1280f - l) / 2
        for ((k, n) in arrayOf("left", "right").withIndex()) {
            val x0 = l + k * w
            val v = (if (looksBack(p, n)) p.foldViews[n] else p.views[n]) ?: continue
            val from = v.width * (if (n == "left") BirdRenderer.TWO_FROM_LEFT else BirdRenderer.TWO_FROM_RIGHT)      // the half of the view that is on show starts here
            val door = open.firstOrNull { it.name == "front_$n" }
            c.save(); c.clipRect(x0, 0f, x0 + w, 720f)
            if (door == null) { if (!guidesOff) sideLinesOf(p, n)?.let { drawLines(c, it, v::toPixel, x0 - from) } }
            else {
                c.drawColor(0xFF22201E.toInt())
                text.textSize = 30f; text.color = 0xFFEB3C3C.toInt()
                val tw = text.measureText(door.label); c.drawText(door.label, x0 + (w - tw) / 2, 350f, text); text.color = Color.WHITE
                text.textSize = 17f; val sub = "camera off while the door is open"
                c.drawText(sub, x0 + (w - text.measureText(sub)) / 2, 384f, text)
            }
            c.restore()
            label(c, (if (n == "left") "LEFT" else "RIGHT") + (if (looksBack(p, n)) " · LOOKING BACK" else ""), x0 + 18f, 40f, 26f)
        }
        c.drawRect(l + w - 1f, 0f, l + w + 1f, 720f, bar)
    }

    /** Each ground line as a band of its real thickness, so it narrows with distance as a painted line would. */
    private fun drawLines(c: Canvas, lines: List<Guide.Line>, toPixel: (Double, Double) -> FloatArray?, dx: Float) {
        for (ln in lines) {
            // the line's points, with long stretches cut into pieces of 100 mm at most (a straight line on the
            // ground is a curve in a wide view)
            val xs = ArrayList<Double>(); val zs = ArrayList<Double>()
            val n = ln.pts.size / 2
            for (k in 0 until n - 1) {
                val x0 = ln.pts[k * 2]; val z0 = ln.pts[k * 2 + 1]; val x1 = ln.pts[k * 2 + 2]; val z1 = ln.pts[k * 2 + 3]
                val parts = Math.max(1, Math.ceil(Math.hypot(x1 - x0, z1 - z0) / 100.0).toInt())
                for (s in 0 until parts) { xs.add(x0 + (x1 - x0) * s / parts); zs.add(z0 + (z1 - z0) * s / parts) }
            }
            xs.add(ln.pts[n * 2 - 2]); zs.add(ln.pts[n * 2 - 1])
            val m = xs.size
            val a = arrayOfNulls<FloatArray>(m); val b = arrayOfNulls<FloatArray>(m); val mid = arrayOfNulls<FloatArray>(m)
            for (k in 0 until m) {
                val i0 = Math.max(0, k - 1); val i1 = Math.min(m - 1, k + 1)
                var tx = xs[i1] - xs[i0]; var tz = zs[i1] - zs[i0]
                val len = Math.max(1e-6, Math.hypot(tx, tz)); tx /= len; tz /= len
                val h = ln.thick / 2
                a[k] = toPixel(xs[k] - tz * h, zs[k] + tx * h); b[k] = toPixel(xs[k] + tz * h, zs[k] - tx * h); mid[k] = toPixel(xs[k], zs[k])
            }
            fill.color = ln.color; fill.alpha = 217; thin.color = ln.color; thin.alpha = 217
            var k = 0
            while (k < m) {                     // runs of points that are all in view
                if (a[k] == null || b[k] == null || mid[k] == null) { k++; continue }
                var e = k
                while (e + 1 < m && a[e + 1] != null && b[e + 1] != null && mid[e + 1] != null) e++
                if (e > k) {
                    ribbon.rewind(); centre.rewind()
                    ribbon.moveTo(a[k]!![0] + dx, a[k]!![1]); centre.moveTo(mid[k]!![0] + dx, mid[k]!![1])
                    for (i in k + 1..e) { ribbon.lineTo(a[i]!![0] + dx, a[i]!![1]); centre.lineTo(mid[i]!![0] + dx, mid[i]!![1]) }
                    for (i in e downTo k) ribbon.lineTo(b[i]!![0] + dx, b[i]!![1])
                    ribbon.close()
                    c.drawPath(ribbon, fill)
                    c.drawPath(centre, thin)    // keeps far lines from thinning to nothing
                }
                k = e + 1
            }
        }
    }

    override fun onDraw(c: Canvas) {
        val p = pack
        val sr = signals.vSteering
        val sx = width / (if (mini && p != null) (1280f - p.left) else 1280f); val sy = height / 720f
        c.save(); c.scale(sx, sy)
        if (mini && p != null) c.translate(-p.left.toFloat(), 0f)
        var steer = "steering: no signal"
        if (p != null) {
            val curve = if (smooth.isNaN()) 0.0 else p.curve(smooth)
            if (!smooth.isNaN()) steer = "steering %+.0f: ".format(sr) + (if (Math.abs(curve) > 1e-5)
                (if (curve > 0) "right" else "left") + ", %.1f m circle".format(Math.abs(1e-3 / curve)) else "straight")
            if (!raw) {
                val two = both && !mode3d && !mini
                val sd = if (two) null else side
                // with the mirrors folded a side view looks back along the car's side (see sim/views.side_view_back)
                val back = sd != null && Engine.ready && Engine.renderer.folded && p.foldViews[sd] != null
                val sideLines = if (sd != null && !guidesOff) (if (back) p.foldSideLines[sd] else p.sideLines[sd]) else null
                val v = if (back) p.foldViews[sd] else p.views[sd ?: if (direction < 0) "rear" else "front"]
                val open = p.doors.filter { doorBits and it.bit != 0 }
                val boot = open.any { it.name == "boot" }
                // the side door whose camera the right part would be showing, when it is open
                val sideDoor = if (sd != null) open.firstOrNull { it.name == "front_$sd" } else null
                // with the boot open the reversing lines are left out: the rear camera has moved with the lid
                val noLines = boot && direction < 0
                val lines = if (noLines || guidesOff) emptyList() else Guide.lines(direction, curve, p)
                val park = signals.vPark; val parkCm = signals.vParkCm
                val parkLines = Guide.parking(park, p, cm = parkCm)
                if (!mini) {
                c.save(); c.clipRect(0f, 0f, p.left.toFloat(), 720f)
                drawLines(c, lines, p::topPixel, 0f)
                drawLines(c, parkLines, p::topPixel, 0f)
                if (sideLines != null && sideDoor == null) drawLines(c, sideLines, p::topPixel, 0f)
                if (two && !guidesOff) for (n in arrayOf("left", "right")) if (open.none { it.name == "front_$n" }) sideLinesOf(p, n)?.let { drawLines(c, it, p::topPixel, 0f) }
                if (seeThrough && p.carOutline.size >= 6) {
                    doorPath.rewind()
                    // The outline is the car's with its mirrors out (974 mm to each side at the mirrors, the body 840). With
                    // the mirrors folded it kept those two bumps round a picture of the car with its mirrors in: "I can see
                    // folded and unfolded image of the car in bird view together" (the owner, 19 Dec 2026). Folded, it is
                    // held to the folded mirrors' reach (the car's picture is 1725 mm across with them in).
                    val most = if (Engine.ready && Engine.renderer.folded) FOLDED_HALF_MM else Double.MAX_VALUE
                    for (k2 in 0 until p.carOutline.size / 2) {
                        val ox = p.carOutline[k2 * 2]; val oz = p.carOutline[k2 * 2 + 1].coerceIn(-most, most)
                        val q = p.topPixel(ox, oz) ?: continue
                        if (doorPath.isEmpty) doorPath.moveTo(q[0], q[1]) else doorPath.lineTo(q[0], q[1])
                    }
                    doorPath.close()
                    c.drawPath(doorPath, outline)
                }
                drawDoors(c, p, open)
                c.restore()
                }
                if (two) drawTwo(c, p, open)
                if (v != null && !mode3d && sideDoor == null && !two) {
                    c.save(); c.clipRect(p.left.toFloat(), 0f, 1280f, 720f)
                    drawLines(c, sideLines ?: lines, v::toPixel, p.left.toFloat())
                    // the sensors' arcs on the ground of the rear view (not with the boot open: that camera has moved)
                    if (sd == null && direction < 0 && !boot) drawLines(c, Guide.parking(park, p, 55.0, p.hiddenRear + 60, parkCm), v::toPixel, p.left.toFloat())
                    c.restore()
                }
                if (park != 0 || parkCm != null) drawGauge(c, p, park, parkCm)
                if (sideDoor != null && !mode3d) coverView(c, p, sideDoor.label, "camera off while the door is open")
                else if (sd != null && !mode3d && Engine.ready && Engine.renderer.folded && !back) coverView(c, p, "MIRRORS FOLDED", "this view looks along the car's side from the mirror")
                if (boot && direction < 0 && sd == null && !mode3d) warnBand(c, p, "BOOT OPEN", "the rear camera has moved with the boot lid: no guide lines")
                if (v != null && !mode3d && sd == null && !noLines && !two && !guidesOff) {
                    val end = direction * p.carLength / 2; val half = p.carWidth / 2 + p.margin
                    for ((d, s) in listOf(500.0 to "0.5 m", 1000.0 to "1 m", 2000.0 to "2 m", 3000.0 to "3 m")) {
                        val q = v.toPixel(end + direction * d, half + 120.0) ?: continue
                        label(c, s, q[0] + p.left + 6, q[1] + 6, 20f)
                    }
                }
                if (!mini) c.drawRect(p.left - 1f, 0f, p.left + 1f, 720f, bar)
                if (!two) label(c, if (sd == "left") (if (back) "LEFT SIDE · LOOKING BACK" else "LEFT SIDE") else if (sd == "right") (if (back) "RIGHT SIDE · LOOKING BACK" else "RIGHT SIDE") else if (mode3d) "3D" else if (direction < 0) "REAR" else "FRONT", p.left + 18f, 40f, 30f)
            }
        }
        if (showInfo && !mini) {
            val left = (if (raw) 0 else p?.left ?: 0) + 18f
            label(c, steer + signals.vKmh.let { if (it.isNaN()) "   speed: no GPS" else "   %.0f km/h".format(it) } + (if (signals.vFlags >= 0) "   " + (if (signals.vReverse) "REVERSE " else "") + (if (signals.handbrake) "HANDBRAKE " else "") + "flags %02x".format(signals.vFlags) else "") +
                    (if (signals.speed != Int.MIN_VALUE) "   speed ${signals.speed}" else "") + (signals.vPark.let { if (it != 0) "   sensors " + CarSignals.parkText(it) else "" }) + (signals.vParkCm?.let { "   %d / %d cm".format(it[0], it[1]) } ?: "") +
                    (when (signals.vIndicator) { 0 -> ""; 1 -> "   indicator right"; 2 -> "   indicator left"; 4 -> "   hazard lights"; else -> "   indicator ${signals.vIndicator}" }), left, 700f, 20f)
            label(c, status(), left, 674f, 17f)
            var y = 66f
            for (s in L.lines().takeLast(5)) { label(c, s.take(92), left, y, 12f); y += 16f }
        } else if (!mini) {
            val left = (if (raw) 0 else p?.left ?: 0) + 18f
            val m = mark()
            if (m.isNotEmpty()) chip(c, m, left, 56f, markColor)
            val k = signals.vKmh
            if (!k.isNaN()) chip(c, "%.0f km/h".format(k), left, 672f, null)
            // The front wheels point straight ahead: shown while the car stands or creeps (under 10 km/h), for leaving
            // it parked with straight wheels. Within 12 units of the centre: about ten degrees of the steering
            // wheel, half a degree of the road wheels.
            if (p != null && !sr.isNaN() && (k.isNaN() || k < 10f) && Math.abs(sr - p.steerCentre) <= 12.0) chip(c, "Wheels straight", left + (if (k.isNaN()) 0f else 118f), 672f, 0xFF3CDC5A.toInt())
        }
        c.restore()
    }
}
