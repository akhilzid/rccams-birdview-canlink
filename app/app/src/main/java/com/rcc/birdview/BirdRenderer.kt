package com.rcc.birdview

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.SystemClock
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Draws the screen from the four-camera picture: bird view on the left and one camera's view on the right,
 * both looked up through the simulator's tables; or the plain four-camera picture.
 */
class BirdRenderer(private val pack: Pack?, private val recorder: Recorder?, private val onTexture: (SurfaceTexture) -> Unit) {
    /** Called (from the pictures' own thread) when a new camera picture has arrived: the engine then runs `update` and the drawing. */
    @Volatile var requestRender: () -> Unit = {}
    @Volatile var record = false               // keep a recording going while pictures arrive
    /**
     * The recording's pace follows what happens (the owner's wish, 17 Dec 2026). Every picture while the car rolls,
     * for half a minute after it has stopped (it cools off first), with a door open, and whenever the cameras'
     * pictures themselves show something moving (somebody passing, something hitting the car), and for ten seconds
     * after. Else one picture in four. Without the car's wheels to go by, the pictures alone decide.
     */
    @Volatile var recordSlowly = true
    @Volatile var recSlow = false; private set
    /** When the cameras' pictures last showed movement, and how much of the small picture changed at the last look (0 to 1). */
    @Volatile var motionAt = 0L; private set
    @Volatile var motionShare = 0f; private set
    private var pMotion = 0; private val motionTex = IntArray(1); private val motionFbo = IntArray(1); private val motionPbo = IntArray(1)
    private var motionAsked = false; private var motionHas = false; private val motionPrev = ByteArray(MOTION_W * MOTION_H); private var sinceMotion = 0
    private var rolledAt = 0L; private var slowTurn = 0
    private var encSurface: android.opengl.EGLSurface? = null
    @Volatile var raw = false                  // show the plain four-camera picture
    @Volatile var viewName = "rear"
    @Volatile var mode3d = false               // the right part shows the 3D view
    val scene: Scene3D? = if (pack != null && pack.has3d) Scene3D(pack) else null
    @Volatile var fps = 0f
    @Volatile var frames = 0L
    @Volatile var drawMs = 0f
    @Volatile var recMs = 0f                   // of that: handing the picture to the recording
    @Volatile var drawnFps = 0f
    private var drawn = 0L; private var drawnCounted = 0L
    @Volatile var sourceW = 0
    @Volatile var sourceH = 0
    @Volatile var capture: File? = null        // set to save the next full-size four-camera picture
    @Volatile var onCaptured: ((File, Boolean, String) -> Unit)? = null
    /** 1 or 0 per camera (front, right, rear, left): 0 while its door or the boot is open and it looks elsewhere. */
    @Volatile var active = floatArrayOf(1f, 1f, 1f, 1f)
    /** How solid the car's picture is in the bird view: 1 solid, less to let the remembered ground show under it. */
    @Volatile var carOpacity = 1f
    /**
     * The car's picture makes way by itself (the owner's idea, 17 Dec 2026): shown while the memory has nothing to
     * show under the car (driving: the memory rests; or it has only just begun), faded out once most of the ground
     * under the body is remembered, so that the ground shows there. Only when the picture is wanted at all.
     */
    @Volatile var carAuto = true
    private var carNow = 1f; private var carAway = false; private var carAt = 0L
    /** How much of the car's picture the bird view shows now (0 to 1): the white outline follows its size (OverlayView). */
    @Volatile var carShownNow = 1f
    private val one3 = floatArrayOf(1f, 1f, 1f)
    private fun carOpacityNow(): Float {
        val want = carOpacity
        val f = fill
        f?.coverWanted = carAuto && want > 0f && fillOn && !raw
        if (!carAuto || want <= 0f || f == null || !fillOn || raw) { carNow = want; carAway = false; return want }
        val c = if (f.ready && !f.tooFast) f.covered else 0f
        // away once 85 % is known, back when less than 55 % is (so that it does not flicker at the edge)
        carAway = if (carAway) c >= 0.55f else c >= 0.85f
        val now = android.os.SystemClock.elapsedRealtime()
        val dt = (now - carAt).coerceIn(0L, 200L) / 1000f; carAt = now
        val to = if (carAway) 0f else want
        carNow += (to - carNow).coerceIn(-2.5f * dt, 2.5f * dt)          // over 0.4 s
        return carNow
    }
    /**
     * The mirrors: 0 = told by the picture (FoldWatch), 1 = taken as out whatever the picture says, 2 = taken as
     * folded. `folded` is what is drawn by now; it changes on the drawing thread only (`setFolded`).
     */
    @Volatile var foldMode = 0
    @Volatile var folded = false; private set
    /**
     * `folded` is known for sure: a wire spoke while the app ran, or the picture said it clearly. Not so while it is
     * only what the wires said before the app started: the mirrors may have been moved while the stereo slept (seen
     * 19 Dec 2026: folded at parking, out again before the stereo woke; the picture put it right 3-4 s after each start).
     */
    @Volatile var foldSure = false; private set
    @Volatile var foldScore = Float.NaN
    private var watch: FoldWatch? = null
    // The charging socket's lid, by the left mirror camera (LidWatch): looked at once a second while the mirrors are
    // out and at rest; open or shut once three looks in a row agree. null: not known (mirrors folded, not this car).
    private var lidWatch: LidWatch? = null; private var sinceLid = 0; private var lidRun = 0
    @Volatile var lidOpen: Boolean? = null; private set
    private var lidLogged = Float.NaN
    @Volatile var lidAt = 0L; private set               // when the lid was last looked at
    private var tBirdMapF = 0; private var tBirdWF = 0; private var tBirdCarF = 0
    private var sinceWatch = 0; private var foldRun = 0
    /** The fold motors' wires (MirrorWires), when the stereo has them; their word is taken at once. */
    @Volatile var wires: MirrorWires? = null
    private var wireSeq = 0; private var wireStop = 0; private var wireFirst = true
    private var wireAt = 0L; private var swung = true          // when the last fold or unfold began; its 3 s are over
    private var keepThrough = false                            // the ground memory is kept through this swing (moved by the wheels)
    /** Night (EngineService): the remembered ground is shown without its colour. */
    @Volatile var night = false
    @Volatile var fillLit = true               // the remembered ground keeps its best-lit look (see GroundFill.keepLit)
    @Volatile var fillOn = true                // fill the ground no camera sees from what was seen a moment ago
    val fill: GroundFill? = if (pack != null && pack.sheetUsable != null) GroundFill(pack) else null
    @Volatile var evenOut = true               // even out the cameras' brightness (GainMeter)
    val meter: GainMeter? = if (pack != null && pack.gainSamples != null) GainMeter(pack) else null
    private val plain = FloatArray(12) { 1f }
    val gain: FloatArray get() = if (evenOut && meter != null) meter.gain else plain
    private var sinceMeasure = 0

    private var texture: SurfaceTexture? = null
    private var oes = 0
    private var pRaw = 0; private var pBird = 0; private var pView = 0
    /**
     * While the mirrors swing (the 3 s after a fold motor's wire speaks) the parts of the screen that the mirror
     * cameras feed stand still, without their colour: in the bird view the ground those two cameras show (the front
     * and rear cameras' ground stays live), and all of the 3D view and of a side view. The picture kept
     * is the screen as it was drawn when the wire spoke, with the tables as they were; front and rear views stay live
     * (the car may be reversing). Before, those 3 s showed the side cameras' pictures sweeping across the ground with
     * tables that fitted neither position (the owner, 19 Dec 2026: "freeze the frame in black and white ... instead of
     * panning camera visuals"). Only with the wires: the picture alone notices a fold after it is over.
     */
    @Volatile var freezeSwing = true
    private var pFrozen = 0; private var tFrozen = 0; private var frozenW = 0; private var frozenH = 0
    private var pSlid = 0; private var slidLook = -1; private var slidTold = false; private val slidRel = FloatArray(4)      // the look shown moved with the car while the mirrors swing (-1: none, the still picture)
    private var freezeUntil = 0L; private var freezeGrab = false
    private var pendingFold: Boolean? = null; private var pendingKeep = false      // a fold told by the wire, taken up one picture later
    private var screenAt = 0L                                                    // when the screen was last drawn
    private var tBirdMap = 0; private var tBirdW = 0; private var tBirdCar = 0; private var tBirdTyre = 0
    /**
     * Which tyre areas are left out now: (1, 0) steering left, (0, 1) steering right, (0, 0) straight. A front tyre
     * turned out of its wheel arch shows in the mirror camera beside the car; left in, the ground memory carried
     * that dark patch under the car on a turn (the owner, 16 Dec 2026).
     */
    @Volatile var tyre = floatArrayOf(0f, 0f)
    private val noTyre = floatArrayOf(0f, 0f)
    private val tView = HashMap<String, Int>()
    private val texM = FloatArray(16)
    private var counted = 0L; private var countedAt = 0L
    private val pending = java.util.concurrent.atomic.AtomicInteger(0)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    private val vs = """
        attribute vec2 aPos; varying vec2 vUV; uniform float uFlip;
        void main() { float v = 0.5 - aPos.y * 0.5; vUV = vec2(aPos.x * 0.5 + 0.5, mix(v, 1.0 - v, uFlip)); gl_Position = vec4(aPos, 0.0, 1.0); }
    """
    private val head = """
        #extension GL_OES_EGL_image_external : require
        precision highp float;
        uniform samplerExternalOES uCam; uniform mat4 uTexM; varying vec2 vUV;
        vec3 cam(vec2 uv) { return texture2D(uCam, (uTexM * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy).rgb; }
    """
    private val fsRaw = head + "void main() { gl_FragColor = vec4(cam(vUV), 1.0); }"
    // a part of the kept screen (uRect: where it begins and how large it is, as shares of the screen), without its colour
    // With uMask the bird view's part: only where a side camera (numbers 1 and 3) has a share of the point, by the
    // tables with the mirrors out and folded alike (the larger share counts: one of the two was drawn before the swing,
    // the other is drawn now); the rest is see-through, so the front and rear cameras' ground stays live.
    private val fsFrozen = head + """
        uniform sampler2D uFrozen; uniform vec4 uRect; uniform lowp sampler2D uWa; uniform lowp sampler2D uWb; uniform float uMask;
        float side(float i) { return (1.0 - min(abs(i - 1.0), 1.0)) + (1.0 - min(abs(i - 3.0), 1.0)); }
        float sideShare(vec4 w) {
            if (w.a <= 0.5) return 0.0;
            float a = floor(w.g * 3.0 + 0.5); float b = floor(w.b * 3.0 + 0.5);
            return w.r * side(a) + (1.0 - w.r) * side(b);
        }
        void main() {
            float g = dot(texture2D(uFrozen, uRect.xy + vUV * uRect.zw).rgb, vec3(0.299, 0.587, 0.114));
            float k = 1.0;
            if (uMask > 0.5) { vec2 t = vec2(vUV.x, 1.0 - vUV.y); k = max(sideShare(texture2D(uWa, t)), sideShare(texture2D(uWb, t))); }
            gl_FragColor = vec4(g, g, g, k);
        }
    """
    // The bird view's part while the mirrors swing and the wheels say how the car moves (the owner, 20 Dec 2026: "what
    // if we move the frozen frame along with the underfill instead of freezing it"): for the side cameras' ground, the
    // look at the ground from just before the swing (GroundFill.glimpse), read where each point lay in it (uRel: cos
    // and sin of the car's turn since, mm come forward and to the right). Without its colour, as the still picture.
    // What the look does not hold: the ground memory if it has it (the blind strip beside the car), else a plain
    // dark grey (ground that has come into the picture since).
    private val fsSlid = head + """
        uniform sampler2D uLook; uniform lowp sampler2D uWa; uniform lowp sampler2D uWb; uniform vec4 uRel; uniform vec3 uExt;
        uniform sampler2D uGround; uniform vec4 uPose; uniform float uHalf; uniform float uFill;
        float side(float i) { return (1.0 - min(abs(i - 1.0), 1.0)) + (1.0 - min(abs(i - 3.0), 1.0)); }
        float sideShare(vec4 w) {
            if (w.a <= 0.5) return 0.0;
            float a = floor(w.g * 3.0 + 0.5); float b = floor(w.b * 3.0 + 0.5);
            return w.r * side(a) + (1.0 - w.r) * side(b);
        }
        void main() {
            vec2 t = vec2(vUV.x, 1.0 - vUV.y);
            float k = max(sideShare(texture2D(uWa, t)), sideShare(texture2D(uWb, t)));
            if (k <= 0.0) discard;
            float x = uExt.x - t.y * (uExt.x + uExt.y); float z = t.x * 2.0 * uExt.z - uExt.z;
            float x1 = uRel.x * x - uRel.y * z + uRel.z; float z1 = uRel.y * x + uRel.x * z + uRel.w;
            vec2 q = vec2((z1 + uExt.z) / (2.0 * uExt.z), (uExt.x - x1) / (uExt.x + uExt.y));
            vec3 c = vec3(0.15);
            vec4 l = (q.x < 0.0 || q.y < 0.0 || q.x > 1.0 || q.y > 1.0) ? vec4(0.0) : texture2D(uLook, q);
            if (l.a >= 0.5) c = clamp((l.rgb - vec3(0.17) * (1.0 - l.a)) / l.a, 0.0, 1.0);
            else if (uFill > 0.5) {
                vec2 st = vec2(uPose.w * x + uPose.z * z + uPose.y, uPose.z * x - uPose.w * z + uPose.x) / (2.0 * uHalf) + 0.5;
                vec4 was = texture2D(uGround, st);
                if (was.a > 0.4) c = was.rgb;
            }
            float g = dot(c, vec3(0.299, 0.587, 0.114));
            gl_FragColor = vec4(g, g, g, k);
        }
    """
    // the whole four-camera picture as a few grey points, each the middle of sixteen: to see whether anything moves
    private val fsMotion = head + """
        uniform vec2 uStep;
        void main() {
            vec3 s = vec3(0.0);
            for (int i = 0; i < 4; i++) for (int j = 0; j < 4; j++) s += cam(vUV + (vec2(float(i), float(j)) - 1.5) * uStep);
            gl_FragColor = vec4(vec3(dot(s / 16.0, vec3(0.299, 0.587, 0.114))), 1.0);
        }
    """
    private val fsBird = head + """
        uniform highp sampler2D uMap; uniform lowp sampler2D uW; uniform lowp sampler2D uCar; uniform vec3 uGain[4]; uniform vec4 uActive;
        uniform lowp sampler2D uTyre; uniform vec2 uTyreOn;
        uniform sampler2D uGround; uniform vec4 uPose; uniform vec3 uExt; uniform float uHalf; uniform float uFill; uniform float uCarOpacity; uniform float uNight; uniform float uCarPre;
        uniform vec3 uFillGain;    // the remembered ground's colour evened to the live ground round the car (GroundFill.fillGain)
        uniform vec4 uCarFit;      // the car's picture laid over the unseen box: where to read it = vUV * zw + xy
        float act(float i) {
            return uActive.x * (1.0 - min(abs(i), 1.0)) + uActive.y * (1.0 - min(abs(i - 1.0), 1.0))
                 + uActive.z * (1.0 - min(abs(i - 2.0), 1.0)) + uActive.w * (1.0 - min(abs(i - 3.0), 1.0));
        }
        vec3 gain(float i) {
            return uGain[0] * (1.0 - min(abs(i), 1.0)) + uGain[1] * (1.0 - min(abs(i - 1.0), 1.0))
                 + uGain[2] * (1.0 - min(abs(i - 2.0), 1.0)) + uGain[3] * (1.0 - min(abs(i - 3.0), 1.0));
        }
        // what the ground memory holds for this point of the bird view (the still ground picture, read at the point's
        // true place by the car's pose on it)
        vec4 remembered() {
            float x = uExt.x - vUV.y * (uExt.x + uExt.y); float z = vUV.x * 2.0 * uExt.z - uExt.z;
            vec2 st = vec2(uPose.w * x + uPose.z * z + uPose.y, uPose.z * x - uPose.w * z + uPose.x) / (2.0 * uHalf) + 0.5;
            return texture2D(uGround, st);
        }
        void main() {
            vec4 m = texture2D(uMap, vUV); vec4 w = texture2D(uW, vUV);
            vec4 c = texture2D(uCar, vUV * uCarFit.zw + uCarFit.xy);
            vec3 g = vec3(0.17);
            // a point that shows a turned front tyre now counts as not seen
            if (w.a > 0.5 && dot(texture2D(uTyre, vUV).rg, uTyreOn) < 0.5) {
                float a = floor(w.g * 3.0 + 0.5); float b = floor(w.b * 3.0 + 0.5);
                // a camera that is out of use gives up its share; where nothing is left, a hatched blank
                float wa = w.r * act(a); float wb = (1.0 - w.r) * act(b);
                float sum = wa + wb;
                if (sum > 0.001) g = (cam(m.xy) * gain(a) * wa + cam(m.zw) * gain(b) * wb) / sum;
                else {
                    // Only a camera on an open door would see this point. The ground as it was just before the door
                    // opened, in black and white so that it is not taken for what is there now (the user's idea,
                    // 16 Dec 2026; a blank told nothing). Where nothing is remembered, the hatched blank as before.
                    g = mod(gl_FragCoord.x + gl_FragCoord.y, 12.0) < 2.4 ? vec3(0.27, 0.26, 0.24) : vec3(0.15, 0.14, 0.13);
                    // Not behind the car with the boot open (the rear camera, number 2): people do reverse like
                    // that, and a picture from before is not to stand where they look.
                    float mine = w.r >= 0.5 ? a : b;
                    if (uFill > 0.5 && abs(mine - 2.0) > 0.5) { vec4 was = remembered(); if (was.a > 0.4) g = vec3(dot(was.rgb, vec3(0.299, 0.587, 0.114))) * 0.8; }
                }
            }
            else if (uFill > 0.5) {
                // ground no camera sees now: what was seen there a moment ago, read from the still ground picture
                // at this point's true place (the car's pose on it), a little darker than live ground
                vec4 was = remembered();
                // at night what was remembered is lit by the car's own lamps, red and bluish: shown without its colour
                if (uNight > 0.5) was.rgb = vec3(dot(was.rgb, vec3(0.299, 0.587, 0.114)));
                // (no longer darker on purpose: it is to look like the paving beside it, 18 Dec 2026)
                if (was.a > 0.9) g = min(was.rgb * uFillGain, vec3(1.0));
                // remembered from before the car was switched off: greyer and darker, until it has been seen again
                else if (was.a > 0.4) { vec3 e = min(was.rgb * uFillGain, vec3(1.0)); g = (0.4 * e + 0.6 * vec3(dot(e, vec3(0.333)))) * 0.72; }
            }
            // the car drawn from its model just now (a door open): its colours come weighed by their cover
            if (uCarPre > 0.5 && c.a > 0.004) c.rgb /= c.a;
            gl_FragColor = vec4(mix(g, c.rgb, c.a * uCarOpacity), 1.0);
        }
    """
    private val fsView = head + """
        uniform highp sampler2D uMap; uniform vec2 uSpan;
        // uSpan: the part of the view's width that is drawn (from, width; 0 and 1 for the whole)
        void main() { vec4 m = texture2D(uMap, vec2(uSpan.x + vUV.x * uSpan.y, vUV.y)); gl_FragColor = m.x < 0.0 ? vec4(0.0, 0.0, 0.0, 1.0) : vec4(cam(m.xy), 1.0); }
    """

    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
        val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) L.i("shader failed: " + GLES20.glGetShaderInfoLog(s))
        return s
    }

    private fun program(fs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glBindAttribLocation(p, 0, "aPos")
        GLES20.glLinkProgram(p)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) L.i("program failed: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    private fun table(w: Int, h: Int, internal: Int, format: Int, type: Int, data: ByteBuffer): Int {
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        for (p in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_NEAREST)
        for (p in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_CLAMP_TO_EDGE)
        data.position(0)
        GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, internal, w, h, 0, format, type, data)
        val err = GLES20.glGetError()
        if (err != 0) L.i("table ${w}x$h: GL error 0x${Integer.toHexString(err)}")
        return t[0]
    }

    /** Once, on the drawing thread, with the drawing context current. */
    fun create() {
        L.i("graphics: ${GLES20.glGetString(GLES20.GL_RENDERER)}, ${GLES20.glGetString(GLES20.GL_VERSION)}")
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0); oes = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        pRaw = program(fsRaw)
        pFrozen = program(fsFrozen); tFrozen = 0; freezeUntil = 0L; freezeGrab = false
        pSlid = program(fsSlid); slidLook = -1
        pMotion = program(fsMotion)
        GLES20.glGenTextures(1, motionTex, 0); GLES20.glGenFramebuffers(1, motionFbo, 0); GLES20.glGenBuffers(1, motionPbo, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE5)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, motionTex[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, MOTION_W, MOTION_H, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, motionFbo[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, motionTex[0], 0)
        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) { L.i("movement watch: no hidden picture to draw in"); motionFbo[0] = 0 }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, motionPbo[0])
        GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, MOTION_W * MOTION_H * 4, null, GLES30.GL_STREAM_READ)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        motionAsked = false; motionHas = false; rolledAt = SystemClock.elapsedRealtime(); motionAt = rolledAt     // a start counts as movement: every picture for the first half minute
        tView.clear()
        if (pack != null) {
            pBird = program(fsBird); pView = program(fsView)
            tBirdMap = table(pack.birdW, pack.birdH, GLES30.GL_RGBA32F, GLES20.GL_RGBA, GLES20.GL_FLOAT, pack.birdMap)
            tBirdW = table(pack.birdW, pack.birdH, GLES20.GL_RGBA, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pack.birdW8)
            tBirdCar = table(pack.birdW, pack.birdH, GLES20.GL_RGBA, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pack.birdCar)
            tBirdTyre = pack.birdTyre?.let { table(pack.birdW, pack.birdH, GLES20.GL_RGBA, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, it) } ?: 0
            tBirdMapF = 0; tBirdWF = 0; tBirdCarF = 0; folded = false; foldRun = 0; watch = null; wireFirst = true
            if (pack.hasFold) try {
                tBirdMapF = table(pack.birdW, pack.birdH, GLES30.GL_RGBA32F, GLES20.GL_RGBA, GLES20.GL_FLOAT, pack.foldBirdMap!!)
                pack.foldBirdCar?.let { tBirdCarF = table(pack.birdW, pack.birdH, GLES20.GL_RGBA, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, it) }      // the car drawn with its mirrors folded
                tBirdWF = table(pack.birdW, pack.birdH, GLES20.GL_RGBA, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pack.foldBirdW!!)
                watch = FoldWatch(pack).also { it.create() }
                // (the lid's place in the picture is this car's own: only with its calibration)
                lidWatch = if (pack.info.optString("calibration") == "pm_v4.json") LidWatch().also { it.create() } else null
                lidOpen = null; lidRun = 0
                for ((n, v) in pack.foldViews) tView["fold_$n"] = table(v.width, v.height, GLES30.GL_RG32F, GLES30.GL_RG, GLES20.GL_FLOAT, v.map)
            } catch (e: Throwable) { L.e("folded mirrors not set up", e); tBirdMapF = 0 }
            for ((n, v) in pack.views) tView[n] = table(v.width, v.height, GLES30.GL_RG32F, GLES30.GL_RG, GLES20.GL_FLOAT, v.map)
        }
        try { scene?.create() } catch (e: Throwable) { L.e("3D view not set up", e) }
        try { meter?.create() } catch (e: Throwable) { L.e("brightness evening not set up", e) }
        try { fill?.create(); if (keepFill) fillFile?.let { fill?.load(it, pack?.info?.optString("calibration") ?: "") } } catch (e: Throwable) { L.e("ground memory not set up", e) }
        android.opengl.Matrix.setIdentityM(texM, 0)
        encSurface = null; recorder?.let { if (it.active) it.stop() }
        pending.set(0)
        val st = SurfaceTexture(oes)
        // told on a thread of its own: on the main thread a busy screen would hold the pictures back
        val th = android.os.HandlerThread("frames", -10).also { it.start() }
        st.setOnFrameAvailableListener({ pending.incrementAndGet(); frames++; requestRender() }, android.os.Handler(th.looper))
        texture = st
        onTexture(st)
    }

    private fun use(p: Int, flip: Float) {
        GLES20.glUseProgram(p)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(p, "uCam"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(p, "uTexM"), 1, false, texM, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uFlip"), flip)
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
    }

    private fun bind(p: Int, name: String, unit: Int, tex: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(p, name), unit)
    }

    /**
     * For each new camera picture, whether or not anything is on show: takes the picture in, saves a full-size one if
     * asked, feeds the recording, evens the light, measures the movement and keeps the ground memory. Any drawing
     * surface may be current (it draws only into pictures of its own). Returns whether a new picture came.
     */
    fun update(): Boolean {
        val t0 = SystemClock.elapsedRealtimeNanos()
        val st = texture ?: return false
        var got = false
        while (pending.get() > 0) { pending.decrementAndGet(); try { st.updateTexImage(); got = true } catch (e: Exception) { L.e("frame", e) } }
        if (got) st.getTransformMatrix(texM)
        capture?.let { f -> capture = null; if (frames > 0) save(f) else onCaptured?.invoke(f, false, "no picture from the cameras yet") }
        val tr = SystemClock.elapsedRealtimeNanos()
        // five looks a second at whether anything moves in the pictures (only while that decides the recording's pace)
        if (got && record && recordSlowly && ++sinceMotion >= 5) { sinceMotion = 0; try { watchMotion() } catch (e: Throwable) { L.e("movement watch", e); recordSlowly = false } }
        if (recorder != null) recordFrame(st, got)
        recMs = recMs * 0.9f + (SystemClock.elapsedRealtimeNanos() - tr) / 1e6f * 0.1f
        // twice a second is plenty: the light changes slowly
        if (got && evenOut && meter != null && !raw && ++sinceMeasure >= 12) { sinceMeasure = 0; try { meter.measure(oes, texM, active) } catch (e: Throwable) { L.e("brightness evening", e); evenOut = false } }

        if (got && pack != null && tBirdMapF != 0) try { watchMirrors() } catch (e: Throwable) { L.e("mirror watch", e); watch = null }
        if (got && lidWatch != null && ++sinceLid >= 25) { sinceLid = 0; try { watchLid() } catch (e: Throwable) { L.e("lid watch", e); lidWatch = null; lidOpen = null } }
        if (got && fillOn && fill != null && pack != null && !raw) try { fill.keepLit = fillLit; fill.step(oes, texM, active, gain, if (folded) tBirdMapF else tBirdMap, if (folded) tBirdWF else tBirdW, if (folded) 0 else tBirdTyre, tyre, st.timestamp) } catch (e: Throwable) { L.e("ground memory", e); fillOn = false }
        // a look at the ground beside the car put by while the mirrors are out, known to be out and at rest: for the fold (GroundFill.fillBeside)
        if (got && fillOn && fill != null && pack != null && !raw && tBirdWF != 0 && foldSure && foldMode == 0 && swung && pendingFold == null && wires != null)
            try { fill.glimpse(oes, texM, active, gain, if (folded) tBirdMapF else tBirdMap, if (folded) tBirdWF else tBirdW, if (folded) 0 else tBirdTyre, tyre, folded) } catch (e: Throwable) { L.e("ground memory, the look beside the car", e) }
        // the car has come to rest after moving: the ground memory is kept now, since the stereo ends this app at ignition-off without asking
        fill?.let { f -> if (f.restSave) { f.restSave = false; val file = fillFile; if (file != null && keepFill && fillOn && !raw) f.save(file, pack?.info?.optString("calibration") ?: "", background = true) } }
        if (got) drawn++
        val now = SystemClock.elapsedRealtime()
        if (now - countedAt >= 1000) {
            fps = (frames - counted) * 1000f / Math.max(1, now - countedAt)
            drawnFps = (drawn - drawnCounted) * 1000f / Math.max(1, now - countedAt); drawnCounted = drawn
            counted = frames; countedAt = now
        }
        drawMs = drawMs * 0.9f + (SystemClock.elapsedRealtimeNanos() - t0) / 1e6f * 0.1f
        return got
    }

    /**
     * Folded or out? The fold motors' wires (MirrorWires) are taken at once when they speak: at the start of a fold or
     * unfold, and as they last said when the app starts. While the wheels move the ground memory it is kept through
     * the swing (only the front and rear cameras paint for its 3 s); else 3 s after a fold or unfold began it starts afresh.
     * Four times a second the pairs of points are read (FoldWatch). The state changes only when four readings in a row
     * say the same and say it clearly (over 0.085: folded; under 0.04: out); in between, and in the dark, it stays.
     * Once the wires have spoken the picture needs twelve readings (3 s) to overrule them (a missed pulse), and is not
     * heard in those 3 s. A fixed choice in the settings overrules both.
     */
    private fun watchLid() {
        val w = lidWatch ?: return
        // only with the mirrors out, known to be, and at rest: folded or swinging the camera looks elsewhere
        if (folded || !foldSure || !swung || foldMode == 2) { if (lidOpen != null) { lidOpen = null; lidRun = 0 }; return }
        val seen = w.measure(oes, texM) ?: return
        lidAt = SystemClock.elapsedRealtime()
        // (the reading itself, whenever it has moved by a fifth: to see how near the rule's limits it runs on the road)
        if (lidLogged.isNaN() || Math.abs(w.patch - lidLogged) >= 0.2f) { lidLogged = w.patch; L.i("charging lid: its place reads %.0f %% blue, the ring round it %.0f %%".format(w.patch * 100, w.ring * 100)) }
        lidRun = if (seen) (if (lidRun > 0) lidRun + 1 else 1) else (if (lidRun < 0) lidRun - 1 else -1)
        val now = if (lidRun >= 3) true else if (lidRun <= -3) false else lidOpen
        if (now != lidOpen) {
            lidOpen = now
            L.i("charging lid: " + (if (now == true) "open" else "not seen open") + " (the left mirror camera: %.0f %% of its place is the car's blue, %.0f %% of the ring round it)".format(w.patch * 100, w.ring * 100))
        }
    }

    private fun watchMirrors() {
        // a fold the wire told at the picture before: the screen has been kept by now (or is not on show), so it is taken up
        pendingFold?.let { f -> pendingFold = null; if (f != folded) setFolded(f, "by the wire", pendingKeep) }
        freezeGrab = false                                  // (not kept by now: the screen is not on show)
        val mode = foldMode
        if (mode == 1) { if (folded) setFolded(false, "set in the settings"); return }
        if (mode == 2) { if (!folded) setFolded(true, "set in the settings"); return }
        val mw = wires
        if (mw != null) {
            if (wireFirst) { wireFirst = false; wireSeq = mw.seq; wireStop = mw.stopSeq; swung = true; if (mw.said != 0 && (mw.said > 0) != folded) setFolded(mw.said > 0, "as the wires last said") }
            if (mw.seq != wireSeq) {
                val wasSure = foldSure && swung
                wireSeq = mw.seq; foldRun = 0; wireAt = SystemClock.elapsedRealtime(); swung = false
                val f = mw.said > 0
                // with the wheels moving the memory it is kept through the swing: for its 3 s only the front and rear cameras paint
                val g = fill; keepThrough = g != null && g.byWheels
                if (keepThrough) g!!.swing(wireAt + SWING_MS, wireAt - GroundFill.GLIMPSE_LEAD_MS)
                // The strip beside the car that the folded cameras will not see: what the cameras showed of it just
                // before the mirrors moved goes into the memory where that is empty (the owner's idea, 20 Dec 2026).
                // Only from mirrors known to be out, and only while the wheels say where the car is.
                if (f && !folded && wasSure && keepThrough && fillOn) try {
                    val old = g!!.fillBeside(wireAt - GroundFill.GLIMPSE_LEAD_MS, tBirdWF)
                    L.i(if (old >= 0) "mirrors: the ground beside the car as it was seen ${old + GroundFill.GLIMPSE_LEAD_MS} ms before the wire is kept for the folded view's blind strip" else "mirrors: no look at the ground beside the car from before the fold (none taken in the last 3 s)")
                } catch (e: Throwable) { L.e("ground memory, beside the car", e) }
                // With the screen on show it is first kept as it is (drawScreen, this same turn) and the fold taken up at the
                // next picture. Kept at every word of a wire, also when the mirrors are already taken as what it says
                // (the picture had put a stale state right, or the motor is run against its stop): a live wire means
                // the mirrors are most likely moving.
                val keepScreen = freezeSwing && pFrozen != 0 && SystemClock.elapsedRealtime() - screenAt < 500
                if (keepScreen) freezeGrab = true
                // ... and the bird view's side ground is shown from the look taken just before, moved with the car
                slidLook = if (keepScreen && wasSure && keepThrough && fillOn && pSlid != 0) g!!.lookBefore(wireAt - GroundFill.GLIMPSE_LEAD_MS, folded) else -1
                slidTold = false
                if (f != folded) { if (keepScreen) { pendingFold = f; pendingKeep = keepThrough } else setFolded(f, "by the wire", keepThrough) }
            }
            // The motor runs 2-3 s, but the stereo holds its input on about 5 s longer (it bridges an indicator's
            // blinks; seen 18 Dec 2026): so the mirrors are taken as still 3 s after the start, not at the input's end.
            if (!swung && SystemClock.elapsedRealtime() - wireAt >= SWING_MS) {
                swung = true; foldRun = 0
                if (keepThrough) L.i("mirrors: swung (3 s after the wire); the ground memory carries on")
                else { fill?.startAfresh(); L.i("mirrors: swung (3 s after the wire); the ground memory starts afresh") }
            }
            wireStop = mw.stopSeq
        }
        val wired = mw != null && mw.said != 0
        // The picture is not heard while the mirrors swing. (0.45.2-0.46.0 logged when its reading first reached the
        // mark of where the mirrors were going, to set the still picture's time by it: no measure, the reading lags.
        // It said "folded" 2.2-2.6 s after the wire and "out" after 0.5-0.9 s, while the side pictures themselves
        // moved for 1.6-1.9 s both ways, measured on a recording of ten swings, 19 Dec 2026.)
        if (!swung) return
        val w = watch ?: return
        if (++sinceWatch < 6) return
        sinceWatch = 0
        val s = w.measure(oes, texM)
        foldScore = s
        if (s.isNaN()) return
        val says = if (s > 0.085f) 1 else if (s < 0.04f) -1 else 0
        foldRun = if (says == 0) 0 else if (says > 0) (if (foldRun > 0) foldRun + 1 else 1) else (if (foldRun < 0) foldRun - 1 else -1)
        val need = if (wired) 12 else 4
        if ((foldRun >= 4 && folded) || (foldRun <= -4 && !folded)) foldSure = true       // the picture agrees with what is taken
        if (foldRun >= need && !folded) setFolded(true, "by the picture (%.2f)".format(s) + if (wired) ", against the wires" else "")
        if (foldRun <= -need && folded) setFolded(false, "by the picture (%.2f)".format(s) + if (wired) ", against the wires" else "")
    }

    private fun setFolded(f: Boolean, why: String, keepMemory: Boolean = false) {
        folded = f
        foldSure = why.startsWith("by the")
        scene?.folded = f
        meter?.folded = f
        for (k in gain.indices) gain[k] = 1f               // the overlaps are other ground now: the evening starts afresh
        if (keepMemory) fill?.switchFolded(f) else fill?.useFolded(f)
        L.i("mirrors: " + (if (f) "folded" else "out") + ", $why" + (if (!fillOn) "" else if (keepMemory) "; the ground memory is kept, only the front and rear cameras paint while they swing" else "; the ground memory starts afresh"))
    }

    /** A view's table: for a side view with the mirrors folded, the one that looks back along the car's side. */
    private fun viewTable(name: String): Int? = (if (folded && (name == "left" || name == "right")) tView["fold_$name"] else null) ?: tView[name]

    /** One camera's view alone, filling the surface: the small floating window. */
    fun drawMini(sw: Int, sh: Int, name: String) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, sw, sh)
        GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val v = viewTable(name) ?: return
        if (frames == 0L) return
        use(pView, 0f)
        bind(pView, "uMap", 1, v)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pView, "uSpan"), 0f, 1f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    /** The whole screen: bird view on the left, one view or the 3D view on the right; or the plain four-camera picture. */
    fun drawScreen(sw: Int, sh: Int) {
        val t0 = SystemClock.elapsedRealtimeNanos()
        screenAt = SystemClock.elapsedRealtime()
        var frozenParts = 0                          // 1: the bird view, 2: the right part too
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, sw, sh)
        GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (frames > 0) {
            val v = viewTable(if (viewName == "both") "left" else viewName)
            if (raw || pack == null || v == null) {
                use(pRaw, 0f)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } else {
                val split = Math.round(pack.left * sw / pack.screenW.toFloat())
                // the car's model: its parts move on a step; with a door or the boot open it is drawn from above for the bird view
                var liveCar = 0
                if (scene != null) try { scene.step(); liveCar = scene.birdCar() } catch (e: Throwable) { L.e("car model", e) }
                GLES20.glViewport(0, 0, split, sh)
                use(pBird, 0f)
                bind(pBird, "uMap", 1, if (folded) tBirdMapF else tBirdMap); bind(pBird, "uW", 2, if (folded) tBirdWF else tBirdW); bind(pBird, "uCar", 3, if (liveCar != 0) liveCar else if (folded && tBirdCarF != 0) tBirdCarF else tBirdCar)
                GLES20.glUniform1f(GLES20.glGetUniformLocation(pBird, "uCarPre"), if (liveCar != 0) 1f else 0f)
                // The car's picture at its true size and place, the same with the mirrors out and folded (the owner, 19 Dec
                // 2026: "I need fixed car picture with original aspect ratio, a slight uncovered area is ok"). Until then
                // it was stretched over the box no camera sees (their wish of 18 Dec, a margin to obstacles): 5 % wider
                // and 8 % longer with the mirrors out, and by other numbers folded, so that it changed at every fold.
                carFit(null)
                val ty = if (tBirdTyre != 0 && !folded) tyre else noTyre       // folded, the mirror cameras do not see the front tyres
                bind(pBird, "uTyre", 5, if (tBirdTyre != 0) tBirdTyre else tBirdW)
                GLES20.glUniform2f(GLES20.glGetUniformLocation(pBird, "uTyreOn"), ty[0], ty[1])
                GLES20.glUniform3fv(GLES20.glGetUniformLocation(pBird, "uGain"), 4, gain, 0)
                GLES20.glUniform4fv(GLES20.glGetUniformLocation(pBird, "uActive"), 1, active, 0)
                val f = fill
                val filling = fillOn && f != null && f.ready
                GLES20.glUniform1f(GLES20.glGetUniformLocation(pBird, "uFill"), if (filling) 1f else 0f)
                val carShown = carOpacityNow(); carShownNow = carShown
                val fg = f?.fillGain ?: one3
                GLES20.glUniform3f(GLES20.glGetUniformLocation(pBird, "uFillGain"), fg[0], fg[1], fg[2])
                GLES20.glUniform1f(GLES20.glGetUniformLocation(pBird, "uCarOpacity"), carShown)
                GLES20.glUniform1f(GLES20.glGetUniformLocation(pBird, "uNight"), if (night) 1f else 0f)
                scene?.night = night
                if (f != null && filling) {
                    bind(pBird, "uGround", 4, f.texture)
                    GLES20.glUniform4fv(GLES20.glGetUniformLocation(pBird, "uPose"), 1, f.pose, 0)
                    GLES20.glUniform3f(GLES20.glGetUniformLocation(pBird, "uExt"), pack.ext[0].toFloat(), pack.ext[1].toFloat(), pack.ext[2].toFloat())
                    GLES20.glUniform1f(GLES20.glGetUniformLocation(pBird, "uHalf"), f.half)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                if (scene != null && carShown > 0.5f) scene.birdGlows(0, 0, split, sh)         // the indicators flash on the bird view's car too
                if (mode3d && scene != null) {
                    val f = fill
                    if (f != null) { scene.rolledMm = f.rolledMm; scene.rolledAt = f.rolledAt; scene.fillGain = f.fillGain }
                    if (fillOn && f != null && f.ready) scene.draw(oes, texM, split, 0, sw - split, sh, gain, active, f.texture, f.pose, f.half)
                    else scene.draw(oes, texM, split, 0, sw - split, sh, gain, active)
                } else if (viewName == "both") {
                    // The two side views side by side, each at half width. Of each, half its width is on show: a
                    // strip of the car's own side (it is at the right edge of the left view and at the left edge
                    // of the right one) and the ground beside it with all three lines. The very inner edge is left
                    // out: with it, the car's door filled most of the half (seen on the virtual device).
                    val halfW = (sw - split) / 2
                    use(pView, 0f)
                    GLES20.glViewport(split, 0, halfW, sh)
                    bind(pView, "uMap", 1, v)
                    GLES20.glUniform2f(GLES20.glGetUniformLocation(pView, "uSpan"), TWO_FROM_LEFT, 0.5f)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GLES20.glViewport(split + halfW, 0, sw - split - halfW, sh)
                    bind(pView, "uMap", 1, viewTable("right") ?: v)
                    GLES20.glUniform2f(GLES20.glGetUniformLocation(pView, "uSpan"), TWO_FROM_RIGHT, 0.5f)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                } else {
                    GLES20.glViewport(split, 0, sw - split, sh)
                    use(pView, 0f)
                    bind(pView, "uMap", 1, v)
                    GLES20.glUniform2f(GLES20.glGetUniformLocation(pView, "uSpan"), 0f, 1f)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                }
                frozenParts = if (mode3d || viewName == "left" || viewName == "right" || viewName == "both") 2 else 1
                val now = SystemClock.elapsedRealtime()
                if (freezeGrab) {
                    // the screen as it stands, kept for the swing
                    freezeGrab = false
                    if (tFrozen == 0) { val t = IntArray(1); GLES20.glGenTextures(1, t, 0); tFrozen = t[0] }
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE6)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tFrozen)
                    for (p in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_NEAREST)
                    for (p in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glCopyTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGB, 0, 0, sw, sh, 0)
                    val err = GLES20.glGetError()
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    if (err != 0) L.i("mirrors: the screen could not be kept for the swing (GL error 0x${Integer.toHexString(err)})")
                    else { frozenW = sw; frozenH = sh; freezeUntil = now + FREEZE_MS; L.i("mirrors: the screen stands still without colour while they swing") }
                }
                if (now < freezeUntil && tFrozen != 0 && frozenW == sw && frozenH == sh) {
                    GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_CULL_FACE)
                    // the bird view: only the mirror cameras' ground stands still (the owner, 19 Dec 2026, of the first
                    // build, which kept the whole bird view: "whole birdview or just the cameras in the mirror?")
                    val g = fill
                    val slid = slidLook >= 0 && g != null && fillOn && g.sinceLook(slidLook, slidRel)
                    if (slidLook >= 0 && !slid) { slidLook = -1; L.i("mirrors: the car's place is no longer known: the still picture for the rest of the swing") }
                    if (slid && !slidTold) { slidTold = true; L.i("mirrors: the side cameras' ground is shown as it was just before, moved with the car, while they swing") }
                    GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                    GLES20.glViewport(0, 0, split, sh)
                    if (slid) {
                        // ... or rather moves with the car, by the wheels, as the ground memory does
                        use(pSlid, 1f)
                        bind(pSlid, "uLook", 6, g!!.lookTexture(slidLook))
                        bind(pSlid, "uWa", 2, tBirdW); bind(pSlid, "uWb", 3, if (tBirdWF != 0) tBirdWF else tBirdW)
                        bind(pSlid, "uGround", 4, g.texture)
                        GLES20.glUniform4fv(GLES20.glGetUniformLocation(pSlid, "uRel"), 1, slidRel, 0)
                        GLES20.glUniform4fv(GLES20.glGetUniformLocation(pSlid, "uPose"), 1, g.pose, 0)
                        GLES20.glUniform3f(GLES20.glGetUniformLocation(pSlid, "uExt"), pack.ext[0].toFloat(), pack.ext[1].toFloat(), pack.ext[2].toFloat())
                        GLES20.glUniform1f(GLES20.glGetUniformLocation(pSlid, "uHalf"), g.half)
                        GLES20.glUniform1f(GLES20.glGetUniformLocation(pSlid, "uFill"), if (g.ready) 1f else 0f)
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    }
                    use(pFrozen, 1f)
                    bind(pFrozen, "uFrozen", 6, tFrozen)
                    bind(pFrozen, "uWa", 2, tBirdW); bind(pFrozen, "uWb", 3, if (tBirdWF != 0) tBirdWF else tBirdW)
                    if (!slid) {
                        GLES20.glUniform1f(GLES20.glGetUniformLocation(pFrozen, "uMask"), 1f)
                        GLES20.glUniform4f(GLES20.glGetUniformLocation(pFrozen, "uRect"), 0f, 0f, split / sw.toFloat(), 1f)
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    }
                    GLES20.glDisable(GLES20.GL_BLEND)
                    if (frozenParts == 2) {          // the 3D view or a side view on the right: all of it
                        GLES20.glUniform1f(GLES20.glGetUniformLocation(pFrozen, "uMask"), 0f)
                        GLES20.glViewport(split, 0, sw - split, sh)
                        GLES20.glUniform4f(GLES20.glGetUniformLocation(pFrozen, "uRect"), split / sw.toFloat(), 0f, (sw - split) / sw.toFloat(), 1f)
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    }
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                }
            }
        }
        screenMs = screenMs * 0.9f + (SystemClock.elapsedRealtimeNanos() - t0) / 1e6f * 0.1f
    }

    @Volatile var screenMs = 0f                // time spent drawing the screen, apart from `drawMs` (the work done for every picture)

    /**
     * The small grey picture of now against the one a fifth of a second ago. Asked for now, taken at the next look, so
     * that the graphics chip is not held up. Six points of the 1296 changed by more than 14 grey steps is movement:
     * on recordings of the standing car (dusk and night, 17 Dec 2026) quiet looks changed none, somebody beside the
     * car changed dozens, the rolling car over a hundred.
     */
    private fun watchMotion() {
        if (pMotion == 0 || motionFbo[0] == 0) return
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, motionPbo[0])
        if (motionAsked) {
            val bb = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, MOTION_W * MOTION_H * 4, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
            if (bb != null) {
                var changed = 0
                for (i in 0 until MOTION_W * MOTION_H) {
                    val v = bb.get(i * 4)
                    if (motionHas && Math.abs((v.toInt() and 255) - (motionPrev[i].toInt() and 255)) > MOTION_STEP) changed++
                    motionPrev[i] = v
                }
                if (motionHas) { motionShare = changed.toFloat() / (MOTION_W * MOTION_H); if (changed >= MOTION_POINTS) motionAt = SystemClock.elapsedRealtime() }
                motionHas = true
            }
            GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, motionFbo[0])
        GLES20.glViewport(0, 0, MOTION_W, MOTION_H)
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        use(pMotion, 0f)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(pMotion, "uStep"), 0.25f / MOTION_W, 0.25f / MOTION_H)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glReadPixels(0, 0, MOTION_W, MOTION_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, 0)
        motionAsked = true
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    /** Is every picture to be recorded now, or one in four? (See `recordSlowly`.) */
    private fun everyPicture(): Boolean {
        val now = SystemClock.elapsedRealtime()
        val s = Engine.signals
        val wheel = s.wheelKmh
        if (!wheel.isNaN() && wheel > 0f) rolledAt = now
        val full = !recordSlowly || raw ||
            (if (wheel.isNaN()) now - motionAt < COOL_MS else now - rolledAt < COOL_MS) ||      // rolling, or stopped less than half a minute ago
            (motionAt != 0L && now - motionAt < MOTION_HOLD_MS) || !motionHas ||               // something moves in the pictures (or they have not been looked at yet)
            s.doors != 0 || EngineService.reverse
        if (full == recSlow) {
            recSlow = !full
            L.i(if (full) "recording: every picture again (" + (if (!wheel.isNaN() && wheel > 0f) "the car rolls" else if (s.doors != 0) "a door is open" else if (EngineService.reverse) "reverse" else "something moves in the pictures") + ")"
                else "recording: one picture in $SLOW_ONE_IN from now, the car stands and nothing moves")
        }
        return full
    }

    /** Starts or ends the recording as asked, and paints each new camera picture into the encoder. */
    private fun recordFrame(st: SurfaceTexture, got: Boolean) {
        val rec = recorder ?: return
        val dpy = android.opengl.EGL14.eglGetCurrentDisplay()
        if (!record || !rec.active) {
            if (encSurface != null) { android.opengl.EGL14.eglDestroySurface(dpy, encSurface); encSurface = null }
            if (!record && rec.active) rec.stop()
        }
        if (!record || !got || rec.closing) return
        try {
            val ctx = android.opengl.EGL14.eglGetCurrentContext()
            if (!rec.active) {
                val surface = rec.start() ?: run { record = false; return }
                val id = IntArray(1)
                android.opengl.EGL14.eglQueryContext(dpy, ctx, android.opengl.EGL14.EGL_CONFIG_ID, id, 0)
                val cfg = arrayOfNulls<android.opengl.EGLConfig>(1); val n = IntArray(1)
                android.opengl.EGL14.eglChooseConfig(dpy, intArrayOf(android.opengl.EGL14.EGL_CONFIG_ID, id[0], android.opengl.EGL14.EGL_NONE), 0, cfg, 0, 1, n, 0)
                encSurface = android.opengl.EGL14.eglCreateWindowSurface(dpy, cfg[0], surface, intArrayOf(android.opengl.EGL14.EGL_NONE), 0)
                if (encSurface == null || encSurface == android.opengl.EGL14.EGL_NO_SURFACE) {
                    L.i("recording: no drawing surface for the encoder (0x${Integer.toHexString(android.opengl.EGL14.eglGetError())})")
                    encSurface = null; rec.stop(); record = false; return
                }
            }
            val enc = encSurface ?: return
            if (!everyPicture() && ++slowTurn % SLOW_ONE_IN != 0) return
            val draw = android.opengl.EGL14.eglGetCurrentSurface(android.opengl.EGL14.EGL_DRAW)
            val read = android.opengl.EGL14.eglGetCurrentSurface(android.opengl.EGL14.EGL_READ)
            android.opengl.EGL14.eglMakeCurrent(dpy, enc, enc, ctx)
            GLES20.glViewport(0, 0, rec.width, rec.height)
            use(pRaw, 0f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            val cam = st.timestamp
            val pts = if (cam > 0) cam else System.nanoTime()
            rec.note(pts, cam)
            android.opengl.EGLExt.eglPresentationTimeANDROID(dpy, enc, pts)
            android.opengl.EGL14.eglSwapBuffers(dpy, enc)
            android.opengl.EGL14.eglMakeCurrent(dpy, draw, read, ctx)
        } catch (e: Throwable) {
            L.e("recording stopped", e); record = false
        }
    }

    /**
     * The bird view's car picture stretched over the box no camera sees round the body (Pack.bodyBox), not drawn at
     * its true size (the owner, 18 Dec 2026: "cover the most of the blind spot ... that will give the driver a margin").
     * Only the bird view: the 3D view, the white outline and the ground memory keep the true size.
     */
    private fun carFit(box: IntArray?) {
        val p = pack ?: return
        val loc = GLES20.glGetUniformLocation(pBird, "uCarFit")
        if (box == null) { GLES20.glUniform4f(loc, 0f, 0f, 1f, 1f); return }
        // the car's middle in the picture, the box's middle, and how much larger the box is than the car (never smaller)
        val carMidU = 0.5; val carMidV = p.ext[0] / (p.ext[0] + p.ext[1])
        val boxMidV = (box[0] + box[1] + 1) / 2.0 / p.birdH; val boxMidU = (box[2] + box[3] + 1) / 2.0 / p.birdW
        val sV = maxOf(1.0, (box[1] - box[0] + 1).toDouble() / p.birdH / (p.carLength / (p.ext[0] + p.ext[1])))
        val sU = maxOf(1.0, (box[3] - box[2] + 1).toDouble() / p.birdW / (p.carWidth / (2 * p.ext[2])))
        // read at carMid + (vUV - boxMid) / s
        GLES20.glUniform4f(loc, (carMidU - boxMidU / sU).toFloat(), (carMidV - boxMidV / sV).toFloat(), (1 / sU).toFloat(), (1 / sV).toFloat())
    }

    /** Where the ground memory is kept over a switch-off, and whether to keep it at all. */
    @Volatile var fillFile: File? = null
    @Volatile var keepFill = true

    /** Keeps the ground memory for next time (drawing thread): called before the screen goes away. */
    /** Empties the ground memory and reads the kept one again, to be tried against the next pictures. On the drawing thread. */
    fun reloadFill() {
        val f = fill ?: return
        try { f.reset(); if (keepFill) fillFile?.let { f.load(it, pack?.info?.optString("calibration") ?: "") } } catch (e: Throwable) { L.e("ground memory", e) }
    }

    fun saveFill() {
        val f = fillFile ?: return
        if (keepFill && fillOn && !raw) fill?.save(f, pack?.info?.optString("calibration") ?: "")
    }

    /** Ends the recording now (drawing thread): called before the screen goes away. */
    fun endRecording() {
        val rec = recorder ?: return
        if (encSurface != null) { android.opengl.EGL14.eglDestroySurface(android.opengl.EGL14.eglGetCurrentDisplay(), encSurface); encSurface = null }
        if (rec.active) rec.stop()
    }

    /** The four-camera picture as it comes, full size, into a JPEG file. */
    private fun save(file: File) {
        val w = sourceW; val h = sourceH
        if (w <= 0 || h <= 0) { onCaptured?.invoke(file, false, "the picture's size is not known yet"); return }
        val t0 = SystemClock.elapsedRealtime()
        val fb = IntArray(1); val tx = IntArray(1)
        try {
            GLES20.glGenFramebuffers(1, fb, 0); GLES20.glGenTextures(1, tx, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE4)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tx[0])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb[0])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tx[0], 0)
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) { onCaptured?.invoke(file, false, "no room to copy ${w}x$h (status $status)"); return }
            GLES20.glViewport(0, 0, w, h)
            use(pRaw, 1f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            val read = SystemClock.elapsedRealtime() - t0
            Thread {
                try {
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    buf.position(0); bmp.copyPixelsFromBuffer(buf)
                    file.parentFile?.mkdirs()
                    file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 96, it) }
                    bmp.recycle()
                    onCaptured?.invoke(file, true, "${w}x$h, copied in $read ms, written in ${SystemClock.elapsedRealtime() - t0} ms")
                } catch (e: Throwable) { onCaptured?.invoke(file, false, "${e.javaClass.simpleName} ${e.message}") }
            }.start()
        } catch (e: Throwable) {
            onCaptured?.invoke(file, false, "${e.javaClass.simpleName} ${e.message}")
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, fb, 0); GLES20.glDeleteTextures(1, tx, 0)
        }
    }

    companion object {
        /** How long a fold or unfold takes, from the wire coming on (the motor runs 2-3 s). */
        const val SWING_MS = 3000L
        // How long the screen stands still at a fold (the owner, 19 Dec 2026, of 3 s: "the mirror actually taking only
        // less than 2 seconds but the resume takes more than that"). The ground memory still waits SWING_MS before it
        // paints from the side cameras again.
        const val FREEZE_MS = 2000L
        const val MOTION_W = 48; const val MOTION_H = 27; const val MOTION_STEP = 14; const val MOTION_POINTS = 6
        const val COOL_MS = 30_000L; const val MOTION_HOLD_MS = 10_000L; const val SLOW_ONE_IN = 4
        /** Side by side, half of each side view is on show: from this share of its width on (left view, right view). */
        const val TWO_FROM_LEFT = 0.30f; const val TWO_FROM_RIGHT = 0.20f
    }
}
