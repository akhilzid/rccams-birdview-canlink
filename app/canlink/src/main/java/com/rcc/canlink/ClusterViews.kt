package com.rcc.canlink

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/**
 * The home screen's car-cluster pieces (redesign of 18 Dec 2026, from mock-ups: the owner
 * chose the car-cluster style). Everything is drawn in "design pixels" of a 1280 x 720 screen times `u`, the screen's
 * own width over 1280, so the layout is the mock-up's on the stereo.
 */
object Cluster {
    const val BRIGHT = Color.WHITE
    const val TEXT = 0xFFE8EEF4.toInt()
    const val DIM = 0xFF8FA3B5.toInt()
    const val FAINT = 0xFF6F8597.toInt()
    const val TRACK = 0xFF1B2833.toInt()
    const val GREEN = 0xFF3FD08A.toInt()
    const val BLUE = 0xFF7FD4FF.toInt()
    const val AMBER = 0xFFFFB13B.toInt()
    const val RED = 0xFFFF5A52.toInt()
    const val CARD = 0xFF121C26.toInt()
    const val CARD_EDGE = 0xFF1E2C38.toInt()
    /** kW drawn for one step of 248's first 12 bits, and taken back for one step of 243's 10 bits (rough, Car.kt). */
    const val KW_DRAWN = 0.033f
    const val KW_REGEN = 0.115f
    const val DRAWN_TOP_KW = 25f
    const val REGEN_TOP_KW = 12.5f
    const val KMH_PER_RPM = 0.108f
    const val MIRRORS_WARN_KMH = 15f
    const val BATTERY_WH = 24000f                      // the Long Range pack (the owner, 18 Dec 2026)

    fun kw(c: Car) = (c.drawnRaw ?: 0) * KW_DRAWN - (c.regenRaw ?: 0) * KW_REGEN
    fun kmh(c: Car): Float { val w = c.wheels; return if (w != null && w.size >= 4) (w[2] + w[3]) / 2f * KMH_PER_RPM else 0f }
    fun bold() = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)

    /** What is wrong now, most urgent first (shown as badges over the car). */
    /** `short`: for a narrow place, many open doors as a count (Alert.short). */
    fun warnings(c: Car, short: Boolean = false): List<String> {
        val out = ArrayList<String>()
        // a start just refused because the charging gun is in (for 8 s, as the cluster says it)
        if (c.gunIn == true && c.startRefusedAt != 0L && CarLamps.steadyMs() - c.startRefusedAt < 8000) out.add("Unplug the charger")
        val moving = kmh(c) >= 3f
        val doors = c.doors ?: 0
        if (doors != 0) out.add((if (short) Alert.short(doors) else Alert.names(doors)?.let { "$it open" }) ?: "Door open")
        if (moving && c.handbrake == true) out.add("Handbrake on")
        // driven off with the mirrors in (out of a tight place they are folded on purpose: only from 15 km/h)
        if (c.mirrorsFolded == true && kmh(c) >= MIRRORS_WARN_KMH) out.add("Mirrors folded")
        // the charging lid left open with the gun out (the bird view's camera sees it; by day only): from the car being made ready
        if (c.lidOpen == true && c.gunIn != true && (c.ready == true || moving)) out.add("Charging lid open")
        if (c.driverBelt == false && c.ready == true) out.add("Belt not fastened")
        if (c.passengerUnbelted == true && moving) out.add("Passenger belt")
        c.volts12?.let { if (it in 1f..11.8f) out.add("12 V low: %.1f V".format(it)) }
        c.batteryC?.let { if (it >= 50) out.add("Battery hot: $it °C") }
        return out
    }
}

/** The charge as a ring (270 degrees), the percent in the middle and the range under it. */
class EnergyGauge(ctx: Context, private val u: Float, private val compact: Boolean = false, private val bar: Boolean = false) : View(ctx) {
    var percent: Float? = null
    var rangeKm: Int? = null
    var estimated = false                              // the range is our estimate (the car's own has not come yet)
    /** While the car charges: the minutes left as the car tells them (null: charging, time not told), and that it charges; the gun in without charging. */
    var charging = false; var leftMin: Int? = null; var gunIn = false
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private fun chargeWord(): String? = when {
        charging -> leftMin?.let { "charging · %d:%02d left".format(it / 60, it % 60) } ?: "charging"
        gunIn -> "plugged in"
        else -> null
    }
    /** When the charge is expected to end, by the stereo's clock (the owner, 20 Dec 2026): null unless charging with the time left known. */
    private fun endWord(): String? = if (charging) leftMin?.let { "ends about " + endClock(System.currentTimeMillis(), it, java.util.TimeZone.getDefault(), android.text.format.DateFormat.is24HourFormat(context)) } else null
    companion object {
        /**
         * The clock time `leftMin` minutes from `nowMs`, to the nearest five minutes (the car tells the time left in
         * quarter hours), written as the stereo's clock setting has it: 24-hour, or 12-hour with AM / PM (the owner,
         * 20 Dec 2026: "the time need to obey the 12H / 24H clock setting in stereo").
         */
        fun endClock(nowMs: Long, leftMin: Int, zone: java.util.TimeZone, h24: Boolean): String {
            val five = 5 * 60_000L
            val at = (nowMs + leftMin * 60_000L + five / 2) / five * five
            return java.text.SimpleDateFormat(if (h24) "HH:mm" else "h:mm a", java.util.Locale.US).apply { timeZone = zone }.format(java.util.Date(at))
        }
    }

    /** As a level bar (the strip beside Android Auto): the percent large on the left, the range on the right, the bar under both. */
    private fun drawBar(cv: Canvas, w: Float, h: Float) {
        val pc = percent
        val tone = when { pc == null -> Cluster.DIM; pc < 10f -> Cluster.RED; pc < 20f -> Cluster.AMBER; else -> Cluster.GREEN }
        p.style = Paint.Style.FILL; p.typeface = Cluster.bold(); p.textAlign = Paint.Align.LEFT
        val big = if (pc == null) "–" else "%.0f".format(pc)
        p.textSize = 40f * u; p.color = Cluster.BRIGHT; cv.drawText(big, 0f, 38f * u, p)
        val bw = p.measureText(big)
        p.textSize = 19f * u; p.color = Cluster.DIM; cv.drawText("%", bw + 3f * u, 38f * u, p)
        rangeKm?.let { km ->
            p.textAlign = Paint.Align.RIGHT
            p.textSize = 24f * u; p.color = Cluster.TEXT; cv.drawText((if (estimated) "≈ " else "") + "$km km", w, 28f * u, p)
            if (chargeWord() == null) { p.textSize = 12f * u; p.color = Cluster.FAINT; p.typeface = Typeface.DEFAULT; cv.drawText("RANGE", w, 44f * u, p) }
        }
        // charging: in place of the word RANGE (also when no range is known)
        chargeWord()?.let { word ->
            p.textAlign = Paint.Align.RIGHT; p.textSize = 12f * u; p.color = if (charging) Cluster.GREEN else Cluster.FAINT; p.typeface = Typeface.DEFAULT
            // (in the bar there is one line: the time left and when it ends, without the word "charging")
            val line = endWord()?.let { e -> leftMin?.let { "%d:%02d left · %s".format(it / 60, it % 60, e.replace("ends about", "ends")) } } ?: word
            cv.drawText(line.uppercase(), w, 44f * u, p)
        }
        val top = 54f * u; val high = 9f * u
        p.color = Cluster.TRACK; cv.drawRoundRect(RectF(0f, top, w, top + high), high / 2, high / 2, p)
        if (pc != null) { p.color = tone; cv.drawRoundRect(RectF(0f, top, maxOf(high, w * (pc / 100f).coerceIn(0f, 1f)), top + high), high / 2, high / 2, p) }
    }

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (bar) { drawBar(cv, w, h); return }
        val r = minOf(w, h * 1.1f) * 0.36f; val cx = w / 2; val cy = r * 1.18f + 8f * u
        val sw = (if (compact) 14f else 18f) * u
        p.style = Paint.Style.STROKE; p.strokeWidth = sw; p.strokeCap = Paint.Cap.ROUND
        val box = RectF(cx - r, cy - r, cx + r, cy + r)
        p.color = Cluster.TRACK; cv.drawArc(box, 135f, 270f, false, p)
        val pc = percent
        if (pc != null) {
            p.color = when { pc < 10f -> Cluster.RED; pc < 20f -> Cluster.AMBER; else -> Cluster.GREEN }
            cv.drawArc(box, 135f, 270f * (pc / 100f).coerceIn(0.01f, 1f), false, p)
        }
        p.style = Paint.Style.FILL; p.typeface = Cluster.bold(); p.textAlign = Paint.Align.CENTER
        val big = if (pc == null) "–" else "%.0f".format(pc)
        p.textSize = (if (compact) 54f else 76f) * u; p.color = Cluster.BRIGHT
        val bw = p.measureText(big)
        p.textSize = (if (compact) 24f else 34f) * u; val pw = p.measureText("%")
        p.textSize = (if (compact) 54f else 76f) * u
        cv.drawText(big, cx - pw / 2, cy, p)
        p.textSize = (if (compact) 24f else 34f) * u; p.color = Cluster.DIM; p.textAlign = Paint.Align.LEFT
        cv.drawText("%", cx - pw / 2 + bw / 2, cy, p)
        p.textAlign = Paint.Align.CENTER
        rangeKm?.let { km ->
            p.textSize = (if (compact) 22f else 26f) * u; p.color = Cluster.TEXT
            cv.drawText((if (estimated) "≈ " else "") + "$km km", cx, cy + (if (compact) 34f else 40f) * u, p)
            if (!compact && chargeWord() == null) { p.textSize = 14f * u; p.color = Cluster.FAINT; p.typeface = Typeface.DEFAULT; cv.drawText("RANGE", cx, cy + 66f * u, p) }
        }
        // charging: in place of the word RANGE (in the compact ring under the range)
        chargeWord()?.let { word ->
            p.textSize = (if (compact) 13f else 15f) * u; p.color = if (charging) Cluster.GREEN else Cluster.DIM; p.typeface = Typeface.DEFAULT
            cv.drawText(word, cx, cy + (if (compact) 52f else 66f) * u, p)
            if (!compact) endWord()?.let { cv.drawText(it, cx, cy + 86f * u, p) }
        }
    }
}

/**
 * Power: drawn to the right (blue), taken back to the left (green), from a zero mark at a third of the way; the
 * accelerator pedal as a needle inside the arc (the owner, 18 Dec 2026: "keep the accelerator needle inside the gauge").
 * As a bar with a pedal marker in the narrow layouts.
 */
class PowerGauge(ctx: Context, private val u: Float, private val bar: Boolean = false) : View(ctx) {
    var kw = 0f
    var pedal: Int? = null                             // 0..200 (Car.pedal)
    var brake: Int? = null                             // brake pressure (Car.brakePressure, 244 bytes 4-5): 0 released, ~850 firm, 800 the most in the drives of 17 Dec 2026
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    /** Where on the gauge (0 the regen end, 1 the drive end) a power sits; zero at a third. */
    private fun at(k: Float) = if (k >= 0f) 1f / 3f + (2f / 3f) * (k / Cluster.DRAWN_TOP_KW).coerceIn(0f, 1f) else 1f / 3f - (1f / 3f) * (-k / Cluster.REGEN_TOP_KW).coerceIn(0f, 1f)
    private fun pedalAt() = pedal?.let { 1f / 3f + (2f / 3f) * (it / 200f).coerceIn(0f, 1f) }
    // the brake: the same kind of needle, from the zero mark towards the regen end (the owner, 19 Dec 2026), shown while pressed
    private fun brakeShare() = brake?.takeIf { it > BRAKE_SHOWN }?.let { (it / BRAKE_FULL).coerceIn(0f, 1f) }
    private fun brakeAt() = brakeShare()?.let { 1f / 3f - (1f / 3f) * it }
    companion object { const val BRAKE_FULL = 1000f; const val BRAKE_SHOWN = 20 }

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (bar) { drawBar(cv, w, h); return }
        val r = minOf(w * 0.31f, h * 0.72f); val cx = w / 2; val cy = r + 30f * u
        val box = RectF(cx - r, cy - r, cx + r, cy + r)
        p.style = Paint.Style.STROKE; p.strokeWidth = 14f * u; p.strokeCap = Paint.Cap.ROUND
        p.color = Cluster.TRACK; cv.drawArc(box, 180f, 180f, false, p)
        val z = at(0f); val v = at(kw)
        p.color = if (kw >= 0f) Cluster.BLUE else Cluster.GREEN
        if (Math.abs(v - z) > 0.002f) cv.drawArc(box, 180f + 180f * minOf(z, v), 180f * Math.abs(v - z), false, p)
        // the zero mark
        fun pt(f: Float, rr: Float): FloatArray { val a = Math.toRadians((180.0 + 180.0 * f)); return floatArrayOf(cx + rr * Math.cos(a).toFloat(), cy + rr * Math.sin(a).toFloat()) }
        p.strokeWidth = 3f * u; p.color = Cluster.BRIGHT; p.strokeCap = Paint.Cap.BUTT
        val z1 = pt(z, r - 10f * u); val z2 = pt(z, r + 12f * u); cv.drawLine(z1[0], z1[1], z2[0], z2[1], p)
        // the pedal needle, inside the arc
        pedalAt()?.let { f ->
            p.strokeWidth = 6f * u; p.color = Cluster.AMBER; p.strokeCap = Paint.Cap.ROUND
            val a = pt(f, r * 0.51f); val b = pt(f, r * 0.86f); cv.drawLine(a[0], a[1], b[0], b[1], p)
            p.style = Paint.Style.FILL; p.textSize = 13f * u; p.typeface = Typeface.DEFAULT; p.textAlign = Paint.Align.LEFT
            // (kept below the view's top edge: near the top of the arc it was cut off)
            val t = pt(f, r + 24f * u); cv.drawText("pedal %.0f%%".format((pedal ?: 0) / 2f), t[0] + 4f * u, maxOf(t[1], 14f * u), p)
        }
        brakeAt()?.let { f ->
            p.style = Paint.Style.STROKE; p.strokeWidth = 6f * u; p.color = Cluster.RED; p.strokeCap = Paint.Cap.ROUND
            val a = pt(f, r * 0.51f); val b = pt(f, r * 0.86f); cv.drawLine(a[0], a[1], b[0], b[1], p)
            p.style = Paint.Style.FILL; p.textSize = 13f * u; p.typeface = Typeface.DEFAULT; p.textAlign = Paint.Align.LEFT
            // left of the needle's tip, but kept on the view: where it would run off the edge it goes above the tip
            val label = "brake %.0f%%".format(100f * (brakeShare() ?: 0f)); val lw = p.measureText(label)
            val t = pt(f, r + 24f * u); var lx = t[0] - 4f * u - lw; var ly = t[1]
            if (lx < 2f * u) { lx = 2f * u; ly = minOf(ly, pt(f, r + 10f * u)[1] - 14f * u) }
            cv.drawText(label, lx, ly, p)
        }
        p.style = Paint.Style.FILL; p.typeface = Cluster.bold(); p.textAlign = Paint.Align.CENTER
        p.textSize = 34f * u; p.color = if (kw >= 0f) Cluster.BLUE else Cluster.GREEN
        val num = "%.1f".format(Math.abs(kw)); val nw = p.measureText(num)
        p.textSize = 18f * u; val uw = p.measureText(" kW")
        p.textSize = 34f * u; cv.drawText(num, cx - uw / 2, cy - 20f * u, p)
        p.textSize = 18f * u; p.color = Cluster.DIM; p.textAlign = Paint.Align.LEFT; cv.drawText(" kW", cx - uw / 2 + nw / 2, cy - 20f * u, p)
        p.textAlign = Paint.Align.CENTER; p.typeface = Typeface.DEFAULT; p.textSize = 13f * u; p.color = Cluster.FAINT
        cv.drawText(if (kw < 0f) "REGEN" else "POWER", cx, cy + 4f * u, p)
        p.textSize = 12f * u; p.color = Cluster.GREEN; cv.drawText("↺ regen", cx - r, cy + 22f * u, p)
        p.color = Cluster.BLUE; cv.drawText("drive", cx + r, cy + 22f * u, p)
    }

    private fun drawBar(cv: Canvas, w: Float, h: Float) {
        val y = 12f * u; val bh = 10f * u; val x0 = 0f; val x1 = w
        p.style = Paint.Style.FILL; p.color = Cluster.TRACK
        cv.drawRoundRect(RectF(x0, y, x1, y + bh), bh / 2, bh / 2, p)
        val z = x0 + (x1 - x0) * at(0f); val v = x0 + (x1 - x0) * at(kw)
        p.color = if (kw >= 0f) Cluster.BLUE else Cluster.GREEN
        cv.drawRoundRect(RectF(minOf(z, v), y, maxOf(z, v), y + bh), bh / 2, bh / 2, p)
        p.color = Cluster.BRIGHT; cv.drawRect(z - 1f * u, y - 4f * u, z + 1f * u, y + bh + 4f * u, p)
        pedalAt()?.let { f ->
            val px = x0 + (x1 - x0) * f; p.color = Cluster.AMBER
            val tri = android.graphics.Path(); tri.moveTo(px - 6f * u, y - 10f * u); tri.lineTo(px + 6f * u, y - 10f * u); tri.lineTo(px, y - 1f * u); tri.close(); cv.drawPath(tri, p)
        }
        brakeAt()?.let { f ->
            val px = x0 + (x1 - x0) * f; p.color = Cluster.RED
            val tri = android.graphics.Path(); tri.moveTo(px - 6f * u, y - 10f * u); tri.lineTo(px + 6f * u, y - 10f * u); tri.lineTo(px, y - 1f * u); tri.close(); cv.drawPath(tri, p)
        }
        p.textSize = 13f * u; p.typeface = Typeface.DEFAULT; p.textAlign = Paint.Align.LEFT; p.color = Cluster.GREEN
        cv.drawText("↺ regen", x0, y + bh + 20f * u, p)
        // the figures on a line of their own under the labels (they ran into "regen" on the narrow bars)
        p.textAlign = Paint.Align.CENTER; p.textSize = 14f * u; p.color = if (kw >= 0f) Cluster.BLUE else Cluster.GREEN
        val kwText = "%.1f kW".format(Math.abs(kw))
        // while braking the brake's figure takes the pedal's place (both do not fit the narrow bars)
        val brakeText = brakeShare()?.let { "   brake %.0f%%".format(100f * it) }
        val pedText = brakeText ?: pedal?.let { "   pedal %.0f%%".format(it / 2f) } ?: ""
        val tw = p.measureText(kwText + pedText); var tx = w / 2 - tw / 2
        p.textAlign = Paint.Align.LEFT; cv.drawText(kwText, tx, y + bh + 40f * u, p); tx += p.measureText(kwText)
        p.color = if (brakeText != null) Cluster.RED else Cluster.AMBER; cv.drawText(pedText, tx, y + bh + 40f * u, p)
        p.textSize = 13f * u
        p.textAlign = Paint.Align.RIGHT; p.color = Cluster.DIM; cv.drawText("drive", x1, y + bh + 20f * u, p)
    }
}

/**
 * The car from above with its open doors (CarPicture), each wheel's speed at its corner, the most urgent warning over
 * it, and (with `header`) the speed and gear above. A tap opens the bird view (set by the home screen).
 */
class CarClusterView(ctx: Context, private val u: Float, private val header: Boolean = true, private val chipScale: Float = 1f,
                     private val warning: Boolean = true,       // `warning` off: where the warning stands in words beside it
                     private val zoom: Float = 1f) : View(ctx) {       // over 1: the picture larger than its room (its own empty rim, kept for open doors, goes over the edge)
    var car: Car? = null
    private var flashFrom = 0L                       // when the indicators came on (CarLamps.steadyMs), 0 while off
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    override fun onDraw(cv: Canvas) {
        val c = car ?: return
        val w = width.toFloat(); val h = height.toFloat()
        var top = 0f
        if (header) {
            val kmh = Cluster.kmh(c)
            p.typeface = Cluster.bold(); p.textAlign = Paint.Align.LEFT
            val sp = "%.0f".format(kmh); val gear = c.selector?.toString() ?: ""
            p.textSize = 54f * u; val sw = p.measureText(sp)
            p.textSize = 20f * u; val uw = p.measureText(" km/h")
            p.textSize = 40f * u; val gw = p.measureText(gear)
            val total = sw + uw + 26f * u + gw
            var x = (w - total) / 2; val y = 56f * u
            p.textSize = 54f * u; p.color = Cluster.BRIGHT; cv.drawText(sp, x, y, p); x += sw
            p.textSize = 20f * u; p.color = Cluster.DIM; p.typeface = Typeface.DEFAULT; cv.drawText(" km/h", x, y, p); x += uw + 26f * u
            p.textSize = 40f * u; p.color = Cluster.BLUE; p.typeface = Cluster.bold(); cv.drawText(gear, x, y, p)
            top = 84f * u
        }
        val doors = c.doors ?: 0
        // the mirrors as the bird view last said (not known: drawn out, as the car is driven)
        val folded = c.mirrorsFolded == true && CarPicture.canFold(context)
        val bmp = CarPicture.of(context, doors, folded)
        // as tall as there is room for, but narrow enough to leave the wheel chips room on both sides
        val chipRoom = 74f * u * chipScale * 1.1f
        val aspect = if (bmp != null) bmp.width.toFloat() / bmp.height else 0.67f
        val ch = minOf((h - top - 16f * u) * zoom, (w - chipRoom) / aspect)
        val cw = ch * aspect
        val left = (w - cw) / 2
        top += (h - top - 16f * u - ch) / 2
        if (bmp != null) {
            val s = ch / bmp.height
            val lamps = CarLamps.of(c)
            // the indicators flash by this screen's clock, from the moment one comes on; the picture is drawn again at
            // each change of the flash (the home itself looks only four times a second)
            val now = CarLamps.steadyMs()
            if (!lamps.indicating) flashFrom = 0L else if (flashFrom == 0L) flashFrom = now
            val phase = if (flashFrom == 0L) 0L else (now - flashFrom) % CarLamps.FLASH_MS
            val flashOn = lamps.indicating && phase < CarLamps.FLASH_MS / 2
            if (lamps.indicating) postInvalidateDelayed(CarLamps.FLASH_MS / 2 - phase % (CarLamps.FLASH_MS / 2) + 1)
            CarLampsDraw.under(cv, lamps, left, top, s, if (header) 84f * u else 0f)
            CarPicture.glows(cv, doors, bmp.width, bmp.height, left, top, s)
            if (folded) CarPicture.mirrorGlows(cv, doors, bmp.width, left, top, s)
            cv.drawBitmap(bmp, null, RectF(left, top, left + cw, top + ch), bmpPaint)
            CarLampsDraw.over(cv, lamps, flashOn, doors, left, top, s, folded)
            // the charging gun, while it is in; its light breathes while the car charges
            if (c.gunIn == true) { CarPlugDraw.draw(cv, c.charging, left, top, s); if (c.charging) postInvalidateDelayed(120) }
            else if (c.lidOpen == true) CarPlugDraw.lid(cv, left, top, s)
        }
        // the wheels' speeds at the wheels (front at about a third of the picture, rear at about four fifths)
        c.wheels?.let { ws ->
            if (ws.size >= 4) {
                val chipW = 74f * u * chipScale; val chipH = (if (chipScale < 1f) 30f else 50f) * u * chipScale
                val xl = left - chipW * 0.55f; val xr = left + cw - chipW * 0.45f
                val yf = top + ch * 0.30f - chipH / 2; val yr = top + ch * 0.76f - chipH / 2
                val names = arrayOf("FL km/h", "FR", "RL", "RR")
                val pos = arrayOf(floatArrayOf(xl, yf), floatArrayOf(xr, yf), floatArrayOf(xl, yr), floatArrayOf(xr, yr))
                // (the rear left wheel's makes room for the charging gun: the car stands while that is in)
                for (k in 0..3) if (!(k == 2 && c.gunIn == true)) chip(cv, pos[k][0], pos[k][1], chipW, chipH, "%.0f".format(ws[k] * Cluster.KMH_PER_RPM), if (chipScale < 1f) null else names[k])
            }
        }
        // the most urgent warning, over the car
        if (warning) Cluster.warnings(c).firstOrNull()?.let { wtxt ->
            p.typeface = Cluster.bold(); p.textSize = 14f * u * maxOf(chipScale, 0.9f); p.textAlign = Paint.Align.CENTER
            val t = "⚠ $wtxt"; val tw = p.measureText(t) + 26f * u; val bh = 28f * u
            val by = if (header) top - 8f * u else 2f * u
            p.color = 0xFF3A1512.toInt(); p.style = Paint.Style.FILL
            val rr = RectF(w / 2 - tw / 2, by, w / 2 + tw / 2, by + bh); cv.drawRoundRect(rr, bh / 2, bh / 2, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = 1.5f * u; p.color = Cluster.RED; cv.drawRoundRect(rr, bh / 2, bh / 2, p)
            p.style = Paint.Style.FILL; p.color = 0xFFFFB3AD.toInt(); cv.drawText(t, w / 2, by + bh * 0.68f, p)
        }
    }

    private fun chip(cv: Canvas, x: Float, y: Float, w: Float, h: Float, v: String, label: String?) {
        val r = RectF(x, y, x + w, y + h)
        p.style = Paint.Style.FILL; p.color = 0xDD0D151C.toInt(); cv.drawRoundRect(r, 12f * u, 12f * u, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 1f * u; p.color = 0xFF23394A.toInt(); cv.drawRoundRect(r, 12f * u, 12f * u, p)
        p.style = Paint.Style.FILL; p.typeface = Cluster.bold(); p.textAlign = Paint.Align.CENTER; p.color = Cluster.TEXT
        p.textSize = (if (label == null) 15f else 20f) * u * maxOf(chipScale, 0.8f)
        cv.drawText(v, x + w / 2, if (label == null) y + h * 0.68f else y + h * 0.5f, p)
        if (label != null) { p.typeface = Typeface.DEFAULT; p.textSize = 11f * u; p.color = Cluster.FAINT; cv.drawText(label, x + w / 2, y + h * 0.82f, p) }
    }
}
