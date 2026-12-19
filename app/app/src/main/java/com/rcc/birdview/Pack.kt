package com.rcc.birdview

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The lookup tables written by the simulator (sim/export_app.py). The app has no camera model of its own.
 * A folder "pack" in the app's own files folder on the shared storage is used in place of the built-in one,
 * so a new calibration needs no new build.
 */
class Pack(ctx: Context, setDir: File? = null) {       // `setDir`: a data set's folder (PackStore); null: the data built into the package
    class ViewInfo(o: JSONObject) {
        val width = o.getInt("width")
        val height = o.getInt("height")
        val pos = vec(o, "pos"); val r = vec(o, "r"); val f = vec(o, "f"); val u = vec(o, "u")
        val halfAcross = o.getDouble("half_across")
        val tanUpDown = o.getDouble("tan_updown")
        lateinit var map: ByteBuffer

        /** Ground point (x forward, z right, mm) -> point in this view, or null when out of view. */
        fun toPixel(x: Double, z: Double): FloatArray? {
            val wx = x - pos[0]; val wy = -pos[1]; val wz = z - pos[2]
            val a = wx * r[0] + wy * r[1] + wz * r[2]
            val b = wx * f[0] + wy * f[1] + wz * f[2]
            val c = wx * u[0] + wy * u[1] + wz * u[2]
            val th = Math.atan2(a, b)
            val y = c / Math.max(Math.hypot(a, b), 1e-6)
            val i = th / halfAcross
            val j = -y / tanUpDown
            if (Math.abs(th) >= halfAcross || Math.abs(j) >= 1.0) return null
            return floatArrayOf(((i + 1) * width / 2).toFloat(), ((j + 1) * height / 2).toFloat())
        }
    }

    /** A piece of the car's model. part: the moving part it belongs to (0 = the body); lamp: 1 left, 2 right indicator. */
    class Draw(val first: Int, val count: Int, val base: FloatArray, val rough: Float, val kind: Int, val tex: String, val part: Int = 0, val lamp: Int = 0)
    /**
     * A moving part of the car's model (sim/carparts.py): it turns about the line through `pivot` along `axis` by
     * `angle` degrees when fully open or folded (the front wheels: per degree of steering to the right), riding on
     * the part `parent` (-1: on the body).
     */
    class Part(val name: String, val pivot: FloatArray, val axis: FloatArray, val angle: Float, val parent: Int)
    val carParts = ArrayList<Part>()
    /** The lamps' halos, six numbers each: lamp, x, y, z, the part it rides on, half width in mm. */
    var carGlows = FloatArray(0); var blinkS = 0.72f
    /** The model's wheels: their radius in mm (they roll by the way the car goes). */
    var wheelRadius = 310f
    /**
     * The lamps by number (Draw.lamp): 1 left and 2 right indicator, 3 headlamps, 4 tail lamps, 5 reversing lamps.
     * Three numbers each: the colour a lamp shines in; and how brightly its piece of the model shines when on.
     */
    var lampColours = floatArrayOf(0f, 0f, 0f, 1f, 0.5f, 0.02f, 1f, 0.5f, 0.02f); var lampLevels = floatArrayOf(0f, 1f, 1f)
    /** The car's picture for the bird view with the mirrors folded, or null. */
    var foldBirdCar: ByteBuffer? = null

    // the 3D view's tables, when the pack has them
    var has3d = false; private set
    var bowlV: ByteBuffer? = null; var bowlI: ByteBuffer? = null; var bowlPoints = 0; var bowlCounts = IntArray(4)
    var carV: ByteBuffer? = null; var carI: ByteBuffer? = null; var carIndices = 0
    val carDraws = ArrayList<Draw>()
    var paint = FloatArray(3); var trim = FloatArray(3); var paintSky = 0.2f
    var bodyHalf = 0f; var mirrorY = 0f; var mirrorX = FloatArray(2)
    var fov3d = 50f; var target3d = DoubleArray(3); var shadowHalf = FloatArray(2); var shadowReach = FloatArray(2)
    // the small ground picture for measuring the car's movement, and the car's outline for drawing it see-through
    var sheetN = 0; var sheetGridMm = 30f; var sheetMap: ByteBuffer? = null; var sheetW: ByteBuffer? = null; var sheetUsable: ByteBuffer? = null
    var carOutline = DoubleArray(0)
    var gainSamples: ByteBuffer? = null; var gainPer = 0; var gainPairs = Array(4) { IntArray(2) }
    // With the mirrors folded the two mirror cameras look elsewhere (sim/fit_fold.py (not included)): the tables that differ, written
    // beside the others as "fold_..." (export_app.py --fold), and the pairs of points the fold is told by
    // (sim/fold_detect.py (not included): four numbers a pair, places in the four-camera picture; the left camera's pairs first).
    // All null when the tables have none.
    /** The unseen box round the car (PaintMask.unseenBox) for the bird view's tables, and with the mirrors folded. */
    var bodyBox: IntArray? = null; var foldBodyBox: IntArray? = null
    var foldBirdMap: ByteBuffer? = null; var foldBirdW: ByteBuffer? = null; var foldGainSamples: ByteBuffer? = null
    var foldSheetMap: ByteBuffer? = null; var foldSheetW: ByteBuffer? = null; var foldSheetUsable: ByteBuffer? = null
    var foldBowlV: ByteBuffer? = null; var foldBowlI: ByteBuffer? = null; var foldBowlCounts = IntArray(4)
    var foldPairs: FloatArray? = null; var foldPairsPerSide = 0
    // folded, the side views look back along the car's side (the cameras do): their tables, and their own lines
    val foldViews = HashMap<String, ViewInfo>(); val foldSideLines = HashMap<String, List<Guide.Line>>()
    val hasFold get() = foldBirdMap != null && foldSheetMap != null && foldPairs != null
    private val ctx0 = ctx.applicationContext
    private val ownDir: File?

    /** A picture file of the pack (the car model's textures). */
    fun picture(name: String): android.graphics.Bitmap? = try {
        val d = ownDir
        if (d != null) android.graphics.BitmapFactory.decodeFile(File(d, name).path) else ctx0.assets.open("pack/$name").use { android.graphics.BitmapFactory.decodeStream(it) }
    } catch (e: Exception) { L.e("picture $name", e); null }

    val source: String
    val info: JSONObject
    val screenW: Int; val screenH: Int; val left: Int
    val birdW: Int; val birdH: Int; val mmPerPx: Double; val ext: DoubleArray
    val birdMap: ByteBuffer; val birdW8: ByteBuffer; val birdCar: ByteBuffer
    val birdTyre: ByteBuffer?; val tyreOn: Double
    val views = HashMap<String, ViewInfo>()
    val sideLines = HashMap<String, List<Guide.Line>>()      // the side views' own fixed lines

    /** A door or the boot: the bit the car reports it with, the camera it carries (-1: none), and how it is drawn. */
    class Door(val name: String, val bit: Int, val camera: Int, val color: Int, val label: String, val poly: DoubleArray, val labelAt: DoubleArray, val panel: FloatArray)
    val doors = ArrayList<Door>()
    val carLength: Double; val carWidth: Double; val wheelbase: Double; val margin: Double; val rearAxleX: Double
    val hiddenRear: Double; val hiddenFront: Double
    var steerCentre: Double; val steerHalfRange: Double; val fullLockWheelAngle: Double
    val steerCentreBuiltIn: Double
    // the bend per unit of the steering number to each side, measured on the car (sim/steering.py); 0 in older tables
    val bendLeft: Double; val bendRight: Double; val endLeft: Double; val endRight: Double

    init {
        val dir = setDir ?: File("")
        val own = setDir != null
        if (!own && ctx.assets.list("pack").isNullOrEmpty()) throw java.io.FileNotFoundException(NO_DATA)
        source = if (own) "data set ${dir.name}" else "built in"
        ownDir = if (own) dir else null
        fun bytes(name: String): ByteBuffer {
            val data = if (own) File(dir, name).readBytes() else ctx.assets.open("pack/$name").use { it.readBytes() }
            val b = ByteBuffer.allocateDirect(data.size).order(ByteOrder.nativeOrder())
            b.put(data); b.position(0)
            return b
        }
        info = JSONObject(String(if (own) File(dir, "pack.json").readBytes() else ctx.assets.open("pack/pack.json").use { it.readBytes() }))
        screenW = info.getJSONArray("screen").getInt(0); screenH = info.getJSONArray("screen").getInt(1)
        left = info.getInt("left")
        val b = info.getJSONObject("bird")
        birdW = b.getInt("width"); birdH = b.getInt("height"); mmPerPx = b.getDouble("mm_per_px"); ext = vec(b, "ext")
        birdMap = bytes("bird_map.f32"); birdW8 = bytes("bird_w.rgba"); birdCar = bytes("bird_car.rgba")
        // where a turned front tyre shows (red: steering left, green: steering right), from this steering number on
        tyreOn = b.optDouble("tyre_on", 0.0)
        birdTyre = if (tyreOn > 0) try { bytes("bird_tyre.rgba") } catch (_: Exception) { null } else null
        val vs = info.getJSONObject("views")
        for (n in vs.keys()) views[n] = ViewInfo(vs.getJSONObject(n)).also { it.map = bytes("${n}_map.f32") }
        info.optJSONObject("side_lines")?.let { sl ->
            for (n in sl.keys()) {
                val arr = sl.getJSONArray(n)
                sideLines[n] = (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i); val col = o.getJSONArray("colour")
                    Guide.Line(vec(o, "pts"), (0xFF shl 24) or (col.getInt(0) shl 16) or (col.getInt(1) shl 8) or col.getInt(2), o.getDouble("thick"))
                }
            }
        }
        info.optJSONArray("doors")?.let { ds ->
            for (i in 0 until ds.length()) {
                val o = ds.getJSONObject(i); val col = o.getJSONArray("colour")
                doors.add(Door(o.getString("name"), o.getInt("bit"), o.getInt("camera"), (0xFF shl 24) or (col.getInt(0) shl 16) or (col.getInt(1) shl 8) or col.getInt(2),
                    o.getString("label"), vec(o, "poly"), vec(o, "label_at"), vec(o, "panel").map { it.toFloat() }.toFloatArray()))
            }
        }
        val c = info.getJSONObject("car")
        carLength = c.getDouble("length"); carWidth = c.getDouble("width"); wheelbase = c.getDouble("wheelbase")
        trimFront(birdW8); bodyBox = boxOf(birdW8)
        margin = c.getDouble("margin"); rearAxleX = c.getDouble("rear_axle_x")
        hiddenRear = c.getDouble("hidden_rear"); hiddenFront = c.getDouble("hidden_front")
        val s = info.getJSONObject("steering")
        steerCentre = s.getDouble("centre"); steerCentreBuiltIn = steerCentre; steerHalfRange = s.getDouble("half_range")
        fullLockWheelAngle = s.getDouble("full_lock_wheel_angle")
        bendLeft = s.optDouble("bend_left", 0.0); bendRight = s.optDouble("bend_right", 0.0)
        endLeft = s.optDouble("end_left", -634.0); endRight = s.optDouble("end_right", 623.0)
        try {
            info.optJSONObject("sheet")?.let { sh ->
                sheetN = sh.getInt("n"); sheetGridMm = sh.getDouble("grid_mm").toFloat()
                sheetMap = bytes("sheet_map.f32"); sheetW = bytes("sheet_w.rgba"); sheetUsable = bytes("sheet_usable.u8")
            }
            if (info.has("car_outline")) carOutline = vec(info, "car_outline")
        } catch (e: Throwable) { L.e("ground memory tables", e); sheetUsable = null }
        try {
            info.optJSONObject("fold")?.let { fo ->
                val pairs = vec(fo, "pairs").map { it.toFloat() }.toFloatArray()
                val bw = fo.getJSONObject("bowl")
                foldBowlCounts = vec(bw, "counts").map { it.toInt() }.toIntArray()
                foldBowlV = bytes("fold_bowl_v.f32"); foldBowlI = bytes("fold_bowl_i.u32")
                foldGainSamples = bytes("fold_gain_samples.f32")
                foldSheetW = bytes("fold_sheet_w.rgba"); foldSheetUsable = bytes("fold_sheet_usable.u8"); foldSheetMap = bytes("fold_sheet_map.f32")
                foldBirdW = bytes("fold_bird_w.rgba"); foldBirdMap = bytes("fold_bird_map.f32")
                foldBirdW?.let { trimFront(it); foldBodyBox = boxOf(it) }
                if (info.optBoolean("fold_car")) foldBirdCar = try { bytes("fold_bird_car.rgba") } catch (_: Exception) { null }
                foldPairsPerSide = fo.getInt("pairs_per_side"); foldPairs = pairs
                try {
                    val fv = fo.getJSONObject("views")
                    for (n in fv.keys()) foldViews[n] = ViewInfo(fv.getJSONObject(n)).also { it.map = bytes("fold_${n}_map.f32") }
                    val sl = fo.getJSONObject("side_lines")
                    for (n in sl.keys()) {
                        val arr = sl.getJSONArray(n)
                        foldSideLines[n] = (0 until arr.length()).map { i ->
                            val o = arr.getJSONObject(i); val col = o.getJSONArray("colour")
                            Guide.Line(vec(o, "pts"), (0xFF shl 24) or (col.getInt(0) shl 16) or (col.getInt(1) shl 8) or col.getInt(2), o.getDouble("thick"))
                        }
                    }
                } catch (e: Throwable) { L.e("side views for folded mirrors", e); foldViews.clear() }
            }
        } catch (e: Throwable) { L.e("tables for folded mirrors", e); foldBirdMap = null; foldPairs = null }
        try {
            val gn = b.optJSONObject("gain")
            if (gn != null) {
                gainPer = gn.getInt("per")
                val ps = gn.getJSONArray("pairs")
                for (i in 0 until 4) { gainPairs[i][0] = ps.getJSONArray(i).getInt(0); gainPairs[i][1] = ps.getJSONArray(i).getInt(1) }
                gainSamples = bytes("gain_samples.f32")
            }
        } catch (e: Throwable) { L.e("brightness tables", e); gainSamples = null }
        try {
            val v = info.optJSONObject("view3d")
            if (v != null) {
                fun fl(o: JSONObject, k: String) = vec(o, k).map { it.toFloat() }.toFloatArray()
                val b = v.getJSONObject("bowl")
                bowlPoints = b.getInt("points"); bowlCounts = vec(b, "counts").map { it.toInt() }.toIntArray()
                bowlV = bytes("bowl_v.f32"); bowlI = bytes("bowl_i.u32")
                val c = v.getJSONObject("car")
                carIndices = c.getInt("indices")
                carV = bytes("car_v.f32"); carI = bytes("car_i.u32")
                val ds = c.getJSONArray("draws")
                for (i in 0 until ds.length()) {
                    val d = ds.getJSONObject(i)
                    carDraws.add(Draw(d.getInt("first"), d.getInt("count"), fl(d, "base"), d.getDouble("rough").toFloat(), d.getInt("kind"), d.optString("tex"), d.optInt("part", 0), d.optInt("lamp", 0)))
                }
                c.optJSONArray("parts")?.let { ps ->
                    for (i in 0 until ps.length()) {
                        val o = ps.getJSONObject(i)
                        carParts.add(Part(o.getString("name"), fl(o, "pivot"), fl(o, "axis"), o.getDouble("angle").toFloat(), o.getInt("parent")))
                    }
                }
                wheelRadius = c.optDouble("wheel_radius", 310.0).toFloat()
                c.optJSONArray("glows")?.let { gs ->
                    val out = FloatArray(gs.length() * 6)
                    for (i in 0 until gs.length()) for (k in 0 until 6) out[i * 6 + k] = gs.getJSONArray(i).getDouble(k).toFloat()
                    carGlows = out
                    blinkS = c.optDouble("blink_s", 0.72).toFloat()
                }
                c.optJSONArray("lamps")?.let { ls ->
                    val col = FloatArray(ls.length() * 3); val lev = FloatArray(ls.length())
                    for (i in 0 until ls.length()) {
                        val o = ls.getJSONObject(i); val cc = fl(o, "colour")
                        col[i * 3] = cc[0]; col[i * 3 + 1] = cc[1]; col[i * 3 + 2] = cc[2]; lev[i] = o.optDouble("level", 1.0).toFloat()
                    }
                    lampColours = col; lampLevels = lev
                }
                paint = fl(c, "paint"); trim = fl(c, "trim"); paintSky = c.getDouble("paint_sky").toFloat()
                bodyHalf = c.getDouble("body_half").toFloat(); mirrorY = c.getDouble("mirror_y").toFloat(); mirrorX = fl(c, "mirror_x")
                fov3d = v.getDouble("fov").toFloat(); target3d = vec(v, "target"); shadowHalf = fl(v, "shadow_half"); shadowReach = fl(v, "shadow_reach")
                has3d = true
            }
        } catch (e: Throwable) { L.e("3D tables", e); has3d = false }
    }

    /** Ground point -> point in the bird view panel, or null when outside it. */
    fun topPixel(x: Double, z: Double): FloatArray? {
        val px = (z + ext[2]) / mmPerPx; val py = (ext[0] - x) / mmPerPx
        if (px < 0 || px >= birdW || py < 0 || py >= birdH) return null
        return floatArrayOf(px.toFloat(), py.toFloat())
    }

    /** Bend of the car's path for a steering number: 1/mm, positive = to the right going forwards. */
    fun curve(raw: Double): Double {
        if (bendLeft > 0 && bendRight > 0) {
            // as measured: it grows evenly with the number, tighter to the left than to the right
            val d = raw.coerceIn(endLeft, endRight) - steerCentre
            return if (d < 0) d * bendLeft else d * bendRight
        }
        val part = ((raw - steerCentre) / steerHalfRange).coerceIn(-1.0, 1.0)
        return Math.tan(Math.toRadians(part * fullLockWheelAngle)) / wheelbase
    }

    companion object {
        const val NO_DATA = "no data: this package was built without the tables, and no data set has been taken in (see docs/data-set.md)"
        /** Where the app keeps what is fetched from it: its own folder on the shared storage, else /sdcard/Birdview. */
        fun home(ctx: Context): File {
            val own = try { ctx.getExternalFilesDir(null) } catch (_: Throwable) { null }
            if (own != null && (own.isDirectory || own.mkdirs()) && own.canWrite()) return own
            val plain = File("/sdcard/Birdview")
            if ((plain.isDirectory || plain.mkdirs()) && plain.canWrite()) return plain
            return ctx.filesDir
        }

        fun vec(o: JSONObject, key: String): DoubleArray {
            val a = o.getJSONArray(key)
            return DoubleArray(a.length()) { a.getDouble(it) }
        }
    }

    /** The front bumper's lip taken out of a bird view weight table (see PaintMask.trimFront), in place. */
    /**
     * The unseen box round the car against the car itself (the ground memory's ring goes by it; until 0.45.1 the bird
     * view's car picture was stretched over it, see BirdRenderer.carFit), in mm: the box's middle (along, across)
     * and how much larger than the car it is (along, across); null without a box.
     */
    fun carFit(folded: Boolean): DoubleArray? {
        val box = (if (folded) foldBodyBox ?: bodyBox else bodyBox) ?: return null
        val midX = ext[0] - (box[0] + box[1] + 1) / 2.0 / birdH * (ext[0] + ext[1])
        val midZ = (box[2] + box[3] + 1) / 2.0 / birdW * 2 * ext[2] - ext[2]
        val sX = maxOf(1.0, (box[1] - box[0] + 1).toDouble() / birdH * (ext[0] + ext[1]) / carLength)
        val sZ = maxOf(1.0, (box[3] - box[2] + 1).toDouble() / birdW * 2 * ext[2] / carWidth)
        return doubleArrayOf(midX, midZ, sX, sZ)
    }

    private fun boxOf(w8: ByteBuffer): IntArray? {
        val b = ByteArray(birdW * birdH * 4); w8.position(0); w8.get(b); w8.position(0)
        return PaintMask.unseenBox(b, birdW, birdH, ext, carLength, carWidth)
    }

    private fun trimFront(w8: ByteBuffer) {
        val b = ByteArray(birdW * birdH * 4); w8.position(0); w8.get(b)
        val n = PaintMask.trimFront(b, birdW, birdH, ext, carLength, carWidth)
        w8.position(0); w8.put(b); w8.position(0)
        L.i("bird view: %d points along the front bumper's edge taken as not seen".format(n))
    }
}
