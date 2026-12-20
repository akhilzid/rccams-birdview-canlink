package com.rcc.birdview

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Ground the cameras cannot see now (under the car and right around it), remembered from what they saw a moment
 * ago: the simulator's sim/memory.py (not included) in the app.
 *
 * A large still picture of the ground is kept on the graphics chip (SIZE points at the bird view's scale). For
 * every camera picture: a small grey ground picture is drawn and read back, the car's movement is measured on it
 * (EgoMotion), and the ground seen now is painted into the large picture at its true place. The bird view then
 * reads the unseen part back from it. Remembered ground is copied only twice, however long ago it was seen.
 *
 * It is a memory: what has come under the car since is not in it.
 *
 * The car's own shadow is kept out of it (`keepLit`; the trial and the measurements are in sim/shadow_even.py). The
 * last look at a piece of ground before it goes under the car is the one from right beside the car, and in sunlight
 * that is the look in the car's shadow: it was remembered with the ground and showed under the car as dark bands.
 * So beside the large picture two coarse ones are kept (LIGHT points across, 8 points of the large one each):
 * `steady`, how bright each piece of ground has been of late (averaged over about eight paintings, so that a
 * passer-by or a flash does not count), and `best`, the brightest that has been. A new look that is more than
 * DARKER times darker than the best is not painted: the lit look stays. Only looks from near the car count for the
 * best (a look from far off is flat and blurred, and bright for other reasons), and it fades over FORGET_MM of
 * driving, so that a wrong one does not stay for good. The picture on the screen is not touched: the shadow beside
 * the car stays where it is.
 */
class GroundFill(private val pack: Pack) {
    val size = 2048
    val half = size * pack.mmPerPx.toFloat() / 2f        // mm from the large picture's middle to its edge
    @Volatile var ready = false
    /**
     * Set from outside when the car's speed is known to be more than the ground can be followed at (the movement
     * is read from pictures 40 ms apart: above about 12 km/h the paving's repeat fools it, and at road speed it
     * locked onto the car's own shadow and reported a standing car, 16 Dec 2026). The memory is then emptied and
     * left alone until the car is slow again.
     */
    @Volatile var tooFast = false
    private var wasFast = false
    /** Measurements in a row that showed the car standing still (see EngineService: the GPS is not believed against it). */
    @Volatile var standing = 0
    /** Measurements since the memory was last emptied or begun: until there are some, the pictures have not had their say. */
    @Volatile var measured = 0
    private var paintTurn = false
    /**
     * The share of the ground under the car's body that the memory holds (0 to 1), looked up about twice a second; 0
     * while the memory rests or is not sure of the car's place. The bird view takes the car's picture away by it (the
     * user's idea, 17 Dec 2026: the car shown while there is nothing to show under it, the ground once there is).
     */
    @Volatile var covered = 0f; private set
    private var pCover = 0; private val coverTex = IntArray(1); private val coverFbo = IntArray(1); private var coverTurn = 0
    private val coverPbo = IntArray(1); private var coverAsked = false
    /** Nobody wants the count (the car's picture is not on "making way"): then it is not taken. */
    @Volatile var coverWanted = true
    /**
     * The car's movement by its wheels and steering wheel (CAN Link, see WheelOdo). While it is heard the memory goes
     * by it; the pictures are still measured (they say whether the car stands, and whether a kept memory still fits)
     * but no longer move the memory. When CAN Link falls silent the pictures take over again by themselves.
     * Why: among things that stand up (walls and posts close by) the pictures read 16 % too much movement, and on a plain lane they
     * lost a quarter of it; the wheels do not care what the ground looks like (17 Dec 2026, sim/wheelfill.py).
     */
    @Volatile var wheels: WheelOdo? = null
    /** The owner's switch (settings): off = always by the pictures. */
    @Volatile var wheelsWanted = true
    @Volatile var byWheels = false; private set
    private var wheelT = Double.NaN            // the time of the last picture placed by the wheels
    private var wheelFwd = 0.0                 // forward mm of the last picture, by the wheels
    private var wheelAlong = 0.0               // the wheels' running total along the car (mm), for the learner
    /** Learns from the pictures how far off the wheels' movement is; for now it only writes to the log (see MoveLearner). */
    val learner = MoveLearner()
    private var against = 0                    // measurements in a row in which the pictures rolled the other way
    private var along = 0                      // ... and the same way as the wheels are taken to
    /**
     * The car stands (its wheels say so) and what is round it has been painted since it stopped: the memory rests.
     * Nothing is drawn for it, measured or painted until the wheels turn again; what it holds stays as it is.
     * (Two thirds of the work of every picture went into the memory, standing or not: 17 Dec 2026, the owner's question.)
     */
    @Volatile var resting = false; private set
    private var stillSince = 0L; private var stillPaints = 0
    val pose = FloatArray(4)                             // the car on the still ground: x mm, z mm, cos and sin of its heading
    @Volatile var agree = 0f; @Volatile var moved = 0f
    val steps get() = ego.stepsRun
    // where the time for one picture goes (ms, evened out): the small ground picture drawn and read back, the
    // movement measured, the large picture painted (the last is only what it takes to hand the work to the chip)
    @Volatile var msAsk = 0f; @Volatile var msSheet = 0f; @Volatile var msEgo = 0f; @Volatile var msPaint = 0f
    val texture get() = tex[cur]
    private var posX = 0.0; private var posZ = 0.0; private var heading = 0.0
    private val tex = IntArray(2); private val fbo = IntArray(2); private var cur = 0
    private var sheetTex = 0; private var sheetFbo = 0; private var tSheetMap = 0; private var tSheetW = 0
    private var pGround = 0; private var pCopy = 0; private var pPut = 0
    // The bird view's pictures waiting to be painted (see `paintSettled`): each with the moment it shows and the
    // stretch of unbroken following it belongs to (`epoch`: a pause, a reset or a change of source begins a new one)
    private val slotTex = IntArray(SLOTS); private val slotFbo = IntArray(SLOTS)
    private val slotT = DoubleArray(SLOTS); private val slotEpoch = IntArray(SLOTS); private val slotUsed = BooleanArray(SLOTS)
    private val slotSwing = BooleanArray(SLOTS)        // taken while the mirrors swung: only its front and rear cameras' ground is painted
    private var epoch = 0; private var movedEpoch = -1
    /**
     * Paint each picture only once the wheels' values for its moment have all arrived, at its settled place (the
     * "scanner": the owner's idea, 18 Dec 2026). Off = at once, at the place carried on to now, as before 0.41.0.
     */
    @Volatile var bySettled = true
    /** For the log: pictures painted at their settled place, dropped unpainted, and how long they waited (ms, evened). */
    @Volatile var settledPainted = 0; @Volatile var settledDropped = 0; @Volatile var settledWaitMs = 0f
    /** Keep the best-lit look of the ground (the car's own shadow is then not remembered). */
    @Volatile var keepLit = true
    private val light = size / COARSE
    private val steadyTex = IntArray(2); private val steadyFbo = IntArray(2)
    private val bestTex = IntArray(2); private val bestFbo = IntArray(2)
    private var pLight = 0; private var pFlat = 0
    private var forgetMm = 0f                  // driven since the best was last faded
    private val n = pack.sheetN
    private val egoOut = EgoMotion(n, pack.sheetGridMm, pack.sheetUsable!!)
    private val egoFolded = pack.foldSheetUsable?.let { EgoMotion(n, pack.sheetGridMm, it) }
    private var ego = egoOut
    private var tSheetMapF = 0; private var tSheetWF = 0
    /** The mirrors are folded: the small ground picture is made from the tables for that (see `useFolded`). */
    var folded = false; private set
    private var bytes = ByteArray(n * n * 4)   // the small ground picture last taken from the graphics chip
    private var wbytes = ByteArray(n * n * 4)  // the one being measured on the measuring thread
    // The measuring runs on a thread of its own (it took 13 ms of every picture on the stereo, whose other
    // processors are idle). `ego` is touched from the drawing thread only while that thread has nothing to do.
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "movement") }
    private var job: java.util.concurrent.Future<*>? = null
    private class Done(val mv: FloatArray, val agree: Float, val seq: Long, val gap: Int)
    @Volatile private var done: Done? = null
    @Volatile var msMeasure = 0f               // what one measurement takes on its thread
    private var lastSeq = 0L                   // the newest ground picture given to the measuring
    private var waitCheck = false              // a picture taken after a pause has still to say whether the ground is the same
    // three read-back stores, used in turn (asked: 0 free, 1 on its way, 2 on its way and it is the first after a pause)
    private val pbo = IntArray(3); private val asked = IntArray(3); private val sync = LongArray(3); private val seqOf = LongArray(3)
    private var frameNo = 0L; private var measuredSeq = 0L; private var gap = 1; private var carry = false
    private val vel = FloatArray(3)            // the movement of the last picture measured: the guess for the one in hand
    private var sure = false                   // the car's place on the large picture is known: painting may go on
    private var lastStep = 0L
    // kept over a switch-off (see `save`): waiting to be taken back at the first picture, if the ground still fits
    private var kept: Kept? = null
    private var travelled = 0f
    private var keptAtTravel = -1e9f                   // `travelled` when the memory was last written to its file
    /** Set when the car has come to rest after moving: whoever holds the file should call `save` (in the background) and clear it. */
    @Volatile var restSave = false
    private val writing = Any()
    private var tookBack = false
    private var keptTries = 0; private var keptBest = 0f
    private class Kept(val sheet: FloatArray, val patch: ByteBuffer, val heading: Double, val offX: Double, val offZ: Double)
    private val patchSize = 640                // points of the large picture kept, around the car (9.6 m)
    private var doubts = 0
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    private val ones = FloatArray(12) { 1f }

    // one drawing program for both jobs: the small ground picture (uPaint 0: straight onto its own picture, upside
    // down so that it reads back top row first), and painting into the large picture (uPaint 1: placed by the car's pose)
    private val vs = """
        attribute vec2 aPos; varying vec2 vUV;
        uniform float uPaint; uniform vec4 uPose; uniform vec3 uExt; uniform float uHalf;
        void main() {
            float u = aPos.x * 0.5 + 0.5; float v = 0.5 - aPos.y * 0.5;
            vUV = vec2(u, v);
            if (uPaint > 1.5) {
                // the bird view as a picture of its own, point for point as its table has it
                gl_Position = vec4(aPos.x, -aPos.y, 0.0, 1.0);
            } else if (uPaint > 0.5) {
                float x = uExt.x - v * (uExt.x + uExt.y); float z = u * 2.0 * uExt.z - uExt.z;
                gl_Position = vec4((uPose.w * x + uPose.z * z + uPose.y) / uHalf, (uPose.z * x - uPose.w * z + uPose.x) / uHalf, 0.0, 1.0);
            } else {
                vUV = vec2(u, 1.0 - v);
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        }
    """
    private val fs = """
        #extension GL_OES_EGL_image_external : require
        precision highp float;
        uniform samplerExternalOES uCam; uniform mat4 uTexM; varying vec2 vUV;
        uniform highp sampler2D uMap; uniform lowp sampler2D uW; uniform vec3 uGain[4]; uniform vec4 uActive; uniform float uPaint;
        uniform lowp sampler2D uTyre; uniform vec2 uTyreOn;
        vec3 cam(vec2 uv) { return texture2D(uCam, (uTexM * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy).rgb; }
        vec3 gain(float i) {
            return uGain[0] * (1.0 - min(abs(i), 1.0)) + uGain[1] * (1.0 - min(abs(i - 1.0), 1.0))
                 + uGain[2] * (1.0 - min(abs(i - 2.0), 1.0)) + uGain[3] * (1.0 - min(abs(i - 3.0), 1.0));
        }
        float act(float i) {
            return uActive.x * (1.0 - min(abs(i), 1.0)) + uActive.y * (1.0 - min(abs(i - 1.0), 1.0))
                 + uActive.z * (1.0 - min(abs(i - 2.0), 1.0)) + uActive.w * (1.0 - min(abs(i - 3.0), 1.0));
        }
        void main() {
            vec4 m = texture2D(uMap, vUV); vec4 w = texture2D(uW, vUV);
            vec3 g = vec3(0.17); float seen = 0.0;
            if (w.a > 0.5 && dot(texture2D(uTyre, vUV).rg, uTyreOn) < 0.5) {
                float a = floor(w.g * 3.0 + 0.5); float b = floor(w.b * 3.0 + 0.5);
                float wa = w.r * act(a); float wb = (1.0 - w.r) * act(b);
                float sum = wa + wb;
                if (sum > 0.001) { g = (cam(m.xy) * gain(a) * wa + cam(m.zw) * gain(b) * wb) / sum; seen = 1.0; }
            }
            if (uPaint > 1.5) { gl_FragColor = vec4(g, seen); return; }
            if (uPaint > 0.5 && seen < 0.5) discard;
            gl_FragColor = vec4(g, 1.0);
        }
    """
    // Laying the bird view's picture into the large one at the car's place. The bird view is drawn first as a picture
    // of its own, exactly on its table's points (uPaint 2 above), and that picture is laid in smoothly here. Painting
    // straight from the table, as was done at first, looked the table up at the large picture's points: once the car
    // had turned, those lie askew to the table's, each takes the nearest entry, and the remembered ground came out
    // rippled ("waves in ocean, especially when turning": the owner, 16 Dec 2026; the simulator, which lays a picture
    // in, never showed it).
    private val putVs = """
        attribute vec2 aPos; varying vec2 vUV; varying vec2 vSt; varying vec2 vXZ;
        uniform vec4 uPose; uniform vec3 uExt; uniform float uHalf;
        void main() {
            float u = aPos.x * 0.5 + 0.5; float v = 0.5 - aPos.y * 0.5;
            vUV = vec2(u, v);
            float x = uExt.x - v * (uExt.x + uExt.y); float z = u * 2.0 * uExt.z - uExt.z;
            vXZ = vec2(x, z);
            gl_Position = vec4((uPose.w * x + uPose.z * z + uPose.y) / uHalf, (uPose.z * x - uPose.w * z + uPose.x) / uHalf, 0.0, 1.0);
            vSt = gl_Position.xy * 0.5 + 0.5;  // the same place in the coarse pictures
        }
    """
    private val putFs = """
        precision highp float;
        uniform sampler2D uBird; uniform sampler2D uBest; uniform float uDarker; uniform vec2 uPx; uniform vec3 uReach; uniform vec2 uEdge; uniform sampler2D uOk; varying vec2 vUV; varying vec2 vSt; varying vec2 vXZ;
        void main() {
            // only ground near the car's body is kept: the cameras tilt with the body (nose down when braking, leaning
            // in a turn), which moves far ground in the picture much more than near ground (18 Dec 2026, the user)
            vec2 d = max(abs(vXZ) - uReach.xy, 0.0);
            if (length(d) > uReach.z) discard;
            vec4 c = texture2D(uBird, vUV, -8.0);      // the picture itself, not one of its smaller copies
            if (c.a < 0.99) discard;                   // not seen, or at the very edge of what is seen
            if (texture2D(uOk, vUV).r < 0.5) discard;  // a side camera right beside the body (see PaintMask)
            // Kept EDGE_MM clear of where the cameras' view ends (the car's body). The last point rows before the body
            // are partly the body itself (the front bumper's lip, the number plate: the user, 18 Dec 2026), and the
            // last look at a piece of ground before it goes under the car is from exactly there: its colour was
            // painted under the car row after row.
            for (int k = 1; k <= 2; k++) {
                vec2 e = uEdge * float(k) * 0.5;
                if (texture2D(uBird, vUV + vec2(e.x, 0.0), -8.0).a < 0.5 || texture2D(uBird, vUV - vec2(e.x, 0.0), -8.0).a < 0.5
                 || texture2D(uBird, vUV + vec2(0.0, e.y), -8.0).a < 0.5 || texture2D(uBird, vUV - vec2(0.0, e.y), -8.0).a < 0.5
                 || texture2D(uBird, vUV + e * 0.7, -8.0).a < 0.5 || texture2D(uBird, vUV - e * 0.7, -8.0).a < 0.5
                 || texture2D(uBird, vUV + vec2(e.x, -e.y) * 0.7, -8.0).a < 0.5 || texture2D(uBird, vUV + vec2(-e.x, e.y) * 0.7, -8.0).a < 0.5) discard;
            }
            if (uDarker > 0.0) {
                // much darker than this ground has been at its best (the car's own shadow): the lit look stays.
                // Judged on the picture a little smoothed (its first smaller copy), so that a joint between tiles
                // is not taken for a shadow, and on its surroundings too (the third copy): a light grain in the
                // middle of a shadow is still in the shadow.
                // And the darkest of the points right around counts: a shadow's sharp edge was else painted as a
                // thin dark line at every picture, and the lines stayed (seen on the virtual device).
                vec3 grey = vec3(0.299, 0.587, 0.114);
                float now = min(dot(texture2D(uBird, vUV, 1.0).rgb, grey), dot(texture2D(uBird, vUV, 3.0).rgb, grey));
                now = min(now, min(dot(texture2D(uBird, vUV + vec2(uPx.x, 0.0), 1.0).rgb, grey), dot(texture2D(uBird, vUV - vec2(uPx.x, 0.0), 1.0).rgb, grey)));
                now = min(now, min(dot(texture2D(uBird, vUV + vec2(0.0, uPx.y), 1.0).rgb, grey), dot(texture2D(uBird, vUV - vec2(0.0, uPx.y), 1.0).rgb, grey)));
                if (texture2D(uBest, vSt).r > uDarker * (now + 0.008)) discard;
            }
            gl_FragColor = vec4(c.rgb, 1.0);
        }
    """
    // The coarse brightness of the bird view's picture, laid into `steady` at the car's place (blended in a little at
    // a time). Only where a camera sees ground, and only near the car's body.
    private val lightVs = """
        attribute vec2 aPos; varying vec2 vUV; varying vec2 vXZ;
        uniform vec4 uPose; uniform vec3 uExt; uniform float uHalf;
        void main() {
            float u = aPos.x * 0.5 + 0.5; float v = 0.5 - aPos.y * 0.5;
            vUV = vec2(u, v);
            float x = uExt.x - v * (uExt.x + uExt.y); float z = u * 2.0 * uExt.z - uExt.z;
            vXZ = vec2(x, z);
            gl_Position = vec4((uPose.w * x + uPose.z * z + uPose.y) / uHalf, (uPose.z * x - uPose.w * z + uPose.x) / uHalf, 0.0, 1.0);
        }
    """
    private val lightFs = """
        precision highp float;
        uniform sampler2D uBird; uniform vec3 uNear; varying vec2 vUV; varying vec2 vXZ;
        void main() {
            // eight points of the bird view to one here: the picture's smaller copies do the averaging
            vec4 c = texture2D(uBird, vUV);
            vec2 d = max(abs(vXZ) - uNear.xy, 0.0);
            if (c.a < 0.5 || length(d) > uNear.z) discard;
            // points not seen are grey 0.17 in that picture: taken out of the average again
            vec3 rgb = (c.rgb - 0.17 * (1.0 - c.a)) / c.a;
            gl_FragColor = vec4(vec3(dot(rgb, vec3(0.299, 0.587, 0.114))), 1.0);
        }
    """
    // one colour, or one picture, over the whole of a coarse picture (fading the best; taking `steady` into it)
    private val flatFs = """
        precision highp float;
        uniform sampler2D uFrom; uniform float uUse; uniform float uValue; varying vec2 vSt;
        void main() { gl_FragColor = uUse > 0.5 ? texture2D(uFrom, vSt) : vec4(uValue); }
    """
    // How much of the ground under the car's body the memory holds: the large picture read at a few points of the
    // body's box (the fourth number of a point is 0 where nothing was ever painted).
    private val coverVs = "attribute vec2 aPos; varying vec2 vXZ; uniform vec2 uBox; void main() { vXZ = vec2(aPos.y * uBox.x, aPos.x * uBox.y); gl_Position = vec4(aPos, 0.0, 1.0); }"
    private val coverFs = """
        precision highp float;
        uniform sampler2D uGround; uniform sampler2D uBird; uniform float uLive; uniform vec3 uExt; uniform vec4 uPose; uniform float uHalf; varying vec2 vXZ;
        void main() {
            float x = vXZ.x; float z = vXZ.y;
            if (uLive > 0.5) {
                // the bird view's last picture at this point (live ground, its fourth number 1 where a camera sees it)
                gl_FragColor = texture2D(uBird, vec2((z + uExt.z) / (2.0 * uExt.z), (uExt.x - x) / (uExt.x + uExt.y)), -8.0);
                return;
            }
            vec2 st = vec2(uPose.w * x + uPose.z * z + uPose.y, uPose.z * x - uPose.w * z + uPose.x) / (2.0 * uHalf) + 0.5;
            gl_FragColor = texture2D(uGround, st);
        }
    """
    // The ground right beside the car at a fold (the owner's idea, 20 Dec 2026). With the mirrors folded their
    // cameras no longer see a strip along each side (12 cm, more beside the front corners); the memory holds it only
    // if the car has rolled over it, since the side cameras are not let paint that near the body. So while the
    // mirrors are out a look at the ground is put by every GLIMPSE_MS (`glimpse`), and when the fold wire speaks the
    // look from just before the mirrors moved is laid into what the memory does not hold there (`fillBeside`).
    // The same look is what the bird view shows for the side cameras' ground while the mirrors swing, moved with the
    // car (`lookBefore`, `sinceLook`; the owner's second idea that day), so looks are put by with the mirrors folded too.
    private val glimpseTex = IntArray(2); private val glimpseFbo = IntArray(2)
    private val glimpseAt = LongArray(2); private val glimpsePlace = Array(2) { DoubleArray(3) }; private val glimpseMark = IntArray(2) { -1 }
    private val glimpseFolded = BooleanArray(2)
    private var glimpseNew = 0
    private var marks = 0                      // goes up whenever the car's place on the large picture is counted anew (the memory emptied)
    private var pStrip = 0
    private val stripFs = """
        precision highp float;
        uniform sampler2D uBird; uniform sampler2D uWas; uniform lowp sampler2D uSeenF; uniform vec2 uPx;
        varying vec2 vUV; varying vec2 vSt;
        void main() {
            // remembered already, from a look the memory chose itself (not one kept over a switch-off, which is paler)
            if (texture2D(uWas, vSt).a > 0.9) discard;
            // only what the folded cameras do not see, and three points round it so that no seam is left
            vec2 m = uPx * 3.0;
            float seen = min(min(texture2D(uSeenF, vUV).a, min(texture2D(uSeenF, vUV + vec2(m.x, 0.0)).a, texture2D(uSeenF, vUV - vec2(m.x, 0.0)).a)),
                             min(texture2D(uSeenF, vUV + vec2(0.0, m.y)).a, texture2D(uSeenF, vUV - vec2(0.0, m.y)).a));
            if (seen > 0.5) discard;
            // the last points against the body were not seen with the mirrors out either: the nearest seen point
            // sideways stands in, three points (45 mm) at most
            vec4 c = texture2D(uBird, vUV);
            for (int k = 1; k <= 3; k++) {
                if (c.a >= 0.75) break;
                vec4 l = texture2D(uBird, vUV - vec2(uPx.x * float(k), 0.0)); vec4 r = texture2D(uBird, vUV + vec2(uPx.x * float(k), 0.0));
                c = l.a > r.a ? l : r;
            }
            if (c.a < 0.75) discard;
            // (a point at the edge of what is seen is mixed with the blank's grey: taken out again)
            gl_FragColor = vec4(clamp((c.rgb - vec3(0.17) * (1.0 - c.a)) / c.a, 0.0, 1.0), 1.0);
        }
    """

    private val copyVs = "attribute vec2 aPos; varying vec2 vSt; void main() { vSt = aPos * 0.5 + 0.5; gl_Position = vec4(aPos, 0.0, 1.0); }"
    private val copyFs = """
        precision highp float;
        uniform sampler2D uFrom; uniform vec2 uShift; varying vec2 vSt;
        void main() {
            vec2 st = vSt + uShift;
            gl_FragColor = (st.x < 0.0 || st.y < 0.0 || st.x > 1.0 || st.y > 1.0) ? vec4(0.0) : texture2D(uFrom, st);
        }
    """

    private fun program(v: String, f: String): Int {
        val p = GLES20.glCreateProgram()
        for ((type, src) in listOf(GLES20.GL_VERTEX_SHADER to v, GLES20.GL_FRAGMENT_SHADER to f)) {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) L.i("ground memory shader failed: " + GLES20.glGetShaderInfoLog(s))
            GLES20.glAttachShader(p, s)
        }
        GLES20.glBindAttribLocation(p, 0, "aPos")
        GLES20.glLinkProgram(p)
        return p
    }

    private fun target(w: Int, h: Int, linear: Boolean, outTex: IntArray, outFbo: IntArray, i: Int): Boolean {
        val t = IntArray(1); val f = IntArray(1)
        GLES20.glGenTextures(1, t, 0); GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        val flt = if (linear) GLES20.GL_LINEAR else GLES20.GL_NEAREST
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, flt); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, flt)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0)
        val ok = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
        GLES20.glClearColor(0f, 0f, 0f, 0f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        outTex[i] = t[0]; outFbo[i] = f[0]
        return ok
    }

    private var okTex = 0; private var okTexF = 0
    private var okSwing = 0                    // where painting goes on while the mirrors swing (PaintMask.frontRearOnly)
    /** The paint mask for the time the mirrors swing: the front and rear cameras' own ground, by both tables. */
    private fun swingMask(): Int {
        fun bytes(b: ByteBuffer) = ByteArray(pack.birdW * pack.birdH * 4).also { b.position(0); b.get(it); b.position(0) }
        val a = bytes(pack.birdW8); val f = pack.foldBirdW?.let { bytes(it) }
        var m = PaintMask.frontRearOnly(PaintMask.make(a, pack.birdW, pack.birdH, pack.mmPerPx, SIDE_EDGE_MM.toDouble()), a, f, pack.birdW, pack.birdH)
        if (f != null) { val mf = PaintMask.frontRearOnly(PaintMask.make(f, pack.birdW, pack.birdH, pack.mmPerPx, SIDE_EDGE_MM.toDouble()), f, a, pack.birdW, pack.birdH); m = ByteArray(m.size) { i -> if (m[i].toInt() != 0 && mf[i].toInt() != 0) 255.toByte() else 0 } }
        val buf = ByteBuffer.allocateDirect(m.size).order(ByteOrder.nativeOrder()); buf.put(m); buf.position(0)
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        for (p in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_NEAREST)
        for (p in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, pack.birdW, pack.birdH, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buf)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
        var may = 0; for (v in m) if (v.toInt() != 0) may++
        L.i("ground memory: while the mirrors swing the front and rear cameras paint on ($may points)")
        return t[0]
    }
    /** The paint mask (PaintMask) for one bird view weight table, as a picture of one byte a point. */
    private fun paintMask(w8: ByteBuffer): Int {
        val b = ByteArray(pack.birdW * pack.birdH * 4); w8.position(0); w8.get(b); w8.position(0)
        val m = PaintMask.make(b, pack.birdW, pack.birdH, pack.mmPerPx, SIDE_EDGE_MM.toDouble())
        val buf = ByteBuffer.allocateDirect(m.size).order(ByteOrder.nativeOrder()); buf.put(m); buf.position(0)
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        for (p in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_NEAREST)
        for (p in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, pack.birdW, pack.birdH, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buf)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
        var kept = 0; for (v in m) if (v.toInt() == 0) kept++
        L.i("ground memory: side cameras paint from %.0f mm beside the body on (%d points left out, with the unseen)".format(SIDE_EDGE_MM, kept))
        return t[0]
    }

    private fun table(w: Int, h: Int, internal: Int, type: Int, data: ByteBuffer): Int {
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        for (p in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_NEAREST)
        for (p in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_CLAMP_TO_EDGE)
        data.position(0)
        GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, internal, w, h, 0, GLES20.GL_RGBA, type, data)
        return t[0]
    }

    /** On the drawing thread, once per drawing context. */
    fun create() {
        pGround = program(vs, fs); pCopy = program(copyVs, copyFs); pPut = program(putVs, putFs)
        pCover = program(coverVs, coverFs)
        if (!target(COVER_W, COVER_H, false, coverTex, coverFbo, 0)) L.i("ground memory: no place for the under-car count")
        if (!target(RING_W, RING_H, false, ringTex, ringFbo, 0)) L.i("ground memory: no place for the live ground round the car")
        GLES20.glGenBuffers(1, coverPbo, 0); GLES20.glGenBuffers(1, ringPbo, 0)
        GLES20.glGenBuffers(1, savePbo, 0)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, savePbo[0])
        GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, patchSize * patchSize * 4, null, GLES30.GL_STREAM_READ)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, ringPbo[0])
        GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, RING_W * RING_H * 4, null, GLES30.GL_STREAM_READ)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, coverPbo[0])
        GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, COVER_W * COVER_H * 4, null, GLES30.GL_STREAM_READ)
        ringUse = ringPoints()
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        pLight = program(lightVs, lightFs); pFlat = program(copyVs, flatFs)
        pStrip = program(putVs, stripFs)
        for (i in 0..1) { if (!target(pack.birdW, pack.birdH, true, glimpseTex, glimpseFbo, i)) pStrip = 0; glimpseAt[i] = 0L; glimpseMark[i] = -1 }
        if (pStrip == 0) L.i("ground memory: no place for the looks beside the car")
        GLES20.glActiveTexture(GLES20.GL_TEXTURE6)
        val one = IntArray(1); val oneF = IntArray(1)
        var ok = target(size, size, true, tex, fbo, 0) && target(size, size, true, tex, fbo, 1)
        ok = target(n, n, false, one, oneF, 0) && ok
        sheetTex = one[0]; sheetFbo = oneF[0]
        for (i in 0 until SLOTS) {
            ok = target(pack.birdW, pack.birdH, true, slotTex, slotFbo, i) && ok
            // smaller copies of the bird view's picture are made at every painting (for the coarse brightness)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE6)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, slotTex[i])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_NEAREST)
            GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
        }
        for (i in 0..1) ok = target(light, light, true, steadyTex, steadyFbo, i) && target(light, light, true, bestTex, bestFbo, i) && ok
        GLES30.glGenBuffers(3, pbo, 0)
        for (i in pbo.indices) { GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[i]); GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, n * n * 4, null, GLES30.GL_STREAM_READ) }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        tSheetMap = table(n, n, GLES30.GL_RGBA32F, GLES20.GL_FLOAT, pack.sheetMap!!)
        tSheetW = table(n, n, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pack.sheetW!!)
        if (pack.foldSheetMap != null && pack.foldSheetW != null) {
            tSheetMapF = table(n, n, GLES30.GL_RGBA32F, GLES20.GL_FLOAT, pack.foldSheetMap!!)
            tSheetWF = table(n, n, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pack.foldSheetW!!)
        }
        folded = false; ego = egoOut
        okTex = paintMask(pack.birdW8); okTexF = pack.foldBirdW?.let { paintMask(it) } ?: 0
        okSwing = try { swingMask() } catch (e: Throwable) { L.e("ground memory, the mask for the swing", e); 0 }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        reset()
        ready = ok
        L.i("ground memory ready: ${size}x$size points, movement measured on ${n}x$n" + (if (ok) "" else " (but the pictures could not be set up: off)"))
    }

    /**
     * Writes what is remembered around the car into a file, with the small ground picture it will be recognised
     * by. For when the screen is left, and each time the car comes to rest after moving (`restSave`): the stereo
     * stops this app at ignition-off without a word, so "when the ignition goes off" never came, and every start found
     * a memory hours old from somewhere else (seen 17 Dec 2026: kept in the evening, offered and refused at seven starts
     * until midnight). Taken back by `load` + the first picture after.
     * Only when there is something worth keeping (the car has moved since the memory was last empty, or this
     * memory was itself taken back from a file). On the drawing thread; with `background` the packing and writing,
     * which take a few tenths of a second on the stereo, are done on a thread of their own.
     */
    fun save(file: java.io.File, calibration: String, background: Boolean = false) {
        if (!ready || folded || (travelled < 300f && !tookBack)) return      // (with the mirrors folded nothing is kept: it would be tried against the other tables next time)
        try {
            idle(); applyDone()                // nothing still being measured: the place and the ground picture belong together
            val k = pack.mmPerPx
            val p = patchSize
            val px = Math.round(posZ / k + size / 2.0).toInt(); val py = Math.round(posX / k + size / 2.0).toInt()
            val x0 = (px - p / 2).coerceIn(0, size - p); val y0 = (py - p / 2).coerceIn(0, size - p)
            val sheet = ego.newest().clone()
            val head = heading; val cx = posX - ((y0 + p / 2) - size / 2.0) * k; val cz = posZ - ((x0 + p / 2) - size / 2.0) * k
            if (background && savePbo[0] != 0) {
                // At a stop: the patch is asked for now and taken a few pictures later, when the graphics chip has done
                // it (`pollSave`). Read back at once, the drawing waited for the chip to finish everything before it:
                // the picture stood still for up to a quarter of a second at each stop (18 Dec 2026).
                if (pendingSave != null) return
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[cur])
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, savePbo[0])
                GLES30.glReadPixels(x0, y0, p, p, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, 0)
                val sync = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
                GLES20.glFlush()
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                pendingSave = PendingSave(file, calibration, sheet, head, cx, cz, sync, android.os.SystemClock.elapsedRealtime())
                keptAtTravel = travelled
                return
            }
            val buf = ByteBuffer.allocateDirect(p * p * 4).order(ByteOrder.nativeOrder())
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[cur])
            GLES20.glReadPixels(x0, y0, p, p, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            val err = GLES20.glGetError()
            val bytes = ByteArray(p * p * 4); buf.position(0); buf.get(bytes)
            // Nothing read back: the drawing surface is already gone (seen on the virtual device when this ran after
            // the screen had been left). Then the file from before is left as it is.
            if (err != 0) return
            keptAtTravel = travelled
            writeKept(file, calibration, bytes, sheet, head, cx, cz, background)
        } catch (e: Throwable) { L.e("ground memory not kept", e) }
    }

    private class PendingSave(val file: java.io.File, val calibration: String, val sheet: FloatArray, val head: Double, val cx: Double, val cz: Double, val sync: Long, val at: Long)
    private var pendingSave: PendingSave? = null
    private val savePbo = IntArray(1)

    /** Takes a patch asked for by `save` once the graphics chip has it, and writes it in the background. Drawing thread. */
    private fun pollSave() {
        val ps = pendingSave ?: return
        val r = GLES30.glClientWaitSync(ps.sync, 0, 0)
        val late = android.os.SystemClock.elapsedRealtime() - ps.at > 3000
        if (r != GLES30.GL_ALREADY_SIGNALED && r != GLES30.GL_CONDITION_SATISFIED && !late) return
        pendingSave = null
        GLES30.glDeleteSync(ps.sync)
        if (r != GLES30.GL_ALREADY_SIGNALED && r != GLES30.GL_CONDITION_SATISFIED) { L.i("ground memory: not kept, the read-back did not finish"); return }
        val n = patchSize * patchSize * 4
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, savePbo[0])
        val bb = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, n, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
        val bytes = if (bb != null) ByteArray(n).also { bb.position(0); bb.get(it) } else null
        GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        if (bytes != null) writeKept(ps.file, ps.calibration, bytes, ps.sheet, ps.head, ps.cx, ps.cz, true)
    }

    /** Writes a kept patch to its file (on a thread of its own when `background`); not if it holds too little. */
    private fun writeKept(file: java.io.File, calibration: String, bytes: ByteArray, sheet: FloatArray, head: Double, cx: Double, cz: Double, background: Boolean) {
        val p = patchSize; val n = n
        val write = Runnable { synchronized(writing) { try {
            var known = 0; for (q in 3 until bytes.size step 4) if ((bytes[q].toInt() and 255) > 100) known++
            if (known * 100 / (p * p) < 5) return@Runnable
            val tmp = java.io.File(file.path + ".part")
            // written right through to the storage before it counts: a file cut short by the power going was found
            // unreadable on the virtual device (16 Dec 2026), and the ignition going off is exactly when this is written
            val fos = tmp.outputStream(); val bos = fos.buffered(); val gz = java.util.zip.GZIPOutputStream(bos, 65536)
            java.io.DataOutputStream(gz).use { o ->
                o.writeInt(0x42564D31); o.writeUTF(calibration); o.writeInt(n); o.writeInt(p)
                o.writeDouble(head)
                // the car's place counted from the middle of the kept patch
                o.writeDouble(cx); o.writeDouble(cz)
                o.writeLong(System.currentTimeMillis())
                val fb = ByteBuffer.allocate(n * n * 4); fb.asFloatBuffer().put(sheet); o.write(fb.array())
                o.write(bytes)
                o.flush(); gz.finish(); bos.flush(); fos.fd.sync()
            }
            tmp.renameTo(file)
            L.i("ground memory: kept for next time (${file.length() / 1024} KB)" + (if (background) ", the car having come to rest" else ""))
            } catch (e: Throwable) { L.e("ground memory not kept", e) } } }
        if (background) Thread(write, "ground memory keeper").apply { priority = Thread.MIN_PRIORITY; start() } else write.run()
    }

    /** Reads a kept memory, to be tried against the first picture. Any thread, before the pictures start. */
    fun load(file: java.io.File, calibration: String) {
        kept = null
        if (!file.isFile) return
        try {
            java.io.DataInputStream(java.util.zip.GZIPInputStream(file.inputStream().buffered(), 65536)).use { i ->
                if (i.readInt() != 0x42564D31 || i.readUTF() != calibration || i.readInt() != n) { L.i("ground memory: the kept file is for other tables, left aside"); return }
                val p = i.readInt()
                if (p != patchSize) return
                val h = i.readDouble(); val ox = i.readDouble(); val oz = i.readDouble(); val at = i.readLong()
                val fbytes = ByteArray(n * n * 4); i.readFully(fbytes)
                val sheet = FloatArray(n * n); ByteBuffer.wrap(fbytes).asFloatBuffer().get(sheet)
                val bytes = ByteArray(p * p * 4); i.readFully(bytes)
                // marked as "from before": cover 128 where it was known, so the bird view shows it greyer until seen again
                var known = 0
                for (q in 3 until bytes.size step 4) { if ((bytes[q].toInt() and 255) > 100) { bytes[q] = 128.toByte(); known++ } else bytes[q] = 0 }
                L.i("ground memory: the kept patch knows %d%% of its ground".format(known * 100 / (p * p)))
                val buf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()); buf.put(bytes); buf.position(0)
                kept = Kept(sheet, buf, h, ox, oz); keptTries = 0; keptBest = 0f
                L.i("ground memory: a kept one found, from %.0f minutes ago".format((System.currentTimeMillis() - at) / 60000.0))
            }
        } catch (e: Throwable) { L.e("ground memory: kept file unreadable", e); kept = null }
    }

    /**
     * The mirrors have folded or come out again: from now on the other tables. What is remembered is given up: the
     * pictures of the last second or two were of mirrors on the move, laid on the ground by the wrong tables, and
     * the movement measured from them was the mirrors' (seen in the log of 16 Dec 2026: "26 mm a picture" with the
     * car standing). On the drawing thread.
     */
    fun useFolded(f: Boolean) {
        val want = f && egoFolded != null && tSheetMapF != 0
        if (want == folded) return
        idle(); done = null
        folded = want
        ego = if (want) egoFolded!! else egoOut
        kept = null
        reset(); lastStep = 0L
    }

    /** Until this time (elapsedRealtime) nothing seen is painted: the body sways. */
    @Volatile var holdUntil = 0L
    /**
     * Until this time the mirrors swing (MirrorWires): the side cameras' pictures are not ground to keep, the front
     * and rear cameras paint on (20 Dec 2026; until then nothing was painted for those 3 s, and after a fold while
     * rolling the ground beside the front corners was missing for a second or two: seen on the virtual device).
     */
    @Volatile var swingUntil = 0L; private set
    /** The mirrors begin to swing, until `until`; pictures taken from `from` on and still waiting to be painted are given up. Drawing thread. */
    fun swing(until: Long, from: Long) { swingUntil = until; dropWaiting(from) }
    /** Ground farther than this from the car's body is not kept (mm); PAINT_REACH_MM unless changed for a trial (PRETEND --ei reach). */
    @Volatile var reachMm = PAINT_REACH_MM
    /** How far from where the cameras' view ends nothing is painted (mm); EDGE_MM unless changed for a trial (PRETEND --ei edge). */
    @Volatile var edgeMm = EDGE_MM
    /** Take the camera's own time for a picture's moment (see `step`); off = the time it is worked on (before 0.41.2). PRETEND --ei camtime 0|1. */
    @Volatile var useCameraTime = true
    /** How old the pictures are when worked on (ms, evened), for the log. */
    @Volatile var pictureAgeMs = 0f
    /** mm the car's wheels had rolled at the picture just worked on (backwards negative), and when that was set (elapsedRealtime). */
    @Volatile var rolledMm = Double.NaN; @Volatile var rolledAt = 0L
    /** How many times painting was paused for the body's sway (for the log). */
    @Volatile var swayHolds = 0
    private var lastKmh = 0f

    /**
     * The mirrors folded or unfolded while the car's wheels move the memory: the memory stays (the ground has not
     * changed, and the wheels say where the car is); only the pictures' own movement measuring takes the other
     * tables and begins afresh. Drawing thread.
     */
    fun switchFolded(f: Boolean) {
        val want = f && egoFolded != null && tSheetMapF != 0
        if (want == folded) return
        idle(); done = null
        folded = want
        ego = if (want) egoFolded!! else egoOut
        ego.reset(); measuredSeq = frameNo
    }

    /** What the learner found over the last move and the whole drive, to the log (nothing of it is used yet). */
    private fun tellLearnt() {
        val r = learner.stretch() ?: return
        val f = (wheels?.scale ?: 1.0)
        fun ahead(ms: Int) = if (ms == 0) "in time" else if (ms > 0) "$ms ms ahead of the pictures" else "${-ms} ms behind the pictures"
        L.i("movement learning (log only): this move %d pictures, %.1f m: the pictures say %.3f x the wheels, so the distance factor would be %.3f (now %.3f); the memory moves %s (agreement %.1f -> %.1f mm a pair)".format(
            r.pictures, r.metres, r.ratio, r.ratio * f, f, ahead(r.shiftMs), r.errAt0, r.errBest))
        learner.drive()?.let { d -> L.i("movement learning (log only): the drive so far, %d pictures, %.1f m: factor would be %.3f, the memory moves %s".format(d.pictures, d.metres, d.ratio * f, ahead(d.shiftMs))) }
    }

    /** After the mirrors have swung (MirrorWires): what the side cameras saw while they moved is dropped. Drawing thread. */
    fun startAfresh() { idle(); done = null; kept = null; reset(); lastStep = 0L }

    /** Forgets everything: the large picture is emptied and the car is put back in its middle. */
    fun reset() {
        dropWaiting(); marks++
        posX = 0.0; posZ = 0.0; heading = 0.0; doubts = 0; moved = 0f; travelled = 0f; tookBack = false
        vel.fill(0f); sure = false; carry = false; waitCheck = false; done = null; measured = 0; wheelT = Double.NaN; covered = 0f; coverAsked = false; resting = false; stillSince = 0L; stillPaints = 0
        for (i in asked.indices) { if (sync[i] != 0L) GLES30.glDeleteSync(sync[i]); sync[i] = 0L; asked[i] = 0 }
        ego.reset()
        forgetMm = 0f
        for (f in intArrayOf(fbo[0], fbo[1], steadyFbo[0], steadyFbo[1], bestFbo[0], bestFbo[1])) if (f != 0) { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f); GLES20.glClearColor(0f, 0f, 0f, 0f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT) }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        pose[0] = 0f; pose[1] = 0f; pose[2] = 1f; pose[3] = 0f
    }

    private fun common(oes: Int, texM: FloatArray, active: FloatArray, gain: FloatArray, paint: Boolean, map: Int, w: Int) {
        GLES20.glUseProgram(pGround)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pGround, "uCam"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(pGround, "uTexM"), 1, false, texM, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, map); GLES20.glUniform1i(GLES20.glGetUniformLocation(pGround, "uMap"), 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w); GLES20.glUniform1i(GLES20.glGetUniformLocation(pGround, "uW"), 2)
        GLES20.glUniform3fv(GLES20.glGetUniformLocation(pGround, "uGain"), 4, gain, 0)
        GLES20.glUniform4fv(GLES20.glGetUniformLocation(pGround, "uActive"), 1, active, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pGround, "uPaint"), if (paint) 1f else 0f)
        // the tyre areas: none unless the caller sets them after this (any picture stands in on its place meanwhile)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, w); GLES20.glUniform1i(GLES20.glGetUniformLocation(pGround, "uTyre"), 3)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pGround, "uTyreOn"), 0f, 0f)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glEnableVertexAttribArray(0)
        quad.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
    }

    /**
     * For each new camera picture, before the bird view is drawn: measure the movement, paint what is seen now.
     *
     * The small ground picture is not waited for: it is asked for now and taken at the next picture (reading it
     * back at once made the graphics chip stop and wait, 15-20 ms a picture on the stereo, 16 Dec 2026). So the
     * movement is known one picture late; for the picture in hand the car is taken to have moved as it did the
     * picture before, which at 25 pictures a second is wrong by a millimetre or two at most, and is put right
     * at the next one (the place counted on, `posX`..`heading`, only ever holds measured movement).
     */
    fun step(oes: Int, texM: FloatArray, active: FloatArray, gain: FloatArray, birdMap: Int, birdW: Int, birdTyre: Int = 0, tyre: FloatArray? = null, pictureNs: Long = 0L) {
        if (!ready) return
        pollSave()
        if (tooFast) {
            covered = 0f
            if (!wasFast) { wasFast = true; standing = 0; idle(); reset(); lastStep = 0L; kept = null; L.i("ground memory: emptied and resting, the car is going too fast for it") }
            return
        }
        if (wasFast) { wasFast = false; L.i("ground memory: at work again, the car is slow enough") }
        val now = android.os.SystemClock.elapsedRealtime()
        val t0n = android.os.SystemClock.elapsedRealtimeNanos()
        // A pause (another view was showing, or the stereo was busy): the car may have moved unseen. Then the ground
        // now is checked against the ground before the pause, as for a kept memory; see below.
        var paused = lastStep != 0L && now - lastStep > 1500
        // The moment the picture shows: the camera's own time for it (System.nanoTime's clock), not when it is worked
        // on here. It reaches this point 50-80 ms after the camera took it (recording of 18 Dec 2026, against the
        // stereo's clocks); the wheels' place was looked up for "now", and at 5 km/h that put the remembered ground
        // about 9 cm off the live picture (the owner saw the paving stones split between the fill and the live picture).
        val ageNs = if (pictureNs > 0L) System.nanoTime() - pictureNs else -1L
        val age = if (useCameraTime && ageNs in 0L..MAX_AGE_MS * 1_000_000L) ageNs / 1e6 else 0.0
        if (ageNs >= 0L) pictureAgeMs = pictureAgeMs * 0.95f + (ageNs / 1e6f).coerceAtMost(1000f) * 0.05f
        var tPic = now.toDouble() - age
        if (!wheelT.isNaN() && tPic <= wheelT) tPic = wheelT + 1.0          // (pictures do not go back in time)
        val w = wheels
        val useWheels = wheelsWanted && w != null && w.fresh(now)
        if (useWheels != byWheels) {
            byWheels = useWheels; wheelT = Double.NaN; dropWaiting()
            L.i(if (useWheels) "ground memory: moved by the car's wheels and steering from now" else "ground memory: CAN Link is not heard, moved by the pictures from now")
            // the pictures' own count starts afresh: what they measured meanwhile was not used
            if (!useWheels) { vel.fill(0f); measuredSeq = frameNo }
        }
        // a pause with the wheels heard all through: the car's movement in it is known, nothing has to be checked
        if (paused && useWheels && w != null && w.silentUntil < lastStep && now - lastStep < 3000) paused = false
        if (useWheels && w != null) {
            val t = tPic
            if (paused) { wheelT = Double.NaN; dropWaiting() }
            if (!wheelT.isNaN()) {
                val mv = w.move(wheelT, t)
                // (more than a picture's worth of movement at any speed the memory works at: a roll turned round after
                // the fact, see WheelOdo, or the pictures were held up for a while)
                if (Math.hypot(mv[0], mv[1]) > 250.0) L.i("ground memory: its place moved on by %.0f mm along the car and %.0f mm across, %.1f degrees, in one picture".format(mv[0], mv[1], Math.toDegrees(mv[2])))
                advance(mv[0], mv[1], mv[2], true)
                movedEpoch = epoch
                wheelFwd = mv[0]; wheelAlong += mv[0]
                // how far the wheels have rolled, at the picture's moment: the 3D model's wheels turn by it (Scene3D)
                w.lastMoved()?.let { lp -> if (lp.size > 3) { rolledMm = lp[3] / w.scale; rolledAt = now } }
                moved = Math.hypot(mv[0], mv[1]).toFloat()
                sure = sure || (!waitCheck && kept == null)
            }
            wheelT = t
        }
        lastStep = now
        val still = useWheels && w != null && w.kmh == 0f && wheelFwd == 0.0
        if (!still) {
            stillSince = 0L; stillPaints = 0
            if (resting) { resting = false; ego.reset(); measuredSeq = frameNo }      // the pictures begin afresh: the last one measured is from before the rest
        } else if (stillSince == 0L) stillSince = now
        if (still && sure && kept == null && !waitCheck && !paused && now - stillSince > 1500 && stillPaints >= 4) {
            if (!resting) {
                resting = true
                dropWaiting()                  // (taken while standing: what they show is painted already)
                // the car has come to rest somewhere new: time to keep the memory (see `save`)
                if (ready && Math.abs(travelled - keptAtTravel) >= 300f) restSave = true
                idle(); applyDone()
                if (byWheels) tellLearnt()
                for (i in asked.indices) { if (sync[i] != 0L) GLES30.glDeleteSync(sync[i]); sync[i] = 0L; asked[i] = 0 }
                carry = false
            }
            moved = 0f
            return
        }
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_CULL_FACE)
        applyDone()
        // 1. the small grey ground picture of now: drawn, and asked for
        // (While the wheels move the memory the pictures are only a second opinion on which way the car rolls: every
        // second picture is enough for that, and halves what the measuring costs.)
        val measureNow = !byWheels || (frameNo and 1L) == 0L || paused || carry || kept != null
        if (measureNow) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, sheetFbo)
            GLES20.glViewport(0, 0, n, n)
            common(oes, texM, active, ones, false, if (folded) tSheetMapF else tSheetMap, if (folded) tSheetWF else tSheetW)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        frameNo++
        if (byWheels) learner.record(frameNo, tPic, wheelAlong)
        var kindNow = if (paused || carry) 2 else 1
        var slot = -1
        if (measureNow) for (i in pbo.indices) if (asked[i] == 0) { slot = i; break }
        if (!measureNow) { /* nothing asked for this picture */ } else if (slot >= 0) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[slot])
            GLES30.glReadPixels(0, 0, n, n, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, 0)
            sync[slot] = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
            // sent off at once: with our screen showing, the screen's own drawing did that a moment later; with no
            // screen (in the background) nothing did, the ground picture came late and was then waited for
            // (work 36-46 ms a picture in the background, the engine thread mostly waiting: 16 Dec 2026)
            GLES20.glFlush()
            asked[slot] = kindNow; seqOf[slot] = frameNo; carry = false
        } else carry = kindNow == 2            // all still on their way: this picture goes unmeasured
        val tq = android.os.SystemClock.elapsedRealtimeNanos()
        msAsk = msAsk * 0.9f + (tq - t0n) / 1e6f * 0.1f
        // ... and the oldest one asked for before, taken if the graphics chip has finished it (it is not waited for,
        // unless it has been on its way for four pictures)
        var kind = 0; var hSeq = 0L
        var old = -1
        for (i in pbo.indices) if (asked[i] != 0 && seqOf[i] < frameNo && (old < 0 || seqOf[i] < seqOf[old])) old = i
        if (old >= 0) {
            val wait = if (frameNo - seqOf[old] >= 4) 30_000_000L else 0L
            val r = if (sync[old] == 0L) GLES30.GL_ALREADY_SIGNALED else GLES30.glClientWaitSync(sync[old], GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, wait)
            if (r == GLES30.GL_ALREADY_SIGNALED || r == GLES30.GL_CONDITION_SATISFIED || r == GLES30.GL_WAIT_FAILED) {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[old])
                val bb = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, n * n * 4, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
                if (bb != null) { bb.position(0); bb.get(bytes); kind = asked[old]; hSeq = seqOf[old] }
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                if (sync[old] != 0L) GLES30.glDeleteSync(sync[old])
                sync[old] = 0L; asked[old] = 0
            }
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        val t1 = android.os.SystemClock.elapsedRealtimeNanos()
        msSheet = msSheet * 0.9f + (t1 - t0n) / 1e6f * 0.1f
        if (kind != 0) {
            if (kind == 2 || kept != null) {
                // the two rare cases are settled here and now: a kept memory to try, the first picture after a pause
                idle(); applyDone()
                gap = (hSeq - lastSeq).coerceIn(1, 8).toInt(); lastSeq = hSeq; measuredSeq = hSeq
                if (!measure(kind == 2)) return
                waitCheck = false; sure = true
            } else if (job?.isDone != false) {
                val t = bytes; bytes = wbytes; wbytes = t
                val g = (hSeq - lastSeq).coerceIn(1, 8).toInt(); lastSeq = hSeq
                val buf = wbytes; val sq = hSeq
                job = worker.submit {
                    val ts = android.os.SystemClock.elapsedRealtimeNanos()
                    try { val mv = ego.step(buf); done = Done(mv.copyOf(), ego.agree, sq, g) } catch (e: Throwable) { L.e("movement", e) }
                    msMeasure = msMeasure * 0.9f + (android.os.SystemClock.elapsedRealtimeNanos() - ts) / 1e6f * 0.1f
                }
            }                                  // else the one before is still being measured: this one is passed over
        }
        val t2 = android.os.SystemClock.elapsedRealtimeNanos()
        msEgo = msEgo * 0.9f + (t2 - t1) / 1e6f * 0.1f
        // Where the car is taken to be for the picture in hand: the measured place, moved on as at the picture before.
        // Nothing is painted while that is not known: before the first measurement, and for the first picture after
        // a pause (its own measurement says whether the ground is still the same).
        if (paused) { sure = false; waitCheck = true }
        var px = posX; var pz = posZ; var ph = heading
        if (!byWheels) for (k in 0 until (frameNo - measuredSeq).coerceIn(0, 4).toInt()) {
            val c = Math.cos(ph); val s = Math.sin(ph)
            px += c * vel[0] - s * vel[1]; pz += s * vel[0] + c * vel[1]; ph += vel[2]
        }
        pose[0] = px.toFloat(); pose[1] = pz.toFloat(); pose[2] = Math.cos(ph).toFloat(); pose[3] = Math.sin(ph).toFloat()
        if (!sure) { covered = 0f; return }
        // The body sways when the speed changes (nose down braking, up pulling away) and rocks back after a stop: the
        // cameras tilt with it and the ground in the picture moves, so nothing is painted then (18 Dec 2026, the owner:
        // "the shock absorbers acting while left right turn, also when I press the brake pedal, stop and go").
        if (byWheels && w != null) {
            val a = w.accel(now)
            val held = now < holdUntil
            if (Math.abs(a) > SWAY_ACCEL) { if (now >= holdUntil) swayHolds++; holdUntil = maxOf(holdUntil, now + SWAY_AFTER_MS) }
            val kmh = w.kmh
            if (lastKmh > 0.3f && kmh == 0f) { if (now >= holdUntil) swayHolds++; holdUntil = maxOf(holdUntil, now + STOP_ROCK_MS) }
            lastKmh = kmh
            // The speed values tell of a sway a little after it began: pictures still waiting from just before are
            // dropped with it (painting at the settled place lets that be done; painted at once they were already in).
            if (!held && now < holdUntil) dropWaiting(now - SWAY_BEFORE_MS)
        }
        val settled = bySettled && byWheels && w != null
        if (byWheels && w != null) while (true) { L.i("ground memory: " + (w.takeNote() ?: break)) }
        if (settled) paintSettled(now)
        // which way the car rolls has not been shown yet (WheelOdo): nothing is painted at a place that may be taken back
        else if (byWheels && w != null && w.directionOpen) return
        if (now < holdUntil) return             // the body is swaying: what is seen now is not ground to keep
        val swinging = now < swingUntil
        if (swinging && okSwing == 0) return
        // (twice a second: the share known under the body, and the colours for `fillGain`)
        if (++coverTurn >= 12) { coverTurn = 0; cover() }
        if (!coverWanted) covered = 0f
        // 2. what is seen now, painted into the large picture at its true place: at every second picture. The ground
        // stays in sight for metres before it goes under the car, so nothing is missed, and the painting is the
        // part that weighed on the graphics chip (3D view 17-22 pictures a second with it, 25 without: 16 Dec 2026).
        paintTurn = !paintTurn
        if (!paintTurn) return
        if (stillSince != 0L && !swinging) stillPaints++
        // first the bird view as a picture of its own ...
        val bird = freeSlot(); lastBird = bird
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, slotFbo[bird]); GLES20.glViewport(0, 0, pack.birdW, pack.birdH)
        common(oes, texM, active, gain, true, birdMap, birdW)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pGround, "uPaint"), 2f)
        // a turned front tyre is not ground: its points count as not seen (see BirdRenderer.tyre)
        if (birdTyre != 0 && tyre != null) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE3); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, birdTyre)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(pGround, "uTyreOn"), tyre[0], tyre[1])
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        // ... then that picture laid into the large one: when its place is settled, or at once at the place carried on
        slotSwing[bird] = swinging
        if (settled) { slotT[bird] = tPic; slotEpoch[bird] = epoch; slotUsed[bird] = true; paintSettled(now) }
        else lay(bird, pose, swinging)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        msPaint = msPaint * 0.9f + (android.os.SystemClock.elapsedRealtimeNanos() - t2) / 1e6f * 0.1f
    }

    /**
     * A look at the ground as the cameras show it now, put by for the next fold or unfold: called for every picture
     * while the mirrors are at rest and known to be as taken (`mirrorsFolded`, with that state's tables), taken every
     * GLIMPSE_MS (also while the memory rests: one small picture drawn). Only while the wheels tell where the car is.
     * Drawing thread.
     */
    fun glimpse(oes: Int, texM: FloatArray, active: FloatArray, gain: FloatArray, birdMap: Int, birdW: Int, birdTyre: Int, tyre: FloatArray?, mirrorsFolded: Boolean) {
        if (!ready || pStrip == 0 || tooFast || !sure || !byWheels || folded != mirrorsFolded) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (glimpseMark[glimpseNew] == marks && now - glimpseAt[glimpseNew] < GLIMPSE_MS) return
        val i = 1 - glimpseNew
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, glimpseFbo[i]); GLES20.glViewport(0, 0, pack.birdW, pack.birdH)
        common(oes, texM, active, gain, true, birdMap, birdW)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pGround, "uPaint"), 2f)
        if (birdTyre != 0 && tyre != null) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE3); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, birdTyre)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(pGround, "uTyreOn"), tyre[0], tyre[1])
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        glimpseAt[i] = now; glimpseMark[i] = marks; glimpseNew = i; glimpseFolded[i] = mirrorsFolded
        glimpsePlace[i][0] = posX; glimpsePlace[i][1] = posZ; glimpsePlace[i][2] = heading
    }

    /**
     * The mirrors begin to fold: the newest look taken before `before` (elapsedRealtime; a moment ahead of the wire's
     * word, which comes 0.05-0.15 s after the side pictures begin to move) is laid into the large picture where the
     * folded cameras will see nothing and the memory holds nothing of its own. `seenFolded`: the folded bird view's
     * weight table (seen where its alpha is set). Returns how old the look was (ms), or -1 if there was none to use.
     * Drawing thread.
     */
    fun fillBeside(before: Long, seenFolded: Int): Long {
        if (seenFolded == 0) return -1
        val i = lookBefore(before, false)
        if (i < 0) return -1
        val g = glimpsePlace[i]
        val at = floatArrayOf(g[0].toFloat(), g[1].toFloat(), Math.cos(g[2]).toFloat(), Math.sin(g[2]).toFloat())
        // only the large picture's part round the car is touched (the bird view reaches `ext` mm from the car's middle)
        val reach = Math.ceil(Math.hypot(maxOf(pack.ext[0], pack.ext[1]), pack.ext[2]) / pack.mmPerPx).toInt() + 4
        val cx = ((g[1] / half * 0.5 + 0.5) * size).toInt(); val cy = ((g[0] / half * 0.5 + 0.5) * size).toInt()
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST); GLES20.glScissor(cx - reach, cy - reach, 2 * reach, 2 * reach)
        GLES20.glViewport(0, 0, size, size)
        GLES20.glEnableVertexAttribArray(0); quad.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        try {
            // 1. the memory there as it is, set aside in the other large picture (free until the picture next slides):
            //    a picture cannot be read while it is drawn into
            val aside = 1 - cur
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[aside])
            GLES20.glUseProgram(pCopy)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[cur])
            GLES20.glUniform1i(GLES20.glGetUniformLocation(pCopy, "uFrom"), 1)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(pCopy, "uShift"), 0f, 0f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            // 2. the look laid in where that copy is empty
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[cur])
            GLES20.glUseProgram(pStrip)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, glimpseTex[i])
            GLES20.glUniform1i(GLES20.glGetUniformLocation(pStrip, "uBird"), 1)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[aside])
            GLES20.glUniform1i(GLES20.glGetUniformLocation(pStrip, "uWas"), 2)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE3); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, seenFolded)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(pStrip, "uSeenF"), 3)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(pStrip, "uPx"), 1f / pack.birdW, 1f / pack.birdH)
            GLES20.glUniform4fv(GLES20.glGetUniformLocation(pStrip, "uPose"), 1, at, 0)
            GLES20.glUniform3f(GLES20.glGetUniformLocation(pStrip, "uExt"), pack.ext[0].toFloat(), pack.ext[1].toFloat(), pack.ext[2].toFloat())
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pStrip, "uHalf"), half)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        } finally {
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        }
        return before - glimpseAt[i]
    }

    /** The newest look taken before `before` (elapsedRealtime) with the mirrors as `wasFolded`: its number, or -1 if there is none to use. */
    fun lookBefore(before: Long, wasFolded: Boolean): Int {
        if (!ready || pStrip == 0 || tooFast || !sure) return -1
        var i = -1
        for (k in 0..1) if (glimpseMark[k] == marks && glimpseFolded[k] == wasFolded && glimpseAt[k] in (before - GLIMPSE_OLD_MS)..before && (i < 0 || glimpseAt[k] > glimpseAt[i])) i = k
        return i
    }

    /** Look `i` as a picture: the bird view on its table's points, seen where its alpha is set (unseen: the blank's grey). */
    fun lookTexture(i: Int) = glimpseTex[i]

    /**
     * Where a point beside the car now lay in look `i`: `out` takes cos and sin of the car's turn since and how far
     * it has come (mm, forward and to the right, along the car as it stood at the look), so that
     * x' = cos x - sin z + forward, z' = sin x + cos z + right. False when that is no longer known (the memory was
     * emptied since, or the wheels are not heard).
     */
    fun sinceLook(i: Int, out: FloatArray): Boolean {
        if (i !in 0..1 || !ready || tooFast || !sure || !byWheels || glimpseMark[i] != marks) return false
        val g = glimpsePlace[i]; val c = Math.cos(g[2]); val s = Math.sin(g[2])
        val dx = pose[0] - g[0]; val dz = pose[1] - g[1]
        out[0] = (pose[2] * c + pose[3] * s).toFloat(); out[1] = (pose[3] * c - pose[2] * s).toFloat()
        out[2] = (c * dx + s * dz).toFloat(); out[3] = (-s * dx + c * dz).toFloat()
        return true
    }

    /** The first picture place not waiting; if all are, the oldest is given up. */
    private fun freeSlot(): Int {
        var old = -1
        for (i in 0 until SLOTS) { if (!slotUsed[i]) return i; if (old < 0 || slotT[i] < slotT[old]) old = i }
        slotUsed[old] = false; settledDropped++
        return old
    }

    /** Pictures waiting to be painted are given up: all, or those taken from `from` (elapsedRealtime ms) on. */
    private fun dropWaiting(from: Long = Long.MIN_VALUE) {
        if (from == Long.MIN_VALUE) epoch++
        for (i in 0 until SLOTS) if (slotUsed[i] && slotT[i] >= from.toDouble()) { slotUsed[i] = false; settledDropped++ }
    }

    /**
     * Paints the waiting pictures whose place is now settled (WheelOdo.surePose), oldest first. The wheels' values
     * reach the stereo about 0.2 s after the moment they tell of; a place for "now" carries the last of them on, and is
     * put right when the next arrive. Painted at such places, each picture lay a little off the one before (by 3 cm on
     * average, up to 14 at a stop or pull-away, on the arrival of 18 Dec 2026: WheelOdoSureTest), and where they
     * met the ground showed doubled edges and steps. Painted 0.2 s later at the settled place, none of it is guessed.
     *
     * The settled place is in the wheels' own reckoning; it is brought onto the large picture through the last movement
     * the memory took (`lastMoved` belongs to the memory's place now, `posX`..`heading`).
     */
    private fun paintSettled(now: Long) {
        val w = wheels ?: return
        if (movedEpoch != epoch) return
        val p = w.lastMoved() ?: return
        val until = w.sureUntil
        while (true) {
            var i = -1
            for (k in 0 until SLOTS) if (slotUsed[k] && (i < 0 || slotT[k] < slotT[i])) i = k
            if (i < 0) return
            if (slotEpoch[i] != epoch || now - slotT[i] > 2000.0) { slotUsed[i] = false; settledDropped++; continue }
            if (until.isNaN() || slotT[i] > until) return               // not yet settled (and none after it is)
            val q = w.surePose(slotT[i])
            if (q == null) { slotUsed[i] = false; settledDropped++; continue }
            // from the memory's place now to the picture's: the same steps as `advance`, without taking them
            val dx = q[0] - p[0]; val dz = q[1] - p[1]; val c0 = Math.cos(p[2]); val s0 = Math.sin(p[2])
            val fwd = c0 * dx + s0 * dz; val right = -s0 * dx + c0 * dz
            val c = Math.cos(heading); val s = Math.sin(heading); val h = heading + (q[2] - p[2])
            pAt[0] = (posX + c * fwd - s * right).toFloat(); pAt[1] = (posZ + s * fwd + c * right).toFloat()
            pAt[2] = Math.cos(h).toFloat(); pAt[3] = Math.sin(h).toFloat()
            lay(i, pAt, slotSwing[i])
            slotUsed[i] = false; settledPainted++
            settledWaitMs = settledWaitMs * 0.95f + (now - slotT[i]).toFloat() * 0.05f
        }
    }
    private val pAt = FloatArray(4)

    /** Lays the bird view's picture in `slot` into the large picture with the car at `at` (x, z, cos, sin). */
    private fun lay(slot: Int, at: FloatArray, swing: Boolean = false) {
        if (swing && okSwing == 0) return
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, slotTex[slot])
        // (while the mirrors swing the coarse brightness is left alone: the side cameras' share of the picture is not ground)
        if (keepLit) { GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D); if (!swing) lit(at) }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[cur]); GLES20.glViewport(0, 0, size, size)
        GLES20.glUseProgram(pPut)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, slotTex[slot])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pPut, "uBird"), 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bestTex[cur])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pPut, "uBest"), 2)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pPut, "uDarker"), if (keepLit) DARKER else 0f)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pPut, "uPx"), 2.5f / pack.birdW, 2.5f / pack.birdH)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (swing) okSwing else if (folded && okTexF != 0) okTexF else okTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pPut, "uOk"), 3)
        val edgePx = edgeMm / pack.mmPerPx.toFloat()
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pPut, "uEdge"), edgePx / pack.birdW, edgePx / pack.birdH)
        GLES20.glUniform4fv(GLES20.glGetUniformLocation(pPut, "uPose"), 1, at, 0)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(pPut, "uExt"), pack.ext[0].toFloat(), pack.ext[1].toFloat(), pack.ext[2].toFloat())
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pPut, "uHalf"), half)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(pPut, "uReach"), (pack.carLength / 2).toFloat(), (pack.carWidth / 2).toFloat(), reachMm)
        GLES20.glEnableVertexAttribArray(0); quad.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    /**
     * The coarse pictures brought up to date with the bird view's picture just drawn (bound on place 1, its smaller
     * copies made): the best fades with the distance driven, `steady` takes a little of the look of now, and the
     * best takes whatever of `steady` is brighter.
     */
    private fun lit(at: FloatArray) {
        GLES20.glViewport(0, 0, light, light)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glEnableVertexAttribArray(0); quad.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        // fading, in steps large enough to count in a picture of 256 levels
        if (forgetMm >= 400f) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bestFbo[cur])
            GLES20.glUseProgram(pFlat)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(pFlat, "uFrom"), 2)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uUse"), 0f)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uValue"), Math.exp(-forgetMm / FORGET_MM.toDouble()).toFloat())
            GLES20.glBlendFunc(GLES20.GL_ZERO, GLES20.GL_SRC_COLOR)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            forgetMm = 0f
        }
        // the look of now into `steady`
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, steadyFbo[cur])
        GLES20.glUseProgram(pLight)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pLight, "uBird"), 1)
        GLES20.glUniform4fv(GLES20.glGetUniformLocation(pLight, "uPose"), 1, at, 0)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(pLight, "uExt"), pack.ext[0].toFloat(), pack.ext[1].toFloat(), pack.ext[2].toFloat())
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pLight, "uHalf"), half)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(pLight, "uNear"), (pack.carLength / 2).toFloat(), (pack.carWidth / 2).toFloat(), NEAR_MM)
        GLES20.glBlendColor(0f, 0f, 0f, STEADY); GLES20.glBlendFunc(GLES20.GL_CONSTANT_ALPHA, GLES20.GL_ONE_MINUS_CONSTANT_ALPHA)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        // the best takes what is brighter
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, bestFbo[cur])
        GLES20.glUseProgram(pFlat)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, steadyTex[cur])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pFlat, "uFrom"), 2)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pFlat, "uUse"), 1f)
        GLES30.glBlendEquation(GLES30.GL_MAX)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBlendEquation(GLES20.GL_FUNC_ADD)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
    }

    /**
     * The movement up to the ground picture in `bytes`, added to the car's place. `afterPause`: this is the first
     * picture after a pause. Returns false when the memory was emptied.
     */
    private fun measure(afterPause: Boolean): Boolean {
        // A memory kept from before the switch-off, tried once against the first picture: if the ground around the
        // car is the ground it was kept on (and the car has at most settled a little), it is taken back; else not.
        val kp = kept
        kept = null
        var back = false
        if (kp != null) {
            ego.startFrom(kp.sheet)
            val m0 = ego.step(bytes, 12)
            val f = ego.fit(kp.sheet, m0)
            val shift = Math.hypot(m0[0].toDouble(), m0[1].toDouble())
            if (f >= 0.5f && shift <= 150.0 && Math.abs(m0[2]) <= 0.026f) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE6); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[cur])
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, size / 2 - patchSize / 2, size / 2 - patchSize / 2, patchSize, patchSize, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, kp.patch)
                val err = GLES20.glGetError()
                if (err != 0) L.i("ground memory: putting the kept patch back gave GL error 0x${Integer.toHexString(err)}")
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                posX = kp.offX; posZ = kp.offZ; heading = kp.heading
                tookBack = true; back = true
                L.i("ground memory: taken back from before (fit %.2f, the car %.0f mm from where it was%s)".format(f, shift, if (keptTries > 0) ", at picture ${keptTries + 1}" else ""))
            } else if (++keptTries < 5) {
                // Not at the first picture: tried again on the next ones. The very first pictures after a start are
                // not always good ones (on the virtual device the same spot gave fit 0.86, 0.68, 0.52 and once 0.44
                // on the first picture alone, 16 Dec 2026). Nothing is painted meanwhile.
                if (f > keptBest) keptBest = f
                kept = kp
                ego.reset()
                return false
            } else {
                L.i("ground memory: not taken back (fit %.2f at best in %d pictures, last %.0f mm, %.2f deg): this is not the ground it was kept on".format(Math.max(f, keptBest), keptTries, shift, Math.toDegrees(m0[2].toDouble())))
                ego.reset()
            }
        }
        var mv = ego.last
        var steady = true                      // is `mv` the movement of one picture (and so a guess for the next)?
        if (kp != null) { steady = false; if (!back) mv = ego.step(bytes) }
        else if (afterPause) {
            val before = ego.newest()
            val m1 = ego.step(bytes, 12)
            val f = ego.fit(before, m1)
            if (f < 0.5f || Math.hypot(m1[0].toDouble(), m1[1].toDouble()) > 150.0) {
                L.i("ground memory: emptied after a pause (fit %.2f): the ground is not where it was".format(f))
                reset(); return false
            }
            mv = m1; steady = false
        } else mv = ego.step(bytes)
        return apply(mv, ego.agree, steady, back)
    }

    /** Counts how much of the ground under the body is remembered (see `covered`). A little inside the body's edge. */
    private fun cover() {
        if (pCover == 0 || coverFbo[0] == 0 || coverPbo[0] == 0) return
        // The answer asked for half a second ago is taken now, and the next one asked for: read back at once, the
        // few points held up the graphics chip for 31 ms every time (measured on the stereo, 17 Dec 2026).
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, coverPbo[0])
        if (coverAsked) {
            val bb = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, COVER_W * COVER_H * 4, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
            if (bb != null) {
                var known = 0; var fresh = 0; val sum = DoubleArray(3)
                for (i in 0 until COVER_W * COVER_H) {
                    val a = bb.get(i * 4 + 3).toInt() and 255
                    if (a > 100) known++
                    if (a > 230) { fresh++; for (k in 0..2) sum[k] += (bb.get(i * 4 + k).toInt() and 255).toDouble() }
                }
                covered = known.toFloat() / (COVER_W * COVER_H)
                fillSeen = if (fresh >= 20) DoubleArray(3) { sum[it] / fresh } else null
            }
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
        }
        ring()
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, coverPbo[0])
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, coverFbo[0]); GLES20.glViewport(0, 0, COVER_W, COVER_H)
        GLES20.glUseProgram(pCover)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pCover, "uLive"), 0f)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[cur])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pCover, "uGround"), 1)
        GLES20.glUniform4fv(GLES20.glGetUniformLocation(pCover, "uPose"), 1, pose, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pCover, "uHalf"), half)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pCover, "uBox"), (pack.carLength / 2 - 150).toFloat(), (pack.carWidth / 2 - 150).toFloat())
        GLES20.glEnableVertexAttribArray(0); quad.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glReadPixels(0, 0, COVER_W, COVER_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, 0)
        coverAsked = true
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    /**
     * The remembered ground's colour evened to the live ground round the car (the owner, 18 Dec 2026: "fix the fill's
     * colour against the live paving"). A piece of ground's last look before it goes under the car is from right at the
     * body, where it lies in the car's shadow, or at least under the body's cover from the sky, and the cameras' colours
     * differ (the left one bluer, the right and front ones yellower): the fill was a quarter darker than the paving
     * beside it, and of another tint (screenshots of 18 Dec 2026). So: the remembered ground under the body
     * (`fillSeen`, from `cover`) against the live ground 60-300 mm outside the unseen box on all sides (here), one gain
     * a colour, evened over a few seconds and kept within FILL_GAIN_MIN..MAX.
     */
    @Volatile var fillGain = floatArrayOf(1f, 1f, 1f); private set
    private var fillSeen: DoubleArray? = null
    private val ringTex = IntArray(1); private val ringFbo = IntArray(1); private val ringPbo = IntArray(1); private var ringAsked = false
    private var ringUse = BooleanArray(0)
    private var lastBird = -1                  // the picture place of the bird view's last picture

    /** Which points of the ring target lie outside the unseen box (by 60-300 mm), where a camera sees the ground. */
    private fun ringPoints(): BooleanArray {
        val fit = pack.carFit(false) ?: return BooleanArray(RING_W * RING_H)
        val hx = pack.carLength / 2 * fit[2]; val hz = pack.carWidth / 2 * fit[3]
        val bx = pack.carLength / 2 + RING_OUT; val bz = pack.carWidth / 2 + RING_OUT
        return BooleanArray(RING_W * RING_H) { i ->
            val c = i % RING_W; val r = i / RING_W
            val x = ((r + 0.5) / RING_H * 2 - 1) * bx; val z = ((c + 0.5) / RING_W * 2 - 1) * bz
            val dx = Math.abs(x - fit[0]) - hx; val dz = Math.abs(z - fit[1]) - hz
            val out = Math.max(dx, dz)
            out >= 60.0 && dx <= RING_OUT && dz <= RING_OUT
        }
    }

    /** The live ground round the car from the bird view's last picture; with the remembered ground's, the gains. */
    private fun ring() {
        if (ringFbo[0] == 0 || ringPbo[0] == 0 || lastBird < 0) return
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, ringPbo[0])
        if (ringAsked) {
            val bb = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, RING_W * RING_H * 4, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
            val fs = fillSeen
            if (bb != null && fs != null && !folded) {
                var n = 0; val sum = DoubleArray(3)
                for (i in 0 until RING_W * RING_H) if (i < ringUse.size && ringUse[i] && (bb.get(i * 4 + 3).toInt() and 255) > 250) {
                    n++; for (k in 0..2) sum[k] += (bb.get(i * 4 + k).toInt() and 255).toDouble()
                }
                if (n >= 20) {
                    val g = fillGain.copyOf()
                    for (k in 0..2) {
                        val want = (sum[k] / n / Math.max(fs[k], 8.0)).toFloat().coerceIn(FILL_GAIN_MIN, FILL_GAIN_MAX)
                        g[k] += (want - g[k]) * 0.25f
                    }
                    fillGain = g
                }
            }
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ringFbo[0]); GLES20.glViewport(0, 0, RING_W, RING_H)
        GLES20.glUseProgram(pCover)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(pCover, "uLive"), 1f)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, slotTex[lastBird])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pCover, "uBird"), 2)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(pCover, "uExt"), pack.ext[0].toFloat(), pack.ext[1].toFloat(), pack.ext[2].toFloat())
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pCover, "uBox"), (pack.carLength / 2 + RING_OUT).toFloat(), (pack.carWidth / 2 + RING_OUT).toFloat())
        GLES20.glEnableVertexAttribArray(0); quad.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glReadPixels(0, 0, RING_W, RING_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, 0)
        ringAsked = true
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
    }

    private fun idle() { try { job?.get() } catch (_: Exception) {}; job = null }

    /** A finished measurement from the measuring thread, added to the car's place. */
    private fun applyDone() {
        val d = done ?: return
        done = null
        gap = d.gap; measuredSeq = d.seq
        if (apply(d.mv, d.agree, true, false) && !waitCheck) sure = true
    }

    /** Adds a measured movement to the car's place. Returns false when the memory was emptied instead. */
    private fun apply(mv: FloatArray, agreed: Float, steady: Boolean, back: Boolean): Boolean {
        agree = agreed
        val whole = Math.hypot(mv[0].toDouble(), mv[1].toDouble()).toFloat()
        // how many measurements in a row have shown a standing car (under 1.5 mm a picture, the pictures agreeing)
        standing = if (steady && whole / gap < 1.5f && agreed >= 0.97f) standing + 1 else 0
        measured++
        if (byWheels) {
            // the wheels move the memory (see `step`): the pictures' measurement is kept as a second opinion only
            if (!steady) ego.last.fill(0f)
            // ... but on one thing it is heard. The wheels' speeds do not say which way they turn; that comes from the
            // gear, and the gear's message can be seconds late (17 Dec 2026: the memory rolled forwards for
            // three seconds while the car rolled back). Forwards from backwards the pictures can tell, whatever the
            // ground: six measurements in a row the other way, both sides clearly moving, and the direction is turned round.
            val pic = mv[0] / gap
            // Not while the mirrors swing, nor for the measurements still on their way just after: the side cameras'
            // pictures then move by themselves. (20 Dec 2026, unfolding while reversing: a second into the swing the
            // pictures "showed the car rolling forwards", the memory was turned round and ran the wrong way for a
            // second, until the swing was over; the ground under the car lay in three pieces that did not join.)
            if (android.os.SystemClock.elapsedRealtime() < swingUntil + SWING_AFTER_MS) { against = 0; along = 0; return true }
            if (steady && agreed >= 0.85f && Math.abs(pic) > 3f) learner.measure(measuredSeq - gap, measuredSeq, mv[0].toDouble())
            if (steady && Math.abs(pic) > 8f && Math.abs(wheelFwd) > 8.0) {
                against = if (agreed >= 0.5f && (pic > 0f) != (wheelFwd > 0.0)) against + 1 else 0
                along = if (agreed >= 0.5f && (pic > 0f) == (wheelFwd > 0.0)) along + 1 else 0
                if (against >= 6 || along >= 6) {
                    val w = wheels
                    // (also when they agree: a roll whose direction nothing has shown yet is settled by it, see WheelOdo)
                    if (w != null && w.picturesShow(android.os.SystemClock.elapsedRealtime(), pic > 0f) && against >= 6)
                        L.i("ground memory: the pictures show the car rolling %s while the gear last told the other way: taken as %s%s".format(if (pic > 0f) "forwards" else "backwards", if (w.reversing) "reverse" else "forwards", if (w.watchDirection) "" else " from now"))
                    against = 0; along = 0
                }
            }
            return true
        }
        moved = if (steady) whole / gap else whole       // for one picture
        if (steady) { vel[0] = mv[0] / gap; vel[1] = mv[1] / gap; vel[2] = mv[2] / gap } else { vel.fill(0f); ego.last.fill(0f) }
        // Not to be trusted for long: pictures that do not fit one another, or a speed at which the paving's repeat
        // could fool the measurement (130 mm a picture is about 12 km/h). Then forget, and start again when it settles.
        doubts = if (!back && (agree < 0.35f || moved > 130f)) doubts + 1 else 0
        if (doubts == 12) { L.i("ground memory: emptied (agreement %.2f, %.0f mm a picture)".format(agree, moved)); reset(); return false }
        advance(mv[0].toDouble(), mv[1].toDouble(), mv[2].toDouble(), !back)
        return true
    }

    /** The car has moved on: forward and to the right (mm, along the car as it stood) and turned to the right (rad). */
    private fun advance(fwd: Double, right: Double, turn: Double, count: Boolean) {
        val c = Math.cos(heading); val s = Math.sin(heading)
        posX += c * fwd - s * right; posZ += s * fwd + c * right
        heading += turn
        if (count) { val whole = Math.hypot(fwd, right).toFloat(); travelled += whole; forgetMm += whole }
        // keep the car near the middle of the large picture: slide the picture by whole points when it has gone far
        if (Math.abs(posX) > half - 9000 || Math.abs(posZ) > half - 9000) {
            val k = pack.mmPerPx
            // by whole points of the coarse pictures, which slide with it
            val sx = Math.round(posX / k / COARSE) * COARSE; val sz = Math.round(posZ / k / COARSE) * COARSE
            val to = 1 - cur
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glUseProgram(pCopy)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(pCopy, "uFrom"), 1)
            GLES20.glUniform2f(GLES20.glGetUniformLocation(pCopy, "uShift"), sz.toFloat() / size, sx.toFloat() / size)
            GLES20.glEnableVertexAttribArray(0); quad.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            for ((from, into, points) in listOf(Triple(tex[cur], fbo[to], size), Triple(steadyTex[cur], steadyFbo[to], light), Triple(bestTex[cur], bestFbo[to], light))) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, into); GLES20.glViewport(0, 0, points, points)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, from)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR); GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            }
            cur = to
            posX -= sx * k; posZ -= sz * k
            for (g in glimpsePlace) { g[0] -= sx * k; g[1] -= sz * k }      // the looks put by slide with the picture
        }
    }

    companion object {
        /** Ground farther than this from the car's body is not kept (mm): see the painting shader. */
        const val PAINT_REACH_MM = 1500f
        /** No painting this near the edge of what the cameras see (4 points of the bird view): see the painting shader. */
        const val EDGE_MM = 60f
        /** Ground seen by a side camera is painted only this far from the body (its shadow and sill beside it): see PaintMask. */
        const val SIDE_EDGE_MM = 300f
        /** A picture older than this by its camera time is taken as of now (a clock that is not the camera's). */
        const val MAX_AGE_MS = 250L
        /** Speed changing faster than this (mm/s2) pauses the painting, and for SWAY_AFTER_MS after. */
        const val SWAY_ACCEL = 600.0
        const val SWAY_AFTER_MS = 400L
        /** After the car comes to a stop the body rocks back: no painting for this long. */
        const val STOP_ROCK_MS = 800L
        /** When a sway pause begins, pictures waiting from this long before are dropped too. */
        const val SWAY_BEFORE_MS = 150L
        /** Bird view pictures that can wait for their settled place (every second picture is painted: 0.2 s is 3 of them). */
        const val SLOTS = 8
        /** After the mirrors have swung the pictures' word on the car's direction is not heard for this long yet (measurements under way). */
        const val SWING_AFTER_MS = 500L
        /** A look at the ground beside the car is put by this often while the mirrors are out (see `glimpse`). */
        const val GLIMPSE_MS = 400L
        /** A look older than this is not laid in at a fold. */
        const val GLIMPSE_OLD_MS = 3000L
        /** The look laid in at a fold is from at least this long before the wire's word (the side pictures move 0.05-0.15 s before it). */
        const val GLIMPSE_LEAD_MS = 300L
        const val COVER_W = 8; const val COVER_H = 16      // points of the body's box looked up for `covered`
        const val RING_W = 16; const val RING_H = 32       // points round the body looked up for the live ground's colour
        const val RING_OUT = 300.0                         // mm outside the unseen box that count as "beside the car"
        const val FILL_GAIN_MIN = 0.8f; const val FILL_GAIN_MAX = 1.8f
        // as in sim/shadow_even.py, where they were tried
        const val COARSE = 8                   // points of the large picture to one of the coarse ones (120 mm)
        const val DARKER = 2.0f                // a look this many times darker than the best is not painted
        const val NEAR_MM = 2500f              // only a look from this close to the car's body counts for the best
        const val STEADY = 0.12f               // how much of the look of now goes into `steady` at one painting
        const val FORGET_MM = 8000f            // the best fades over about this much driving
    }
}
