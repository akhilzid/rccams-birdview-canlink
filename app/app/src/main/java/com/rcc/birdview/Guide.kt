package com.rcc.birdview

/** Guide lines laid out on the ground in millimetres: the same as sim/views.py guide_lines. */
object Guide {
    const val RED = 0xFFEB3C3C.toInt()
    const val YELLOW = 0xFFFFD700.toInt()
    const val GREEN = 0xFF3CDC5A.toInt()
    const val ORANGE = 0xFFFF9628.toInt()

    /** pts: x, z, x, z ... in mm (x forward, z right). */
    class Line(val pts: DoubleArray, val color: Int, val thick: Double)

    private fun linspace(a: Double, b: Double, n: Int) = DoubleArray(n) { a + (b - a) * it / (n - 1) }

    /** Where a point of the car goes as the car travels `travel` mm (negative = backwards) along a bend. */
    fun pathPoints(startX: Double, startZ: Double, travel: Double, curve: Double, rearAxleX: Double, from: Int = 0): DoubleArray {
        val n = 60
        val out = DoubleArray((n - from) * 2)
        val dx = startX - rearAxleX
        for (k in from until n) {
            val s = travel * k / (n - 1)
            val psi: Double; val x: Double; val z: Double
            if (Math.abs(curve) < 1e-8) { psi = 0.0; x = rearAxleX + s; z = 0.0 }
            else { psi = curve * s; x = rearAxleX + Math.sin(psi) / curve; z = (1 - Math.cos(psi)) / curve }
            out[(k - from) * 2] = x + dx * Math.cos(psi) - startZ * Math.sin(psi)
            out[(k - from) * 2 + 1] = z + dx * Math.sin(psi) + startZ * Math.cos(psi)
        }
        return out
    }

    /**
     * The lines as flat bands of triangles on the ground, for the 3D view: per corner x, z, red, green, blue (0..1),
     * three corners a triangle. Wider than painted, or they thin to nothing seen from 8 m.
     */
    fun bands(lines: List<Line>, widen: Double = 1.7): FloatArray {
        val out = ArrayList<Float>(4096)
        for (ln in lines) {
            val xs = ArrayList<Double>(); val zs = ArrayList<Double>()
            val n = ln.pts.size / 2
            xs.add(ln.pts[0]); zs.add(ln.pts[1])
            for (k in 0 until n - 1) {
                val x0 = ln.pts[k * 2]; val z0 = ln.pts[k * 2 + 1]; val x1 = ln.pts[k * 2 + 2]; val z1 = ln.pts[k * 2 + 3]
                val parts = Math.max(1, Math.ceil(Math.hypot(x1 - x0, z1 - z0) / 100.0).toInt())
                for (s in 1..parts) { xs.add(x0 + (x1 - x0) * s / parts); zs.add(z0 + (z1 - z0) * s / parts) }
            }
            val m = xs.size
            val lx = DoubleArray(m); val lz = DoubleArray(m); val rx = DoubleArray(m); val rz = DoubleArray(m)
            for (k in 0 until m) {
                val i0 = Math.max(0, k - 1); val i1 = Math.min(m - 1, k + 1)
                var tx = xs[i1] - xs[i0]; var tz = zs[i1] - zs[i0]
                val len = Math.max(1e-6, Math.hypot(tx, tz)); tx /= len; tz /= len
                val h = ln.thick * widen / 2
                lx[k] = xs[k] - tz * h; lz[k] = zs[k] + tx * h; rx[k] = xs[k] + tz * h; rz[k] = zs[k] - tx * h
            }
            val r = ((ln.color shr 16) and 255) / 255f; val g = ((ln.color shr 8) and 255) / 255f; val b = (ln.color and 255) / 255f
            fun put(x: Double, z: Double) { out.add(x.toFloat()); out.add(z.toFloat()); out.add(r); out.add(g); out.add(b) }
            for (k in 0 until m - 1) {
                put(lx[k], lz[k]); put(rx[k], rz[k]); put(lx[k + 1], lz[k + 1])
                put(rx[k], rz[k]); put(rx[k + 1], rz[k + 1]); put(lx[k + 1], lz[k + 1])
            }
        }
        return out.toFloatArray()
    }

    /**
     * How far behind the bumper the arc of each sensor step is drawn, in mm (index = step), when only the steps are
     * known. From the car's own distances in cm (message 2C8) against its steps in the recordings of 17 Dec 2026 (the
     * middle of what each step was seen with): 6 at 100-120 cm, 5 about 87, 4 about 63-72, 3 about 41-53, 2 about 38,
     * 1 at 25. (A first table, judged by eye from the pictures on 16 Dec, put them half as far again.)
     */
    val PARK_MM = doubleArrayOf(0.0, 250.0, 380.0, 470.0, 680.0, 870.0, 1100.0)
    fun parkColor(step: Int) = when (step) { 1, 2 -> RED; 3 -> ORANGE; 4 -> YELLOW; else -> GREEN }
    /** The step a distance in cm falls in (the same bounds as the car's steps were seen with), 0 for "nothing". */
    fun parkStepOfCm(cm: Int) = when { cm <= 0 -> 0; cm < 32 -> 1; cm < 40 -> 2; cm < 58 -> 3; cm < 80 -> 4; cm < 97 -> 5; else -> 6 }

    /**
     * The parking sensors on the ground: for each sensor that has something in reach, a thick arc at its distance
     * behind the bumper, running along the bumper's half and round the corner. `park`: CarSignals.parkRear (steps);
     * `cm`: the outer two sensors' distances in cm (left, right) when the car's own figures are known, which then take
     * the place of the steps for those two. `from`: arcs nearer than this are left out (in the rear view the ground
     * close to the bumper is hidden by it).
     */
    fun parking(park: Int, p: Pack, thick: Double = 90.0, from: Double = 0.0, cm: IntArray? = null): List<Line> {
        if (park == 0 && cm == null) return emptyList()
        val out = ArrayList<Line>()
        val end = -p.carLength / 2
        val half = p.carWidth / 2
        val inner = CarSignals.parkStep(park, 1) != 0 || CarSignals.parkStep(park, 2) != 0
        for (place in 0..3) {
            val outerCm = if (cm != null && place == 0) cm[0] else if (cm != null && place == 3) cm[1] else -1
            val step = if (outerCm >= 0) parkStepOfCm(outerCm) else CarSignals.parkStep(park, place)
            if (step == 0) continue
            val s = if (place < 2) -1.0 else 1.0
            val d = if (outerCm > 0) outerCm * 10.0 else PARK_MM[step]
            if (d < from) continue
            val pts = ArrayList<Double>()
            if (place == 1 || place == 2) {
                for (z in linspace(60.0, half / 2 - 30, 6)) { pts.add(end - d); pts.add(s * z) }
            } else {
                for (z in linspace(if (inner) half / 2 + 30 else 60.0, half, 8)) { pts.add(end - d); pts.add(s * z) }
                for (k in 1..8) { val a = Math.toRadians(55.0 * k / 8); pts.add(end - d * Math.cos(a)); pts.add(s * (half + d * Math.sin(a))) }
            }
            out.add(Line(pts.toDoubleArray(), parkColor(step), thick))
        }
        return out
    }

    fun lines(direction: Int, curve: Double, p: Pack, reach: Double = 3000.0): List<Line> {
        val end = direction * p.carLength / 2
        val half = p.carWidth / 2 + p.margin
        val out = ArrayList<Line>()
        val first = if (direction < 0) p.hiddenRear else p.hiddenFront
        val marks = listOf(Triple(first, 500.0, RED), Triple(500.0, 1500.0, YELLOW), Triple(1500.0, reach, GREEN))
        for (side in intArrayOf(-1, 1)) {
            for ((a, b, col) in marks) {
                val xs = linspace(a, b, 12)
                val pts = DoubleArray(24)
                for (k in 0 until 12) { pts[k * 2] = end + direction * xs[k]; pts[k * 2 + 1] = side * half }
                out.add(Line(pts, col, 40.0))
            }
            for ((dist, col) in listOf(500.0 to RED, 1000.0 to YELLOW, 2000.0 to GREEN, 3000.0 to GREEN)) {
                if (dist > reach) continue
                val zs = linspace(half, half - 260, 6)
                val pts = DoubleArray(12)
                for (k in 0 until 6) { pts[k * 2] = end + direction * dist; pts[k * 2 + 1] = side * zs[k] }
                out.add(Line(pts, col, 40.0))
            }
        }
        if (Math.abs(curve) > 2e-6) {
            val far = DoubleArray(4)
            var n = 0
            for (side in intArrayOf(-1, 1)) {
                val path = pathPoints(end, side * half, direction * reach, curve, p.rearAxleX, 5)
                out.add(Line(path, ORANGE, 55.0))
                far[n++] = path[path.size - 2]; far[n++] = path[path.size - 1]
            }
            out.add(Line(far, ORANGE, 55.0))
            // The corners at the leading end are not all of the car. Going forwards on a bend the car's inner side
            // cuts inside the path of its front corner (most at the rear axle: at full lock by a metre and a half);
            // going backwards the front corner on the outside swings out beyond the car's side line (by up to a
            // metre). So that track is drawn as well, and the car's side as it will lie at the end, from that track
            // to the corner's: the orange lines then go round all the ground the car will pass over. (The owner,
            // 16 Dec 2026, with the wheel at +597: the lines passed round a post, the car's
            // side would have hit it.)
            val turn = if (curve > 0) 1.0 else -1.0                 // the side the bend goes to
            val sx: Double; val sz: Double; val cornerSide: Double
            if (direction > 0) { sx = p.rearAxleX; sz = turn * half; cornerSide = turn }           // inner side at the rear axle
            else { sx = p.carLength / 2; sz = -turn * half; cornerSide = -turn }                   // outer front corner
            val track = pathPoints(sx, sz, direction * reach, curve, p.rearAxleX)
            out.add(Line(track, ORANGE, 55.0))
            val corner = pathPoints(end, cornerSide * half, direction * reach, curve, p.rearAxleX)
            out.add(Line(doubleArrayOf(track[track.size - 2], track[track.size - 1], corner[corner.size - 2], corner[corner.size - 1]), ORANGE, 55.0))
        }
        return out
    }
}
