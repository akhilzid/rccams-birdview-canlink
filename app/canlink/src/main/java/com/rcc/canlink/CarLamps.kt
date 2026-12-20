package com.rcc.canlink

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader

/**
 * Which of the car's lamps are on, for the car's picture on the home screen (the owner, 19 Dec 2026: indicators,
 * daytime lamps, headlamps, reversing lamps and parking lamps on the car's image).
 *
 * The indicators: the adapter's own message says "left / right / hazard" steadily; the car's own bits (2D2) follow
 * each flash, on for 0.3 to 0.5 s of every 0.62 s (measured on the drive of 17 Dec 2026), so a side counts as
 * indicating for a while after its bit was last seen to come on. The flashing itself is drawn by the screen's own clock.
 */
data class CarLamps(val left: Boolean = false, val right: Boolean = false, val park: Boolean = false, val head: Boolean = false,
                    val drl: Boolean = false, val brake: Boolean = false, val reverse: Boolean = false, val high: Boolean = false) {
    val indicating get() = left || right

    companion object {
        const val HOLD_MS = 800L             // a side's bit came on within this: still indicating (the flash's dark half is 0.15-0.3 s)
        const val FLASH_MS = 640L            // one flash, light and dark
        /** For trying the drawing: PRETEND `--es lamps left,head,brake` (or `off`); null: as the car says. */
        @Volatile var pretended: CarLamps? = null

        fun steadyMs() = System.nanoTime() / 1_000_000

        fun of(c: Car, nowMs: Long = steadyMs()): CarLamps {
            pretended?.let { return it }
            val own = c.ownIndicators ?: 0; val raw = c.indicators ?: 0; val flags = c.ownFlags ?: 0
            return CarLamps(
                left = own and 6 != 0 || raw and 0x80 != 0 || (c.leftLitAt != 0L && nowMs - c.leftLitAt < HOLD_MS),
                right = own and 5 != 0 || raw and 0x10 != 0 || (c.rightLitAt != 0L && nowMs - c.rightLitAt < HOLD_MS),
                park = c.lights == true || flags and 2 != 0,
                head = c.headlamps == true,
                high = c.highBeam,
                drl = c.drlOn == true,
                brake = c.brake == true,
                reverse = c.reverseEngaged == true || flags and 4 != 0)
        }

        fun parse(words: String): CarLamps? {
            val w = words.split(',').map { it.trim() }
            if ("off" in w || words.isBlank()) return null
            return CarLamps("left" in w || "hazard" in w, "right" in w || "hazard" in w, "park" in w || "head" in w, "head" in w, "drl" in w, "brake" in w, "reverse" in w, "high" in w)
        }
    }
}

/** The lamps drawn onto the car's picture (apart from CarLamps, which has no Android in it and is tried on a computer). */
object CarLampsDraw {
    // Where the lamps are in the car's picture (assets/car, 467 x 696, the front at the top), left side; the right
    // side is the same mirrored about the middle (233.5).
    private const val MID = 233.5f
    private const val HEAD_X = 82f; private const val HEAD_Y = 148f           // the headlamp, from the middle and from the top
    private const val DRL_X = 60f; private const val DRL_Y = 127f             // the daytime lamp, low in the bumper
    private const val FRONT_IND_X = 85f; private const val FRONT_IND_Y = 162f
    private const val MIRROR_X = 112f; private const val MIRROR_Y = 287f      // the repeater in the mirror
    private const val FOLDED_X = 102f; private const val FOLDED_Y = 300f      // the same with the mirror folded: swung 46 degrees back about its foot
    private const val TAIL_X = 92f; private const val TAIL_Y = 548f
    private const val REAR_IND_X = 89f; private const val REAR_IND_Y = 534f
    private const val REVERSE_X = 70f; private const val REVERSE_Y = 572f
    private const val STOP_Y = 521f                                          // the high stop lamp, on the middle
    private const val AMBER = 0xFFAA18; private const val RED = 0xFF2418; private const val WHITE = 0xF4F8FF; private const val WARM = 0xFFF1D0

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** A lamp's light: strongest in the middle, gone at `r`. */
    private fun spot(cv: Canvas, x: Float, y: Float, r: Float, rgb: Int, strength: Float) {
        val a = (255 * strength).toInt().coerceIn(0, 255)
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(x, y, r, intArrayOf((a shl 24) or rgb, ((a * 0.42f).toInt() shl 24) or rgb, rgb), floatArrayOf(0f, 0.38f, 1f), Shader.TileMode.CLAMP)
        cv.drawCircle(x, y, r, paint)
        paint.shader = null
        paint.color = (a shl 24) or 0xFFFFFF; cv.drawCircle(x, y, r * 0.16f, paint)     // the lamp itself, white-hot
    }

    /**
     * What lies under the car: the headlamps' beams on the ground ahead. Drawn before the car's picture.
     * `left`, `top`, `s`: where the picture is drawn and how much it is scaled; `minY`: the beams end here at the
     * latest (the view's own edge, or its heading), fading out before it and not cut off.
     */
    @Synchronized fun under(cv: Canvas, l: CarLamps, left: Float, top: Float, s: Float, minY: Float = -1e6f) {
        if (!l.head && !l.high) return
        // the high beam (also a flash with the lamps off): a longer, stronger and cooler beam
        val reach = if (l.high) 175f else 118f; val tint = if (l.high) WHITE else WARM; val strong = if (l.high) 0xC8 else 0x8C
        for (side in intArrayOf(-1, 1)) {
            val x = left + (MID + side * HEAD_X) * s; val y = top + HEAD_Y * s
            val far = maxOf(y - reach * s, minY)
            if (far >= y - 6f * s) continue
            val k = (y - far) / (reach * s)                 // the share of the whole beam there is room for
            val path = Path().apply {
                moveTo(x - 12f * s, y); lineTo(x + (side * 14f - 28f) * s * k - 12f * s, far); lineTo(x + (side * 14f + 28f) * s * k + 12f * s, far); lineTo(x + 12f * s, y); close()
            }
            paint.style = Paint.Style.FILL
            paint.shader = LinearGradient(x, y, x, far, intArrayOf((strong shl 24) or tint, 0x30000000 or tint, tint), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            cv.drawPath(path, paint)
            paint.shader = null
        }
    }

    /**
     * The lamps themselves, over the car's picture. `flashOn`: the light half of the indicators' flash; `doors`:
     * the open doors (Car.doors): an open front door has taken its mirror, and the repeater in it, along; `folded`:
     * the mirrors are folded, and their repeaters with them.
     */
    @Synchronized fun over(cv: Canvas, l: CarLamps, flashOn: Boolean, doors: Int, left: Float, top: Float, s: Float, folded: Boolean = false) {
        fun at(dx: Float, y: Float, side: Int, r: Float, rgb: Int, strength: Float) = spot(cv, left + (MID + side * dx) * s, top + y * s, r * s, rgb, strength)
        for (side in intArrayOf(-1, 1)) {
            if (l.drl) at(DRL_X, DRL_Y, side, 17f, WHITE, 0.95f)
            if (l.high) at(HEAD_X, HEAD_Y, side, 32f, WHITE, 1f) else if (l.head) at(HEAD_X, HEAD_Y, side, 26f, WARM, 1f) else if (l.park) at(HEAD_X, HEAD_Y, side, 15f, WARM, 0.8f)
            if (l.brake) at(TAIL_X, TAIL_Y, side, 34f, RED, 1f) else if (l.park) at(TAIL_X, TAIL_Y, side, 19f, RED, 0.8f)
            if (l.reverse) at(REVERSE_X, REVERSE_Y, side, 22f, WHITE, 0.95f)
            val indicating = if (side < 0) l.left else l.right
            if (indicating && flashOn) {
                at(FRONT_IND_X, FRONT_IND_Y, side, 30f, AMBER, 1f)
                at(REAR_IND_X, REAR_IND_Y, side, 30f, AMBER, 1f)
                if (doors and (if (side < 0) 0x80 else 0x40) == 0) { if (folded) at(FOLDED_X, FOLDED_Y, side, 20f, AMBER, 1f) else at(MIRROR_X, MIRROR_Y, side, 20f, AMBER, 1f) }
            }
        }
        if (l.brake) {          // the high stop lamp: a short red bar across the middle
            val y = top + STOP_Y * s
            paint.style = Paint.Style.STROKE; paint.strokeCap = Paint.Cap.ROUND
            paint.strokeWidth = 9f * s; paint.color = 0x60000000 or RED; cv.drawLine(left + (MID - 30f) * s, y, left + (MID + 30f) * s, y, paint)
            paint.strokeWidth = 4f * s; paint.color = 0xFF000000.toInt() or RED; cv.drawLine(left + (MID - 28f) * s, y, left + (MID + 28f) * s, y, paint)
            paint.style = Paint.Style.FILL
        }
    }
}

/**
 * The charging gun in the car's socket, drawn beside the car's picture while the car says it is in (the owner, 20 Dec
 * 2026: "the charging gun plugged in status in the car image in dashboard, may be with a gun image too"): the gun from
 * above with a length of its cable; while the car charges, in green with a light at the socket that breathes.
 */
object CarPlugDraw {
    // The socket in the car's picture (assets/car, 467 x 696): its lid as the 3D model has it (the owner: "the 3D
    // design we have, that have the lid in correct spot"), on the left side above the rear wheel, 1370 mm behind the
    // car's middle (the rear axle is at 1304), 830 mm up.
    private const val PORT_X = 132f; private const val PORT_Y = 519f
    private const val AWAY = 170f                       // the gun points away to the left and a little to the rear (degrees, clockwise from "right")
    private const val GREEN = 0x3FD08A
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cable = Path(); private val bolt = Path()

    /** The lid standing open with no gun in: the flap from above, swung out forwards, with a warm light under it as an open door has. */
    @Synchronized fun lid(cv: Canvas, left: Float, top: Float, s: Float) {
        val px = left + PORT_X * s; val py = top + PORT_Y * s
        val r = 34f * s
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(px - 10f * s, py, r, intArrayOf(0xB0FF9A1F.toInt(), 0x50FF9A1F, 0x00FF9A1F), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        cv.drawCircle(px - 10f * s, py, r, paint); paint.shader = null
        cv.save(); cv.translate(px, py); cv.rotate(-125f); cv.scale(s, s)        // hinged at its front edge: it points out to the left and forwards
        paint.color = 0xFF2E86C9.toInt(); cv.drawRoundRect(-2f, -4.5f, 26f, 4.5f, 4.5f, 4.5f, paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.4f; paint.color = 0xFFEAF4FF.toInt(); cv.drawRoundRect(-2f, -4.5f, 26f, 4.5f, 4.5f, 4.5f, paint)
        paint.style = Paint.Style.FILL
        cv.restore()
    }

    @Synchronized fun draw(cv: Canvas, charging: Boolean, left: Float, top: Float, s: Float, nowMs: Long = CarLamps.steadyMs()) {
        val px = left + PORT_X * s; val py = top + PORT_Y * s
        if (charging) {
            // the light at the socket: once every two seconds from half to full
            val k = 0.75f + 0.25f * Math.sin(nowMs % 2000L / 2000.0 * 2 * Math.PI).toFloat()
            val r = 30f * s
            paint.style = Paint.Style.FILL
            paint.shader = RadialGradient(px, py, r, intArrayOf(((200 * k).toInt() shl 24) or GREEN, ((80 * k).toInt() shl 24) or GREEN, GREEN), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            cv.drawCircle(px, py, r, paint); paint.shader = null
        }
        cv.save(); cv.translate(px, py); cv.rotate(AWAY); cv.scale(s, s)
        // the cable: from the gun's back away in a bow, fading out
        cable.rewind(); cable.moveTo(50f, 0f); cable.cubicTo(84f, 0f, 104f, -22f, 104f, -58f); cable.cubicTo(104f, -84f, 96f, -100f, 84f, -116f)
        paint.style = Paint.Style.STROKE; paint.strokeCap = Paint.Cap.ROUND; paint.strokeWidth = 8f
        val tint = if (charging) GREEN else 0x8794A2
        paint.shader = LinearGradient(50f, 0f, 90f, -116f, intArrayOf(0xFF000000.toInt() or tint, 0xC0000000.toInt() or tint, tint), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
        cv.drawPath(cable, paint); paint.shader = null
        // the gun: its nose in the socket, the body behind it
        paint.style = Paint.Style.FILL
        paint.color = 0xFF39424C.toInt(); cv.drawRoundRect(-5f, -7f, 18f, 7f, 4f, 4f, paint)
        paint.color = 0xFFC9D2DC.toInt(); cv.drawRoundRect(14f, -12f, 54f, 12f, 8f, 8f, paint)
        paint.color = 0xFF8D99A6.toInt(); cv.drawRoundRect(14f, -12f, 22f, 12f, 4f, 4f, paint)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.6f; paint.color = 0xFF1B232B.toInt(); cv.drawRoundRect(14f, -12f, 54f, 12f, 8f, 8f, paint)
        // a bolt on the body: green while charging
        bolt.rewind(); bolt.moveTo(41f, -8f); bolt.lineTo(31f, 1.5f); bolt.lineTo(37f, 1.5f); bolt.lineTo(33f, 8f); bolt.lineTo(44f, -2f); bolt.lineTo(38f, -2f); bolt.close()
        paint.style = Paint.Style.FILL; paint.color = if (charging) 0xFF18A862.toInt() else 0xFF6C7783.toInt(); cv.drawPath(bolt, paint)
        cv.restore()
    }
}
