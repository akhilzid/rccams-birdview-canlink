package com.rcc.canlink

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/**
 * The climate control as a row of pictures: temperature, fan with its seven steps, where the air goes, A/C,
 * recirculation or fresh air, AUTO, and the two demisters. Everything is drawn here (no picture files).
 * What is switched on is bright, what is off is dim, so the row keeps its shape from one change to the next.
 */
class ClimateView(ctx: Context, private val share: Float = 0.62f, var plain: Boolean = false,
                  private val card: Boolean = false) : View(ctx) {       // `card`: in two rows, for the dashboard's climate card
    /** How dark the bar behind the row is, 0..1 (the pop-ups are see-through: the owner, 18 Dec 2026). */
    var barAlpha = 0.9f
    var climate: Car.Climate? = null
        set(v) {
            val old = field
            // what changed from the last one shown is marked (the redesign's mock-up, 18 Dec 2026: "fan 4" in green)
            if (old != null && v != null) changed = buildSet {
                if (old.tempRaw != v.tempRaw || old.on != v.on) add(0); if (old.fan != v.fan) add(1); if (old.airTo != v.airTo) add(2)
                if (old.ac != v.ac) add(3); if (old.recirculation != v.recirculation) add(4); if (old.auto != v.auto) add(5)
                if (old.frontDemist != v.frontDemist || old.rearDemist != v.rearDemist) add(6)
            }
            field = v; requestLayout(); invalidate()
        }
    /** Which items (0 temperature .. 6 demisters) changed with the last climate set, and are marked. */
    var changed: Set<Int> = emptySet()
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD91F6F4A.toInt() }

    // One unit of the drawing. The row is about 775 units long and takes 0.62 of the screen's width whatever the
    // screen's density setting is (the stereo's is 1.5, which would have made it nearly the whole width).
    private val dp = resources.displayMetrics.widthPixels * share / 775f
    private val bright = 0xFFFFFFFF.toInt()
    private val lit = 0xFF7FD4FF.toInt()
    private val dim = 0xFF566676.toInt()
    private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6182430.toInt() }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }

    /** A soft dark shadow under the icons and figures, so that they read over any picture without the bar. */
    fun setShadow() { for (p in listOf(line, fill, text)) p.setShadowLayer(4f * dp, 0f, 1.5f * dp, 0xE6000000.toInt()) }

    private val h = 96f * dp
    private val pad = 22f * dp
    private val gap = 26f * dp
    private val icon = 56f * dp

    private fun widths(c: Car.Climate?): FloatArray {
        text.textSize = 38f * dp
        val temp = text.measureText("88.8°")          // always the widest, so the row does not jump between "LO" and "25.5°"
        text.textSize = 20f * dp
        val auto = text.measureText("AUTO")
        //                temp  fan + bars            air   A/C   car (+ room for the arrow)  AUTO  both demisters
        return floatArrayOf(temp, icon * 0.8f + 70f * dp, icon, icon * 0.8f, icon * 1.45f, auto, icon * 2 + gap * 0.6f)
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        if (card) { setMeasuredDimension(MeasureSpec.getSize(wSpec), (CARD_ROW * 2 * dp).toInt()); return }
        val w = widths(climate)
        val total = pad * 2 + w.sum() + gap * (w.size - 1)
        setMeasuredDimension(total.toInt(), h.toInt())
    }

    private fun tempText(c: Car.Climate) = when (c.tempRaw) { 0 -> "--"; 0xFE -> "LO"; 0xFF -> "HI"; else -> "%.1f°".format(c.tempRaw / 2f) }

    /**
     * The same pictures in two rows, as wide as the view: the temperature large, the fan with its steps and AUTO in
     * the first; where the air goes, A/C, recirculation and the two demisters in the second.
     */
    private fun drawCard(cv: Canvas, c: Car.Climate) {
        val w = width.toFloat(); val on = c.on
        val cy1 = CARD_ROW * 0.5f * dp; val cy2 = CARD_ROW * 1.5f * dp
        text.textSize = 50f * dp; text.color = if (on) bright else dim
        val t = if (on) tempText(c) else "OFF"
        cv.drawText(t, 0f, cy1 + 17f * dp, text)
        val tw = text.measureText("88.8°")
        var x = tw + gap * 0.9f
        fan(cv, x + icon * 0.4f, cy1, icon * 0.4f, if (on && c.fan > 0) bright else dim)
        var bx = x + icon * 0.8f + 10f * dp
        for (k in 1..7) {
            fill.color = if (on && k <= c.fan) lit else dim
            val bh = (10f + 4.5f * k) * dp
            cv.drawRoundRect(RectF(bx, cy1 + 22f * dp - bh, bx + 6f * dp, cy1 + 22f * dp), 2f * dp, 2f * dp, fill)
            bx += 8.6f * dp
        }
        text.textSize = 20f * dp; text.color = if (on && c.auto) lit else dim
        cv.drawText("AUTO", w - text.measureText("AUTO"), cy1 + 7f * dp, text)
        // the second row: five pictures spread over the width
        val widths = floatArrayOf(icon, icon * 0.8f, icon * 1.45f, icon, icon)
        val space = (w - widths.sum()) / (widths.size - 1)
        x = 0f
        val face = c.airTo == 6 || c.airTo == 5
        val feet = c.airTo == 5 || c.airTo == 3 || c.airTo == 0x0C
        val screen = c.airTo == 0x0C || c.airTo == 0x0B
        person(cv, x, cy2 - icon / 2, icon, if (on) bright else dim, on && face, on && feet, on && screen); x += widths[0] + space
        snow(cv, x + icon * 0.4f, cy2, icon * 0.36f, if (on && c.ac) lit else dim); x += widths[1] + space
        car(cv, x + icon * 0.2f, cy2 - icon * 0.42f, icon * 1.25f, icon * 0.84f, if (on) bright else dim, c.recirculation, if (on) lit else dim); x += widths[2] + space
        demist(cv, x, cy2 - icon / 2, icon, true, if (on && c.frontDemist) lit else dim); x += widths[3] + space
        demist(cv, x, cy2 - icon / 2, icon, false, if (on && c.rearDemist) lit else dim)
    }

    override fun onDraw(cv: Canvas) {
        val c = climate ?: return
        if (card) { drawCard(cv, c); return }
        if (!plain) { back.color = (((barAlpha.coerceIn(0f, 1f) * 255).toInt()) shl 24) or 0x080D12; cv.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), 18f * dp, 18f * dp, back) }      // (on the home screen it stands on the page itself)
        val w = widths(c)
        val cy = height / 2f
        // the mark under what changed
        var mx = pad
        for (k in w.indices) {
            if (k in changed) cv.drawRoundRect(RectF(mx - gap * 0.4f, cy - h * 0.4f, mx + w[k] + gap * 0.4f, cy + h * 0.4f), 14f * dp, 14f * dp, mark)
            mx += w[k] + gap
        }
        var x = pad
        val on = c.on

        // temperature
        text.textSize = 38f * dp; text.color = if (on) bright else dim
        val t = if (on) tempText(c) else "OFF"
        cv.drawText(t, x + (w[0] - text.measureText(t)) / 2, cy + 13f * dp, text)
        x += w[0] + gap

        // fan and its steps
        fan(cv, x + icon * 0.4f, cy, icon * 0.4f, if (on && c.fan > 0) bright else dim)
        var bx = x + icon * 0.8f + 10f * dp
        for (k in 1..7) {
            fill.color = if (on && k <= c.fan) lit else dim
            val bh = (10f + 4.5f * k) * dp
            cv.drawRoundRect(RectF(bx, cy + 22f * dp - bh, bx + 6f * dp, cy + 22f * dp), 2f * dp, 2f * dp, fill)
            bx += 8.6f * dp
        }
        x += w[1] + gap

        // where the air goes: a seated figure, with arrows to the face, to the feet, and up to the windscreen
        val face = c.airTo == 6 || c.airTo == 5
        val feet = c.airTo == 5 || c.airTo == 3 || c.airTo == 0x0C
        val screen = c.airTo == 0x0C || c.airTo == 0x0B
        person(cv, x, cy - icon / 2, icon, if (on) bright else dim, on && face, on && feet, on && screen)
        x += w[2] + gap

        // A/C
        snow(cv, x + icon * 0.4f, cy, icon * 0.36f, if (on && c.ac) lit else dim)
        x += w[3] + gap

        // recirculation (the arrow turns round inside the car) or fresh air (it comes in from outside)
        car(cv, x + icon * 0.2f, cy - icon * 0.42f, icon * 1.25f, icon * 0.84f, if (on) bright else dim, c.recirculation, if (on) lit else dim)
        x += w[4] + gap

        // AUTO
        text.textSize = 20f * dp; text.color = if (on && c.auto) lit else dim
        cv.drawText("AUTO", x, cy + 7f * dp, text)
        x += w[5] + gap

        demist(cv, x, cy - icon / 2, icon, true, if (on && c.frontDemist) lit else dim)
        demist(cv, x + icon + gap * 0.6f, cy - icon / 2, icon, false, if (on && c.rearDemist) lit else dim)
    }

    private fun stroke(color: Int, width: Float) = line.apply { this.color = color; strokeWidth = width * dp }
    companion object { const val CARD_ROW = 84f }        // a row of the card, in the drawing's units

    private fun fan(cv: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        fill.color = color
        for (k in 0 until 4) {
            cv.save(); cv.rotate(90f * k + 15f, cx, cy)
            val p = Path()
            p.moveTo(cx, cy)
            p.quadTo(cx + r * 0.95f, cy - r * 0.15f, cx + r * 0.62f, cy - r * 0.98f)
            p.quadTo(cx + r * 0.12f, cy - r * 0.62f, cx, cy)
            cv.drawPath(p, fill)
            cv.restore()
        }
        fill.color = 0xFF182430.toInt(); cv.drawCircle(cx, cy, r * 0.2f, fill)
        cv.drawCircle(cx, cy, r * 0.2f, stroke(color, 2.5f))
    }

    private fun arrow(cv: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, color: Int, width: Float = 4f) {
        val p = stroke(color, width)
        cv.drawLine(x0, y0, x1, y1, p)
        val a = Math.atan2((y1 - y0).toDouble(), (x1 - x0).toDouble()); val s = 9f * dp
        for (d in doubleArrayOf(2.6, -2.6))
            cv.drawLine(x1, y1, x1 + (s * Math.cos(a + d)).toFloat(), y1 + (s * Math.sin(a + d)).toFloat(), p)
    }

    private fun person(cv: Canvas, x: Float, y: Float, s: Float, color: Int, face: Boolean, feet: Boolean, screen: Boolean) {
        val p = stroke(color, 4.5f)
        fill.color = color
        cv.drawCircle(x + s * 0.70f, y + s * 0.20f, s * 0.11f, fill)                       // head
        val body = Path()
        body.moveTo(x + s * 0.72f, y + s * 0.38f); body.lineTo(x + s * 0.78f, y + s * 0.68f) // back
        body.lineTo(x + s * 0.48f, y + s * 0.70f); body.lineTo(x + s * 0.44f, y + s * 0.96f) // thigh, shin
        cv.drawPath(body, p)
        if (face) arrow(cv, x + s * 0.02f, y + s * 0.20f, x + s * 0.46f, y + s * 0.20f, lit)
        if (feet) arrow(cv, x + s * 0.02f, y + s * 0.62f, x + s * 0.30f, y + s * 0.90f, lit)
        if (screen) {                                                                        // a curved pane above, air rising to it
            val pane = Path(); pane.moveTo(x - s * 0.04f, y + s * 0.02f); pane.quadTo(x + s * 0.20f, y - s * 0.12f, x + s * 0.44f, y + s * 0.02f)
            cv.drawPath(pane, stroke(lit, 4f))
            arrow(cv, x + s * 0.20f, y + s * 0.46f, x + s * 0.20f, y + s * 0.10f, lit)
        }
    }

    private fun snow(cv: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        val p = stroke(color, 3.5f)
        for (k in 0 until 3) {
            cv.save(); cv.rotate(60f * k, cx, cy)
            cv.drawLine(cx, cy - r, cx, cy + r, p)
            for (e in floatArrayOf(-1f, 1f)) {
                cv.drawLine(cx, cy + e * r * 0.62f, cx - r * 0.26f, cy + e * r * 0.90f, p)
                cv.drawLine(cx, cy + e * r * 0.62f, cx + r * 0.26f, cy + e * r * 0.90f, p)
            }
            cv.restore()
        }
    }

    private fun car(cv: Canvas, x: Float, y: Float, w: Float, hh: Float, color: Int, recirculation: Boolean, accent: Int) {
        val p = stroke(color, 3.5f)
        val body = Path()
        body.moveTo(x + w * 0.04f, y + hh * 0.80f); body.lineTo(x + w * 0.04f, y + hh * 0.56f)
        body.quadTo(x + w * 0.08f, y + hh * 0.46f, x + w * 0.24f, y + hh * 0.42f)
        body.lineTo(x + w * 0.36f, y + hh * 0.12f); body.lineTo(x + w * 0.72f, y + hh * 0.12f)
        body.lineTo(x + w * 0.88f, y + hh * 0.44f); body.quadTo(x + w * 0.98f, y + hh * 0.48f, x + w * 0.98f, y + hh * 0.80f)
        body.close()
        cv.drawPath(body, p)
        fill.color = 0xFF182430.toInt()
        for (wx in floatArrayOf(0.26f, 0.76f)) { cv.drawCircle(x + w * wx, y + hh * 0.82f, hh * 0.13f, fill); cv.drawCircle(x + w * wx, y + hh * 0.82f, hh * 0.13f, p) }
        if (recirculation) {
            // an arrow going round inside the cabin
            val r = hh * 0.17f; val cx = x + w * 0.54f; val cyy = y + hh * 0.46f
            val arc = Path(); arc.addArc(RectF(cx - r * 1.6f, cyy - r, cx + r * 1.6f, cyy + r), 150f, 290f)
            cv.drawPath(arc, stroke(accent, 3.5f))
            arrow(cv, cx - r * 1.2f, cyy + r * 0.86f, cx - r * 1.5f, cyy + r * 0.40f, accent, 3.5f)
        } else {
            // an arrow coming in from outside, at the front of the car
            arrow(cv, x - w * 0.16f, y + hh * 0.30f, x + w * 0.50f, y + hh * 0.30f, accent, 3.5f)
        }
    }

    /** A pane with air rising over it: the windscreen's is curved, the rear window's is square. */
    private fun demist(cv: Canvas, x: Float, y: Float, s: Float, front: Boolean, color: Int) {
        val p = stroke(color, 3.5f)
        val pane = Path()
        if (front) {
            pane.moveTo(x + s * 0.06f, y + s * 0.36f); pane.quadTo(x + s * 0.5f, y + s * 0.06f, x + s * 0.94f, y + s * 0.36f)
            pane.lineTo(x + s * 0.80f, y + s * 0.86f); pane.quadTo(x + s * 0.5f, y + s * 0.70f, x + s * 0.20f, y + s * 0.86f); pane.close()
        } else pane.addRoundRect(RectF(x + s * 0.08f, y + s * 0.22f, x + s * 0.92f, y + s * 0.82f), 6f * dp, 6f * dp, Path.Direction.CW)
        cv.drawPath(pane, p)
        for (k in 0 until 3) {
            val wx = x + s * (0.30f + 0.20f * k)
            val wave = Path(); wave.moveTo(wx, y + s * 0.98f)
            wave.cubicTo(wx - s * 0.10f, y + s * 0.80f, wx + s * 0.10f, y + s * 0.66f, wx, y + s * 0.48f)
            cv.drawPath(wave, p)
            cv.drawLine(wx, y + s * 0.48f, wx - s * 0.07f, y + s * 0.58f, p); cv.drawLine(wx, y + s * 0.48f, wx + s * 0.08f, y + s * 0.56f, p)
        }
    }
}
