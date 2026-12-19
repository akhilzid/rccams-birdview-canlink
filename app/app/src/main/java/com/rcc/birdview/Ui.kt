package com.rcc.birdview

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.TextView

/**
 * The few shapes and sizes the screens share. Everything is laid out for a screen 1280 wide (the stereo's) and
 * scaled from there, in screen points: the stereo is looked at from an arm's length, so nothing is small.
 */
object Ui {
    const val TEAL = 0xFF2EC4B6.toInt()
    const val AMBER = 0xFFFFD166.toInt()
    const val RED = 0xFFE5383B.toInt()
    const val PANEL = 0xFF12161C.toInt()
    const val ROW = 0xFF1D2530.toInt()
    const val DIM = 0xFF93A0AE.toInt()
    const val TEXT = 0xFFEEF1F4.toInt()

    /** Screen points for a length meant on a 1280-wide screen. */
    fun px(c: Context, v: Float): Int = Math.round(v * c.resources.displayMetrics.widthPixels / 1280f)
    fun px(c: Context, v: Int): Int = px(c, v.toFloat())

    fun text(c: Context, s: String, size: Float, color: Int = TEXT, bold: Boolean = false): TextView = TextView(c).apply {
        text = s; setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_PX, px(c, size).toFloat())
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    /** A button with words on it. */
    fun key(c: Context, s: String, size: Float = 20f): TextView = text(c, s, size).apply {
        gravity = Gravity.CENTER
        background = Rounded(ROW, px(c, 14).toFloat())
        setPadding(px(c, 14), 0, px(c, 14), 0)
    }

    fun select(v: TextView, on: Boolean) { (v.background as? Rounded)?.let { it.stroke = if (on) TEAL else 0; v.invalidate() } }
}

/** A filled box with round corners, and an outline when `stroke` is set. */
class Rounded(var fill: Int, private val radius: Float) : android.graphics.drawable.Drawable() {
    var stroke = 0
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    override fun draw(c: Canvas) {
        r.set(bounds); r.inset(1.5f, 1.5f)
        p.style = Paint.Style.FILL; p.color = fill
        c.drawRoundRect(r, radius, radius, p)
        if (stroke != 0) { p.style = Paint.Style.STROKE; p.strokeWidth = 3f; p.color = stroke; c.drawRoundRect(r, radius, radius, p) }
    }
    override fun setAlpha(a: Int) {}
    override fun setColorFilter(f: android.graphics.ColorFilter?) {}
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/**
 * A large button with a drawn sign and, under it, a word. The signs are drawn here and not taken from a font:
 * which signs the stereo's fonts hold is not known.
 */
class IconButton(ctx: Context, private val icon: Int, private val caption: String = "") : View(ctx) {
    companion object {
        const val THREE_D = 0; const val GRID = 1; const val STAR = 2; const val PLAY = 3; const val GEAR = 4
        const val PAUSE = 5; const val BACK = 6; const val FORTH = 7
    }
    var on = false; set(v) { if (field != v) { field = v; invalidate() } }
    var solid = false                 // a filled, coloured button (the player's play and pause)
    var plain = false                 // a plain dark box (inside the player's bar)
    var bare = false                  // no box at all: only the sign
    var sign = icon; set(v) { if (field != v) { field = v; invalidate() } }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val k = Math.min(w, h) / 96f
        val col = if (solid) 0xFF06201D.toInt() else if (on) Ui.AMBER else Color.WHITE
        r.set(1.5f, 1.5f, w - 1.5f, h - 1.5f)
        p.style = Paint.Style.FILL
        p.color = if (solid) Ui.TEAL else if (plain) Ui.ROW else 0xB810141A.toInt()
        if (!bare) c.drawRoundRect(r, (if (plain || solid) 14f else 24f) * k, (if (plain || solid) 14f else 24f) * k, p)
        if (!plain && !solid && !bare) {
            p.style = Paint.Style.STROKE; p.strokeWidth = 2.5f * k; p.color = if (on) Ui.AMBER else 0x47FFFFFF
            c.drawRoundRect(r, 24f * k, 24f * k, p)
        }
        val cx = w / 2; val cy = if (caption.isEmpty()) h / 2 else h / 2 - 9f * k
        val s = (if (caption.isEmpty()) 17f else 15f) * k        // half the sign's size
        p.style = Paint.Style.FILL; p.color = col
        when (sign) {
            THREE_D -> { p.typeface = Typeface.DEFAULT_BOLD; p.textSize = 34f * k; p.textAlign = Paint.Align.CENTER; c.drawText("3D", cx, cy + 12f * k, p) }
            GRID -> for (i in 0..1) for (j in 0..1) {
                r.set(cx - s + i * (s + 2f * k), cy - s + j * (s + 2f * k), cx - s + i * (s + 2f * k) + s - 2f * k, cy - s + j * (s + 2f * k) + s - 2f * k)
                c.drawRoundRect(r, 3f * k, 3f * k, p)
            }
            STAR -> {
                path.rewind()
                for (i in 0 until 10) {
                    val a = -Math.PI / 2 + i * Math.PI / 5; val rad = if (i % 2 == 0) s * 1.25f else s * 0.52f
                    val x = cx + (rad * Math.cos(a)).toFloat(); val y = cy + (rad * Math.sin(a)).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close(); c.drawPath(path, p)
            }
            PLAY -> { path.rewind(); path.moveTo(cx - s * 0.75f, cy - s); path.lineTo(cx + s, cy); path.lineTo(cx - s * 0.75f, cy + s); path.close(); c.drawPath(path, p) }
            PAUSE -> { c.drawRect(cx - s * 0.8f, cy - s, cx - s * 0.2f, cy + s, p); c.drawRect(cx + s * 0.2f, cy - s, cx + s * 0.8f, cy + s, p) }
            BACK, FORTH -> {
                val d = if (sign == BACK) -1f else 1f
                for (o in floatArrayOf(-0.55f, 0.45f)) {
                    path.rewind(); val x0 = cx + (o * s) * d
                    path.moveTo(x0 - s * 0.45f * d, cy - s * 0.8f); path.lineTo(x0 + s * 0.55f * d, cy); path.lineTo(x0 - s * 0.45f * d, cy + s * 0.8f); path.close()
                    c.drawPath(path, p)
                }
            }
            GEAR -> {
                c.save(); c.translate(cx, cy)
                for (i in 0 until 8) { c.save(); c.rotate(i * 45f); c.drawRect(-s * 0.2f, -s * 1.22f, s * 0.2f, -s * 0.7f, p); c.restore() }
                p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.42f
                c.drawCircle(0f, 0f, s * 0.62f, p)
                c.restore()
            }
        }
        if (caption.isNotEmpty()) {
            p.style = Paint.Style.FILL; p.typeface = Typeface.DEFAULT; p.textSize = 15f * k; p.textAlign = Paint.Align.CENTER; p.color = col
            c.drawText(caption, cx, h - 14f * k, p)
        }
    }
}

/** A tick box drawn as a square. */
class Check(ctx: Context) : View(ctx) {
    var on = false; set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    private val path = Path()
    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val s = Math.min(w, h)
        r.set(2f, 2f, s - 2f, s - 2f)
        p.style = if (on) Paint.Style.FILL else Paint.Style.STROKE; p.strokeWidth = s * 0.08f; p.color = if (on) Ui.TEAL else Ui.DIM
        c.drawRoundRect(r, s * 0.2f, s * 0.2f, p)
        if (on) {
            p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.12f; p.color = 0xFF06201D.toInt(); p.strokeCap = Paint.Cap.ROUND
            path.rewind(); path.moveTo(s * 0.24f, s * 0.52f); path.lineTo(s * 0.43f, s * 0.70f); path.lineTo(s * 0.77f, s * 0.31f)
            c.drawPath(path, p)
        }
    }
}

/**
 * A question laid over the screen: a heading, a sentence or two, perhaps a box to tick, and two large buttons.
 * (The system's own question boxes have buttons too small for a screen in a car.)
 */
object Ask {
    fun show(root: android.widget.FrameLayout, title: String, message: String, tick: String?, yes: String, danger: Boolean = false, onYes: (Boolean) -> Unit) {
        val c = root.context
        fun px(v: Int) = Ui.px(c, v)
        val dim = android.widget.FrameLayout(c).apply { setBackgroundColor(0x9E000000.toInt()); isClickable = true }
        val card = android.widget.LinearLayout(c).apply { orientation = android.widget.LinearLayout.VERTICAL; background = Rounded(0xFF161B22.toInt(), px(22).toFloat()); setPadding(px(34), px(28), px(34), px(26)) }
        card.addView(Ui.text(c, title, 30f, bold = true))
        card.addView(Ui.text(c, message, 22f, 0xFFCFD6DE.toInt()).apply { setPadding(0, px(12), 0, 0); setLineSpacing(px(6).toFloat(), 1f) })
        val row = android.widget.LinearLayout(c).apply { orientation = android.widget.LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, px(26), 0, 0) }
        val box = Check(c)
        if (tick != null) {
            val t = android.widget.LinearLayout(c).apply { orientation = android.widget.LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            t.addView(box, android.widget.LinearLayout.LayoutParams(px(30), px(30)))
            t.addView(Ui.text(c, tick, 19f, Ui.DIM).apply { setPadding(px(12), 0, 0, 0) })
            t.setOnClickListener { box.on = !box.on }
            row.addView(t, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, px(60)))
        }
        row.addView(View(c), android.widget.LinearLayout.LayoutParams(0, 1, 1f))
        val no = Ui.text(c, "Cancel", 22f, 0xFFCFD6DE.toInt()).apply { gravity = Gravity.CENTER; setPadding(px(22), 0, px(22), 0) }
        val ok = Ui.text(c, yes, 24f, if (danger) Color.WHITE else 0xFF06201D.toInt(), bold = true).apply { gravity = Gravity.CENTER; background = Rounded(if (danger) Ui.RED else Ui.TEAL, px(14).toFloat()); setPadding(px(40), 0, px(40), 0) }
        row.addView(no, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, px(60)))
        row.addView(ok, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, px(60)).apply { leftMargin = px(10) })
        card.addView(row)
        dim.addView(card, android.widget.FrameLayout.LayoutParams(px(660), android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        root.addView(dim, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
        no.setOnClickListener { root.removeView(dim) }
        ok.setOnClickListener { root.removeView(dim); onYes(box.on) }
    }
}
