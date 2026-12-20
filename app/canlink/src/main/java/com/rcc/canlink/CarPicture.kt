package com.rcc.canlink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import org.json.JSONObject

/**
 * The car from above, with whichever doors and boot are open: the picture the door alert and the home screen show
 * in place of words (the owner's wish, 17 Dec 2026).
 *
 * The pictures are in assets/car: one with everything shut and one for each part open alone, drawn from the same 3D
 * model as the bird view's car (sim/canlink_car.py; the model is "Tata Tiago" by BHP3D, CC-BY-4.0, see credit.txt
 * there). Seen from above the parts do not overlap, so a combination is put together from regions: left or right of
 * the middle, ahead of or behind the rear doors' hinge, and behind the boot lid's hinge.
 *
 * With the mirrors folded (the owner, 20 Dec 2026: the folded mirrors on the home's car too) the pictures a mirror
 * is in are taken from a second set: everything shut, and each front door open with its mirror folded on it.
 */
object CarPicture {
    private var shut: Bitmap? = null
    private var shutFolded: Bitmap? = null
    private val parts = HashMap<Int, Bitmap>()
    private val partsFolded = HashMap<Int, Bitmap>()        // the front doors only: the mirrors ride on them
    private val made = HashMap<Int, Bitmap>()
    private var middleCol = 0; private var rearDoorRow = 0; private var bootRow = 0
    @Volatile var problem: String? = null; private set

    // door bits as in Car.doors: 0x80 front left, 0x40 front right, 0x20 rear left, 0x10 rear right, 0x08 boot
    private val NAMES = mapOf(0x80 to "front_left", 0x40 to "front_right", 0x20 to "rear_left", 0x10 to "rear_right", 0x08 to "boot")

    @Synchronized private fun load(ctx: Context): Boolean {
        if (shut != null) return true
        if (problem != null) return false
        return try {
            val a = ctx.assets
            val j = JSONObject(a.open("car/car.json").bufferedReader().readText())
            middleCol = Math.round(j.getDouble("middle_col")).toInt(); rearDoorRow = Math.round(j.getDouble("rear_door_row")).toInt(); bootRow = Math.round(j.getDouble("boot_row")).toInt()
            for ((bit, name) in NAMES) parts[bit] = a.open("car/$name.png").use { BitmapFactory.decodeStream(it) }
            // the folded set is missing in a package put together by hand: then the mirrors are simply shown out
            try {
                for (bit in intArrayOf(0x80, 0x40)) partsFolded[bit] = a.open("car/${NAMES[bit]}_folded.png").use { BitmapFactory.decodeStream(it) }
                shutFolded = a.open("car/shut_folded.png").use { BitmapFactory.decodeStream(it) }
            } catch (e: Throwable) { partsFolded.clear(); shutFolded = null; L.i("the car's pictures with folded mirrors could not be read (${e.javaClass.simpleName}): the mirrors are shown out") }
            shut = a.open("car/shut.png").use { BitmapFactory.decodeStream(it) }
            true
        } catch (e: Throwable) { problem = "the car's pictures could not be read: ${e.javaClass.simpleName} ${e.message}"; L.i(problem!!); false }
    }

    /** The region of the picture that belongs to one part (points of the picture). */
    fun region(bit: Int, w: Int, h: Int): Rect = when (bit) {
        0x80 -> Rect(0, 0, middleCol, rearDoorRow); 0x40 -> Rect(middleCol, 0, w, rearDoorRow)
        0x20 -> Rect(0, rearDoorRow, middleCol, bootRow); 0x10 -> Rect(middleCol, rearDoorRow, w, bootRow)
        else -> Rect(0, bootRow, w, h)
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    /**
     * A soft warm light under each open part, so that it is seen at a glance: round, strongest where the door or the
     * lid swings to, fading out. Drawn before the car's picture. `left`, `top`, `s`: where the picture is drawn and how
     * much it is scaled.
     */
    @Synchronized fun glows(cv: Canvas, doors: Int, w: Int, h: Int, left: Float, top: Float, s: Float, color: Int = 0xFFFF9A1F.toInt()) {
        for (bit in intArrayOf(0x80, 0x40, 0x20, 0x10, 0x08)) if (doors and bit != 0) {
            val r = region(bit, w, h)
            // the middle of the light: out at the side for a door (a little behind its hinge), behind the car for the boot
            val cx: Float; val cy: Float; val rad: Float
            when (bit) {
                0x80 -> { cx = middleCol - w * 0.36f; cy = rearDoorRow - h * 0.10f; rad = w * 0.36f }
                0x40 -> { cx = middleCol + w * 0.36f; cy = rearDoorRow - h * 0.10f; rad = w * 0.36f }
                0x20 -> { cx = middleCol - w * 0.36f; cy = rearDoorRow + h * 0.10f; rad = w * 0.36f }
                0x10 -> { cx = middleCol + w * 0.36f; cy = rearDoorRow + h * 0.10f; rad = w * 0.36f }
                else -> { cx = w / 2f; cy = r.top + (h - r.top) * 0.55f; rad = w * 0.40f }
            }
            val x = left + cx * s; val y = top + cy * s; val rr = rad * s
            glowPaint.shader = android.graphics.RadialGradient(x, y, rr, intArrayOf((color and 0x00FFFFFF) or 0xB0000000.toInt(), (color and 0x00FFFFFF) or 0x50000000, color and 0x00FFFFFF), floatArrayOf(0f, 0.55f, 1f), android.graphics.Shader.TileMode.CLAMP)
            cv.drawCircle(x, y, rr, glowPaint)
        }
    }

    /**
     * The same warm light under each folded mirror (the owner, 20 Dec 2026: "need amber like background under mirror too
     * to notice it while folded"), a smaller one, centred a little outside the folded mirror (the picture's 467 x 696
     * points: the folded mirror's foot at 102 from the middle, 300 from the top). A mirror on an open front door is left
     * to that door's own light.
     */
    @Synchronized fun mirrorGlows(cv: Canvas, doors: Int, w: Int, left: Float, top: Float, s: Float, color: Int = 0xFFFF9A1F.toInt()) {
        val k = w / 467f
        for ((bit, side) in arrayOf(0x80 to -1, 0x40 to 1)) {
            if (doors and bit != 0) continue
            val x = left + (w / 2f + side * 128f * k) * s; val y = top + 304f * k * s; val rr = 78f * k * s
            glowPaint.shader = android.graphics.RadialGradient(x, y, rr, intArrayOf((color and 0x00FFFFFF) or 0xC0000000.toInt(), (color and 0x00FFFFFF) or 0x58000000, color and 0x00FFFFFF), floatArrayOf(0f, 0.5f, 1f), android.graphics.Shader.TileMode.CLAMP)
            cv.drawCircle(x, y, rr, glowPaint)
        }
    }

    /** Whether the mirrors can be shown folded (the second set of pictures is there). */
    @Synchronized fun canFold(ctx: Context) = load(ctx) && shutFolded != null

    /**
     * The car with these doors open (bits as in Car.doors) and the mirrors folded or out, or null if the pictures
     * are not to be had.
     */
    @Synchronized fun of(ctx: Context, doors: Int, folded: Boolean = false): Bitmap? {
        if (!load(ctx)) return null
        val f = folded && shutFolded != null
        val open = doors and 0xF8
        val base = (if (f) shutFolded else shut) ?: return null
        if (open == 0) return base
        val key = open or (if (f) 1 else 0)
        made[key]?.let { return it }
        val out = base.copy(Bitmap.Config.ARGB_8888, true)
        val cv = Canvas(out)
        val clear = Paint().apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC) }
        for ((bit, _) in NAMES) if (open and bit != 0) {
            val r = region(bit, out.width, out.height)
            cv.drawBitmap((if (f) partsFolded[bit] else null) ?: parts[bit] ?: continue, r, r, clear)
        }
        made[key] = out
        return out
    }
}

/** Shows the car with its open doors; an open part has a warm glow under it so that it is seen at a glance. */
class CarDoorsView(ctx: Context) : View(ctx) {
    var doors = 0
        set(v) { if (field != v) { field = v; invalidate() } }
    var folded = false
        set(v) { if (field != v) { field = v; invalidate() } }
    /** Room kept round the car (a share of the view) so that an open door's glow is not cut off at the edge. */
    var inset = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    override fun onDraw(cv: Canvas) {
        val bmp = CarPicture.of(context, doors, folded) ?: return
        val s = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height) * (1f - inset)
        val w = bmp.width * s; val h = bmp.height * s
        val left = (width - w) / 2; val top = (height - h) / 2
        CarPicture.glows(cv, doors, bmp.width, bmp.height, left, top, s)
        if (folded) CarPicture.mirrorGlows(cv, doors, bmp.width, left, top, s)
        cv.drawBitmap(bmp, null, RectF(left, top, left + w, top + h), paint)
    }
}
