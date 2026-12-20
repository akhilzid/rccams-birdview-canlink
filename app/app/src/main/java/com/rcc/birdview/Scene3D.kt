package com.rcc.birdview

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLUtils
import android.opengl.Matrix

/**
 * The 3D view: the camera pictures laid on a bowl around the car, the car's model standing in the middle, looked
 * at from a point that can be moved around the car. Everything about the shapes comes from the simulator's tables
 * (sim/bowl.py, sim/car3d.py, sim/view3d.py draw the same picture on a computer); the shaders here are the
 * simulator's, rewritten for the stereo's graphics.
 */
private const val PARK_FRONT = 0.45f       // how brightly the headlamps' pieces shine with the park lamps alone
private const val HIGH_WIDER = 1.7f        // the headlamps' halo with the high beam, against the low beam's

class Scene3D(private val pack: Pack) {
    @Volatile var turn = 0f            // degrees: 0 from behind the car looking forward, 90 from its right side
    @Volatile var height = 35f         // degrees above the ground; 90 is straight down
    @Volatile var distance = 7500f     // mm from the point looked at
    /** Guide lines as bands on the ground (Guide.bands), or null: set from the screen's thread when they change. */
    @Volatile var guide: FloatArray? = null
    private var guideDrawn: FloatArray? = null
    private var guideBuf: java.nio.FloatBuffer? = null
    private var pBowl = 0; private var pCar = 0; private var pShadow = 0; private var pLine = 0; private var pPanel = 0; private var pFill = 0; private var pGlow = 0
    /**
     * The car's moving parts (Pack.Part, sim/carparts.py): which doors are open (the pack's door names: "front_right",
     * "rear_left", "boot", ...), the indicators as the car reports them (1 right, 2 left, 4 hazard) and the front
     * wheels' angle in degrees to the right. The mirrors follow `folded`. Doors, boot and mirrors swing over about
     * 0.7 s; the lamps flash by our own clock (the car says "on", not each flash).
     */
    @Volatile var open: Set<String> = emptySet()
    @Volatile var indicator = 0
    @Volatile var wheelDeg = 0f
    /** The car's lights are on (it reports one "on" for parking lamps and headlamps alike); reverse gear is in. */
    @Volatile var lights = false
    @Volatile var reverse = false
    /**
     * The lamps one by one, when CAN Link tells them (CarSignals.lamps; null: only `lights` is known): park lamps
     * light the headlamps' pieces dimly and the tail lamps, the low beam lights the headlamps fully, the high beam
     * (also a flash with the lamps off) gives them a wider halo, the brake lights the tail lamps fully and the high
     * stop lamp, the daytime lamps shine low in the bumper (the owner, 19 Dec 2026: the lamps on the car's image; lamps
     * 6 and 7 are of light alone, the model has no pieces for them).
     */
    @Volatile var lamps: CarSignals.Lamps? = null
    private var highNow = false; private var brakeNow = false
    /** How fast the car goes, km/h, backwards negative; 0 when it stands or nothing is known: the wheels roll by it. */
    @Volatile var rollKmh = 0f
    private var spin = 0f              // degrees the wheels have rolled forwards, kept within one turn
    /**
     * mm the real wheels have rolled (backwards negative) at the picture on the screen, and when that was told
     * (elapsedRealtime): the wheels turn by it while it is fresh, the same way the ground memory moves (the owner, 18 Dec
     * 2026: the model's wheels lagged behind the car's). Else by `rollKmh`.
     */
    @Volatile var rolledMm = Double.NaN; @Volatile var rolledAt = 0L
    /** The remembered ground's colour evened to the live ground (GroundFill.fillGain). */
    @Volatile var fillGain = floatArrayOf(1f, 1f, 1f)
    private var lastRolled = Double.NaN
    private var rollDir = 0            // which way the wheels last turned: 1 forwards, -1 backwards
    private val ROLL_RADIUS_MM = WheelOdo.TYRE_ROUND / (2.0 * Math.PI)       // the real tyre rolling (175/65 R14: 287 mm)
    private val HOLD_BACK_MM = 40.0
    private val moving = pack.carParts.size > 1
    private val amount = FloatArray(pack.carParts.size)          // where each part is now: 0 shut .. 1 open (wheels: degrees)
    private val partM = FloatArray(16 * Math.max(1, pack.carParts.size))
    private val own = FloatArray(16)
    private var movedAt = 0L; private var blinkFrom = 0L
    private val TOP_HIGH = 4000f                 // mm: nothing of the car reaches higher, the boot lid open included
    private val glowQuad = java.nio.ByteBuffer.allocateDirect(32).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    /** Open doors as upright panels: x, y, z, red, green, blue per corner, three corners a triangle; or null.
     *  Only drawn when the model has no moving parts (an older pack). */
    @Volatile var panels: FloatArray? = null
    private var panelsDrawn: FloatArray? = null
    private var panelBuf: java.nio.FloatBuffer? = null
    private val buf = IntArray(6)      // bowl points, bowl triangles, car points, car triangles, shadow, remembered ground
    private val foldBuf = IntArray(2)  // the bowl as the cameras see it with the mirrors folded: points, triangles
    /** The mirrors are folded: the bowl's other tables are drawn. */
    @Volatile var folded = false
    /** Night: the remembered ground without its colour (see BirdRenderer.night). */
    @Volatile var night = false
    private val tex = HashMap<String, Int>()
    private val mvp = FloatArray(16); private val proj = FloatArray(16); private val view = FloatArray(16)
    private val eye = FloatArray(3)

    private val bowlVs = """
        attribute vec3 aPos; attribute vec2 aUv; attribute vec4 aW; uniform mat4 uMvp; uniform vec4 uSel; uniform vec4 uActive; varying vec3 vUvw;
        void main() {
            // this camera's share among the cameras in use (one whose door is open is left out)
            float total = dot(aW, uActive);
            vUvw = vec3(aUv, total > 0.0 ? dot(aW, uSel) * dot(uActive, uSel) / total : 0.0);
            gl_Position = uMvp * vec4(aPos, 1.0);
        }
    """
    private val bowlFs = """
        #extension GL_OES_EGL_image_external : require
        precision highp float;
        uniform samplerExternalOES uCam; uniform mat4 uTexM; uniform vec3 uGain; varying vec3 vUvw;
        void main() { gl_FragColor = vec4(texture2D(uCam, (uTexM * vec4(vUvw.x, 1.0 - vUvw.y, 0.0, 1.0)).xy).rgb * uGain * vUvw.z, vUvw.z); }
    """
    private val shadowVs = """
        attribute vec2 aXz; uniform mat4 uMvp; varying vec2 vXz;
        void main() { vXz = aXz; gl_Position = uMvp * vec4(aXz.x, 2.0, aXz.y, 1.0); }
    """
    private val shadowFs = """
        precision highp float;
        uniform vec2 uHalf; uniform float uDark; varying vec2 vXz;
        void main() {
            float o = length(max(abs(vXz) - uHalf, 0.0));
            gl_FragColor = vec4(0.03, 0.03, 0.035, uDark * (1.0 - smoothstep(0.0, 250.0, o)));
        }
    """
    // Ground no camera sees now (under the car and close around it), from the ground memory: the same reading as in
    // the bird view (BirdRenderer), laid flat on the 3D ground. It is drawn after the cameras' pictures and only
    // fills what they left empty: their shares are added up in the picture's cover value, and this takes the rest.
    private val fillFs = """
        precision highp float;
        uniform sampler2D uGround; uniform vec4 uPose; uniform float uHalfC; varying vec2 vXz;
        uniform vec3 uFillGain;
        uniform vec4 uActive; uniform float uBodyHalf; uniform float uNight;
        void main() {
            float x = vXz.x; float z = vXz.y;
            vec2 st = vec2(uPose.w * x + uPose.z * z + uPose.y, uPose.z * x - uPose.w * z + uPose.x) / (2.0 * uHalfC) + 0.5;
            vec4 was = texture2D(uGround, st);
            if (uNight > 0.5) was.rgb = vec3(dot(was.rgb, vec3(0.299, 0.587, 0.114)));
            vec3 g = vec3(0.0);
            // beside the car on the side of an open front door (its camera is out of use): black and white, as in
            // the bird view; cameras are front, right, rear, left
            bool frozen = (uActive.y < 0.5 && z > uBodyHalf) || (uActive.w < 0.5 && z < -uBodyHalf);
            if (frozen && was.a > 0.4) g = vec3(dot(was.rgb, vec3(0.299, 0.587, 0.114))) * 0.8;
            else if (was.a > 0.9) g = min(was.rgb * uFillGain, vec3(1.0));
            else if (was.a > 0.4) { vec3 e = min(was.rgb * uFillGain, vec3(1.0)); g = (0.4 * e + 0.6 * vec3(dot(e, vec3(0.333)))) * 0.72; }
            gl_FragColor = vec4(g, 0.0);
        }
    """
    private val panelVs = """
        attribute vec3 aPos; attribute vec3 aCol; uniform mat4 uMvp; varying vec3 vCol;
        void main() { vCol = aCol; gl_Position = uMvp * vec4(aPos, 1.0); }
    """
    private val panelFs = """
        precision mediump float;
        varying vec3 vCol;
        void main() { gl_FragColor = vec4(vCol, 0.82); }
    """
    private val lineVs = """
        attribute vec2 aXz; attribute vec3 aCol; uniform mat4 uMvp; varying vec3 vCol;
        void main() { vCol = aCol; gl_Position = uMvp * vec4(aXz.x, 4.0, aXz.y, 1.0); }
    """
    private val lineFs = """
        precision mediump float;
        varying vec3 vCol;
        void main() { gl_FragColor = vec4(vCol, 0.9); }
    """
    private val carVs = """
        attribute vec3 aPos; attribute vec3 aNrm; attribute vec2 aUv; uniform mat4 uMvp; uniform mat4 uPart;
        varying vec3 vPos; varying vec3 vLocal; varying vec3 vNrm; varying vec2 vUv;
        // uPart: where this piece's moving part stands now (a door swung open, a mirror folded, a wheel turned)
        void main() { vec4 w = uPart * vec4(aPos, 1.0); vPos = w.xyz; vLocal = aPos; vNrm = mat3(uPart) * aNrm; vUv = aUv; gl_Position = uMvp * w; }
    """
    private val carFs = """
        precision highp float;
        uniform vec4 uBase; uniform float uHasTex; uniform sampler2D uTex; uniform float uRough; uniform float uKind;
        uniform vec3 uEye; uniform vec3 uPaint; uniform float uPaintSky; uniform vec3 uTrim;
        uniform float uBodyHalf; uniform float uMirrorY; uniform vec2 uMirrorX; uniform float uLit; uniform vec3 uLitCol;
        varying vec3 vPos; varying vec3 vLocal; varying vec3 vNrm; varying vec2 vUv;
        vec3 lamps(vec3 d) {
            if (d.y <= 0.05) return vec3(0.0);
            float side = atan(abs(d.z), d.y); float along = atan(d.x, d.y);
            float strip = exp(-pow((side - 0.52) / 0.085, 2.0)) * smoothstep(1.25, 0.9, abs(along));
            float cross_ = exp(-pow((abs(along) - 0.80) / 0.10, 2.0)) * smoothstep(0.75, 0.45, side);
            return vec3(1.0, 1.0, 0.98) * (3.4 * strip + 2.2 * cross_);
        }
        vec3 sky(vec3 d) {
            float h = d.y;
            vec3 c = h > 0.0 ? mix(vec3(0.80, 0.84, 0.90), vec3(0.42, 0.52, 0.68), pow(h, 0.6)) : mix(vec3(0.34, 0.33, 0.31), vec3(0.10, 0.10, 0.10), pow(-h, 0.5));
            c += vec3(2.2) * pow(max(dot(d, normalize(vec3(0.35, 0.80, 0.30))), 0.0), 60.0);
            return c;
        }
        void main() {
            vec3 n = normalize(vNrm);
            vec3 v = normalize(uEye - vPos);
            if (dot(n, v) < 0.0) n = -n;
            vec4 b = uBase;
            if (uHasTex > 0.5) { vec4 t = texture2D(uTex, vUv); b *= vec4(pow(t.rgb, vec3(2.2)), t.a); }
            bool paint = uKind > 0.5 && uKind < 1.5; bool glass = uKind > 1.5;
            if (paint) {
                b.rgb = uPaint;
                if (abs(vLocal.z) > uBodyHalf && vLocal.y > uMirrorY && vLocal.x > uMirrorX.x && vLocal.x < uMirrorX.y) b.rgb = uTrim;
            }
            vec3 key = normalize(vec3(0.35, 0.80, 0.30));
            float up = n.y * 0.5 + 0.5;
            vec3 light = mix(vec3(0.16, 0.15, 0.15), vec3(0.60, 0.62, 0.66), up) + vec3(0.60) * max(dot(n, key), 0.0);
            vec3 c = b.rgb * light;
            float alpha = b.a;
            if (uRough < 0.6 || glass) {
                float f = 0.04 + 0.96 * pow(1.0 - max(dot(n, v), 0.0), 5.0);
                vec3 rd = reflect(-v, n);
                vec3 m = sky(rd);
                if (paint) m *= uPaintSky;
                m += lamps(rd) * (glass ? 0.45 : 1.0);
                if (paint) f = 0.055 + 0.945 * pow(1.0 - max(dot(n, v), 0.0), 5.0);
                c = c * (1.0 - f) + m * f;
                if (glass) { c = b.rgb * 0.25 + m * (f + 0.10); alpha = max(b.a, 0.80) + f * 0.2; }
            }
            // a lamp while it is lit: its own colour, whatever the light on it
            c = mix(c, uLitCol * (0.75 + 0.6 * max(dot(n, v), 0.0)), uLit);
            gl_FragColor = vec4(pow(clamp(c, 0.0, 1.0), vec3(1.0 / 2.2)), clamp(max(alpha, uLit), 0.0, 1.0));
        }
    """
    // a lit lamp's halo: a soft amber disc facing the eye, added to the picture
    private val glowVs = """
        attribute vec2 aC; uniform mat4 uMvp; uniform vec3 uAt; uniform vec3 uRight; uniform vec3 uUp; uniform float uHalfMm; varying vec2 vC;
        void main() { vC = aC; gl_Position = uMvp * vec4(uAt + (uRight * aC.x + uUp * aC.y) * uHalfMm, 1.0); }
    """
    private val glowFs = """
        precision mediump float;
        uniform float uLit; uniform vec3 uCol; varying vec2 vC;
        void main() { float r = length(vC); float g = exp(-r * r * 5.0) * (1.0 - smoothstep(0.8, 1.0, r)); gl_FragColor = vec4(uCol * g * uLit, 0.0); }
    """

    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
        val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) L.i("3D shader failed: " + GLES20.glGetShaderInfoLog(s))
        return s
    }

    private fun program(vs: String, fs: String, vararg attribs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        attribs.forEachIndexed { i, a -> GLES20.glBindAttribLocation(p, i, a) }
        GLES20.glLinkProgram(p)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) L.i("3D program failed: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    private fun u(p: Int, name: String) = GLES20.glGetUniformLocation(p, name)

    /** On the drawing thread, once per drawing context. */
    fun create() {
        pBowl = program(bowlVs, bowlFs, "aPos", "aUv", "aW")
        pPanel = program(panelVs, panelFs, "aPos", "aCol")
        pShadow = program(shadowVs, shadowFs, "aXz")
        pFill = program(shadowVs, fillFs, "aXz")
        pLine = program(lineVs, lineFs, "aXz", "aCol")
        pCar = program(carVs, carFs, "aPos", "aNrm", "aUv")
        pGlow = program(glowVs, glowFs, "aC")
        movedAt = 0L
        topTex[0] = 0; topFbo[0] = 0; topDepth[0] = 0; java.util.Arrays.fill(topDrawn, Float.NaN)
        GLES20.glGenBuffers(6, buf, 0)
        fun fill(target: Int, id: Int, data: java.nio.Buffer, bytes: Int) {
            GLES20.glBindBuffer(target, id); data.position(0)
            GLES20.glBufferData(target, bytes, data, GLES20.GL_STATIC_DRAW)
        }
        fill(GLES20.GL_ARRAY_BUFFER, buf[0], pack.bowlV!!, pack.bowlV!!.capacity())
        fill(GLES20.GL_ELEMENT_ARRAY_BUFFER, buf[1], pack.bowlI!!, pack.bowlI!!.capacity())
        if (pack.foldBowlV != null && pack.foldBowlI != null) {
            GLES20.glGenBuffers(2, foldBuf, 0)
            fill(GLES20.GL_ARRAY_BUFFER, foldBuf[0], pack.foldBowlV!!, pack.foldBowlV!!.capacity())
            fill(GLES20.GL_ELEMENT_ARRAY_BUFFER, foldBuf[1], pack.foldBowlI!!, pack.foldBowlI!!.capacity())
        }
        fill(GLES20.GL_ARRAY_BUFFER, buf[2], pack.carV!!, pack.carV!!.capacity())
        fill(GLES20.GL_ELEMENT_ARRAY_BUFFER, buf[3], pack.carI!!, pack.carI!!.capacity())
        val r = pack.shadowReach
        val quad = java.nio.ByteBuffer.allocateDirect(32).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
        quad.put(floatArrayOf(-r[0], -r[1], r[0], -r[1], -r[0], r[1], r[0], r[1])); quad.position(0)
        fill(GLES20.GL_ARRAY_BUFFER, buf[4], quad, 32)
        // the remembered ground's patch: the car's place and well around it, sideways as far as the bird view reaches
        // (it only shows where the cameras gave nothing: under the car, and beside it when a door's camera is out of use)
        val fr = floatArrayOf(Math.max(pack.shadowHalf[0] + 1200f, 4500f), Math.max(pack.shadowHalf[1] + 1200f, pack.ext[2].toFloat()))
        quad.position(0); quad.put(floatArrayOf(-fr[0], -fr[1], fr[0], -fr[1], -fr[0], fr[1], fr[0], fr[1])); quad.position(0)
        fill(GLES20.GL_ARRAY_BUFFER, buf[5], quad, 32)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0); GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
        tex.clear()
        for (d in pack.carDraws) {
            if (d.tex.isEmpty() || tex.containsKey(d.tex)) continue
            val bmp = pack.picture(d.tex) ?: continue
            val t = IntArray(1); GLES20.glGenTextures(1, t, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            bmp.recycle()
            tex[d.tex] = t[0]
        }
        val err = GLES20.glGetError()
        L.i("3D view ready: bowl ${pack.bowlPoints} points, car ${pack.carIndices / 3} triangles in ${pack.carDraws.size} pieces, ${pack.carParts.size - 1} moving parts, ${tex.size} textures" + (if (err != 0) ", GL error 0x${Integer.toHexString(err)}" else ""))
    }

    /** Moves each part a step towards where it should be and works out where it stands (partM, 16 numbers a part). */
    private fun pose(now: Long) {
        val parts = pack.carParts
        val first = movedAt == 0L
        val dt = if (first) 0f else Math.min((now - movedAt) / 1000f, 0.2f)
        movedAt = now
        // the wheels roll by the way gone since the last picture
        // (at the real tyre's size, 1804 mm a turn: the model's own wheel is drawn 310 mm round, which turned 8 % slow)
        val rolled = rolledMm
        val fresh = !rolled.isNaN() && now - rolledAt < 300L
        // The way rolled is carried on to the picture's moment from the last values and put right when the next arrive:
        // slowing down, it is taken back by a centimetre or two, and the wheels turned backwards for it while the car
        // rolled on (the owner, 18 Dec 2026). A step against the way they last turned, smaller than HOLD_BACK_MM, is
        // held instead: they wait until the car has rolled past it again. A real change of way is larger than that.
        var way: Double
        if (!fresh) { way = rollKmh / 3.6 * 1000.0 * dt; lastRolled = Double.NaN }
        else if (lastRolled.isNaN()) { way = 0.0; lastRolled = rolled }
        else {
            val d = rolled - lastRolled
            if ((d < 0.0 && rollDir > 0 || d > 0.0 && rollDir < 0) && Math.abs(d) < HOLD_BACK_MM) way = 0.0
            else { way = d; lastRolled = rolled; if (d != 0.0) rollDir = if (d > 0.0) 1 else -1 }
        }
        spin = ((spin + Math.toDegrees(way / ROLL_RADIUS_MM)).toFloat() % 360f + 360f) % 360f
        val op = open
        for (i in parts.indices) {
            val p = parts[i]
            val wheel = p.name.startsWith("wheel") || p.name.startsWith("spin")          // these follow a number, not open or shut
            val want = when (p.name) {
                "spin_fr", "spin_fl", "spin_rr", "spin_rl" -> spin
                "door_fr" -> if ("front_right" in op) 1f else 0f
                "door_fl" -> if ("front_left" in op) 1f else 0f
                "door_rr" -> if ("rear_right" in op) 1f else 0f
                "door_rl" -> if ("rear_left" in op) 1f else 0f
                "boot" -> if ("boot" in op) 1f else 0f
                "mirror_r", "mirror_l" -> if (folded) 1f else 0f
                "wheel_fr", "wheel_fl" -> wheelDeg
                else -> 0f
            }
            // the first picture shows things as they are; after that they swing (wheels follow quickly)
            amount[i] = if (first || p.name.startsWith("spin")) want else if (wheel) amount[i] + (want - amount[i]) * Math.min(1f, dt * 10f)
                else if (want > amount[i]) Math.min(want, amount[i] + dt / 0.7f) else Math.max(want, amount[i] - dt / 0.7f)
            val a = amount[i]
            val turn = p.angle * (if (wheel) a else a * a * (3f - 2f * a))          // gently away and gently home
            Matrix.setIdentityM(own, 0)
            if (turn != 0f) {
                Matrix.translateM(own, 0, p.pivot[0], p.pivot[1], p.pivot[2])
                Matrix.rotateM(own, 0, turn, p.axis[0], p.axis[1], p.axis[2])
                Matrix.translateM(own, 0, -p.pivot[0], -p.pivot[1], -p.pivot[2])
            }
            if (p.parent in 0 until i) Matrix.multiplyMM(partM, i * 16, partM, p.parent * 16, own, 0)       // parents come first in the list
            else System.arraycopy(own, 0, partM, i * 16, 16)
        }
    }

    /** How brightly each lamp shines now, by its number (Pack.lampColours): the indicators flash, the others burn steadily. */
    private fun lamps(now: Long, out: FloatArray) {
        java.util.Arrays.fill(out, 0f)
        val ind = indicator
        if (ind == 0) blinkFrom = 0L
        else {
            if (blinkFrom == 0L) blinkFrom = now
            val period = (pack.blinkS * 1000f).toLong().coerceAtLeast(200L)
            val on = (now - blinkFrom) % period < period / 2
            out[1] = if (on && (ind and 6) != 0) 1f else 0f          // 2 = left, 4 = both
            out[2] = if (on && (ind and 5) != 0) 1f else 0f          // 1 = right, 4 = both
        }
        val lv = pack.lampLevels
        val l = lamps
        highNow = l?.high == true; brakeNow = l?.brake == true
        if (l == null) { if (lights) { out[3] = lv.getOrElse(3) { 1f }; out[4] = lv.getOrElse(4) { 0.7f } } }
        else {
            out[3] = if (l.high || l.head) lv.getOrElse(3) { 1f } else if (l.park) PARK_FRONT else 0f
            out[4] = if (l.brake) 1f else if (l.park || l.head) lv.getOrElse(4) { 0.7f } else 0f
            if (l.brake) out[6] = 1f
            if (l.drl) out[7] = 1f
        }
        if (reverse) out[5] = lv.getOrElse(5) { 1f }
    }
    private val lit = FloatArray(8)
    private fun anyLit(upTo: Int): Boolean { for (i in 1..upTo) if (lit[i] > 0f) return true; return false }
    private val at = FloatArray(8)

    /**
     * The car's model, every part where it stands now, drawn with the matrix `m` as seen from (ex, ey, ez).
     * Returns whether see-through parts were drawn (blending is then left on, writing depth off).
     */
    private fun drawCar(m: FloatArray, ex: Float, ey: Float, ez: Float, lampsLit: Boolean): Boolean {
        GLES20.glEnable(GLES20.GL_DEPTH_TEST); GLES20.glDepthFunc(GLES20.GL_LEQUAL)
        GLES20.glUseProgram(pCar)
        GLES20.glUniformMatrix4fv(u(pCar, "uMvp"), 1, false, m, 0)
        GLES20.glUniform3f(u(pCar, "uEye"), ex, ey, ez)
        GLES20.glUniform3f(u(pCar, "uPaint"), pack.paint[0], pack.paint[1], pack.paint[2])
        GLES20.glUniform1f(u(pCar, "uPaintSky"), pack.paintSky)
        GLES20.glUniform3f(u(pCar, "uTrim"), pack.trim[0], pack.trim[1], pack.trim[2])
        GLES20.glUniform1f(u(pCar, "uBodyHalf"), pack.bodyHalf); GLES20.glUniform1f(u(pCar, "uMirrorY"), pack.mirrorY)
        GLES20.glUniform2f(u(pCar, "uMirrorX"), pack.mirrorX[0], pack.mirrorX[1])
        GLES20.glUniform1i(u(pCar, "uTex"), 1)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buf[2])
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, buf[3])
        GLES20.glEnableVertexAttribArray(1); GLES20.glEnableVertexAttribArray(2)
        GLES20.glVertexAttribPointer(0, 3, GLES20.GL_FLOAT, false, 32, 0)
        GLES20.glVertexAttribPointer(1, 3, GLES20.GL_FLOAT, false, 32, 12)
        GLES20.glVertexAttribPointer(2, 2, GLES20.GL_FLOAT, false, 32, 24)
        val uBase = u(pCar, "uBase"); val uHasTex = u(pCar, "uHasTex"); val uRough = u(pCar, "uRough"); val uKind = u(pCar, "uKind")
        val uPart = u(pCar, "uPart"); val uLit = u(pCar, "uLit"); val uLitCol = u(pCar, "uLitCol")
        var partSet = -1
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        var blending = false
        for (d in pack.carDraws) {
            val part = if (moving && d.part in pack.carParts.indices) d.part else 0
            if (part != partSet) { GLES20.glUniformMatrix4fv(uPart, 1, false, partM, part * 16); partSet = part }
            val l = if (lampsLit && d.lamp in 1..7) lit[d.lamp] else 0f
            GLES20.glUniform1f(uLit, l)
            if (l > 0f && d.lamp * 3 + 2 < pack.lampColours.size) GLES20.glUniform3f(uLitCol, pack.lampColours[d.lamp * 3], pack.lampColours[d.lamp * 3 + 1], pack.lampColours[d.lamp * 3 + 2])
            if (d.kind == 2 && !blending) {                     // the see-through parts come last in the list
                blending = true
                GLES20.glEnable(GLES20.GL_BLEND); GLES20.glDepthMask(false)
            }
            val t = tex[d.tex]
            GLES20.glUniform4f(uBase, d.base[0], d.base[1], d.base[2], d.base[3])
            GLES20.glUniform1f(uHasTex, if (t != null) 1f else 0f)
            GLES20.glUniform1f(uRough, d.rough); GLES20.glUniform1f(uKind, d.kind.toFloat())
            if (t != null) GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, d.count, GLES20.GL_UNSIGNED_INT, d.first * 4)
        }
        return blending
    }

    /** Once a picture, before anything of the car is drawn: the parts move on a step, the lamps' flashing goes on. */
    fun step() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (moving) pose(now) else Matrix.setIdentityM(partM, 0)
        lamps(now, lit)
    }

    // ---- the car from straight above, for the bird view ----
    private val topFbo = IntArray(1); private val topTex = IntArray(1); private val topDepth = IntArray(1)
    private var topW = 0; private var topH = 0
    private val topDrawn = FloatArray(pack.carParts.size) { Float.NaN }
    private val topM = FloatArray(16); private val saved = IntArray(5)

    /** Ground and height -> the bird view's panel (pack.ext: forward, back, sideways reach). front: where the car's front goes, +1 up or -1. */
    private fun topMatrix(front: Float) {
        val f = pack.ext[0].toFloat(); val b = pack.ext[1].toFloat(); val side = pack.ext[2].toFloat()
        java.util.Arrays.fill(topM, 0f)
        topM[1] = front * 2f / (f + b); topM[13] = front * (1f - 2f * f / (f + b))      // x forward -> up / down the panel
        topM[6] = -2f / TOP_HIGH; topM[14] = 1f                                          // higher = nearer the eye
        topM[8] = 1f / side                                                              // z right -> across
        topM[15] = 1f
    }

    /**
     * The car's picture for the bird view while a door or the boot lid is open or a mirror is on its way: the model
     * seen from straight above, drawn into a picture of its own that covers the bird view's panel (twice as fine),
     * only when a part has moved since the last one. Returns that picture, or 0 when nothing is open and the
     * ready-made picture will do (as it does all the time while driving).
     * Its colours are already weighed by their cover (see the bird view's uCarPre).
     */
    fun birdCar(): Int {
        if (!moving || pCar == 0) return 0
        val parts = pack.carParts
        var live = false; var changed = false
        for (i in parts.indices) {
            val n = parts[i].name; val a = amount[i]
            if (n.startsWith("wheel") || n.startsWith("spin")) continue    // hidden under the body from above
            if (n.startsWith("mirror")) { if (a > 0f && a < 1f) live = true } else if (a > 0f) live = true
            if (a != topDrawn[i]) changed = true
        }
        if (!live) { if (topDrawn.isNotEmpty()) topDrawn[0] = Float.NaN; return 0 }
        if (topTex[0] != 0 && !changed) return topTex[0]
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, saved, 0); GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, saved, 1)
        if (topTex[0] == 0) {
            topW = pack.birdW * 2; topH = pack.birdH * 2
            GLES20.glGenTextures(1, topTex, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, topTex[0])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, topW, topH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            for (p in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_LINEAR)
            for (p in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glGenRenderbuffers(1, topDepth, 0)
            GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, topDepth[0])
            GLES20.glRenderbufferStorage(GLES20.GL_RENDERBUFFER, GLES20.GL_DEPTH_COMPONENT16, topW, topH)
            GLES20.glGenFramebuffers(1, topFbo, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, topFbo[0])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, topTex[0], 0)
            GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT, GLES20.GL_RENDERBUFFER, topDepth[0])
            val st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            if (st != GLES20.GL_FRAMEBUFFER_COMPLETE) L.i("bird view's own car picture: not usable (0x${Integer.toHexString(st)})")
        } else GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, topFbo[0])
        GLES20.glViewport(0, 0, topW, topH)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST); GLES20.glDisable(GLES20.GL_CULL_FACE); GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDepthMask(true); GLES20.glClearColor(0f, 0f, 0f, 0f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        // a picture's first row is the panel's top (the car's front): the front goes down here
        topMatrix(-1f)
        // see-through parts: colour weighed by cover, and the cover itself kept right
        GLES20.glBlendFuncSeparate(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA, GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        drawCar(topM, 0f, 1e7f, 0f, false)
        GLES20.glDepthMask(true)
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisableVertexAttribArray(1); GLES20.glDisableVertexAttribArray(2)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0); GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, saved[0]); GLES20.glViewport(saved[1], saved[2], saved[3], saved[4])
        System.arraycopy(amount, 0, topDrawn, 0, amount.size)
        return topTex[0]
    }

    /** The lit lamps' halos on the bird view: drawn over its panel (x, y, w, h on the screen, counted from the bottom left). */
    fun birdGlows(x: Int, y: Int, w: Int, h: Int) {
        // The indicators and the reversing lamps (in reverse the right part shows the rear camera, so this is the only
        // place the model's reversing lamps can be seen). Head and tail lamps would only blot the small car.
        if ((!anyLit(2) && lit[5] <= 0f && !brakeNow) || pack.carGlows.size < 6 || pGlow == 0) return
        topMatrix(1f)
        GLES20.glViewport(x, y, w, h)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST); GLES20.glScissor(x, y, w, h)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)
        GLES20.glUseProgram(pGlow)
        GLES20.glUniformMatrix4fv(u(pGlow, "uMvp"), 1, false, topM, 0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        glowQuad.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 8, glowQuad)
        GLES20.glUniform3f(u(pGlow, "uRight"), 0f, 0f, 1f); GLES20.glUniform3f(u(pGlow, "uUp"), 1f, 0f, 0f)
        val g = pack.carGlows
        for (k in 0 until g.size / 6) {
            val id = g[k * 6].toInt()
            // (and the brake: the tail lamps and the high stop lamp, on the small car too)
            val l = if (id == 1 || id == 2) lit[id] else if (id == 5) lit[5] * 0.8f else if ((id == 4 || id == 6) && brakeNow) 0.8f else 0f
            if (l <= 0f || id * 3 + 2 >= pack.lampColours.size) continue
            GLES20.glUniform3f(u(pGlow, "uCol"), pack.lampColours[id * 3], pack.lampColours[id * 3 + 1], pack.lampColours[id * 3 + 2])
            at[0] = g[k * 6 + 1]; at[1] = g[k * 6 + 2]; at[2] = g[k * 6 + 3]; at[3] = 1f
            val part = g[k * 6 + 4].toInt()
            if (moving && part in 1 until pack.carParts.size) { Matrix.multiplyMV(at, 4, partM, part * 16, at, 0); System.arraycopy(at, 4, at, 0, 3) }
            GLES20.glUniform3f(u(pGlow, "uAt"), at[0], at[1], at[2])
            GLES20.glUniform1f(u(pGlow, "uHalfMm"), g[k * 6 + 5] * 1.5f)          // a little wider than in 3D: the car is small here
            GLES20.glUniform1f(u(pGlow, "uLit"), l)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
    }

    /** Draws into the part of the screen given (x, y from the bottom left, as OpenGL counts). */
    fun draw(oes: Int, texM: FloatArray, x: Int, y: Int, w: Int, h: Int, gain: FloatArray, active: FloatArray, ground: Int = 0, pose: FloatArray? = null, groundHalf: Float = 1f) {
        val t = Math.toRadians(turn.toDouble()); val el = Math.toRadians(height.toDouble())
        val tg = pack.target3d
        val bx = -Math.cos(t); val bz = Math.sin(t)
        eye[0] = (tg[0] + distance * Math.cos(el) * bx).toFloat()
        eye[1] = (tg[1] + distance * Math.sin(el)).toFloat()
        eye[2] = (tg[2] + distance * Math.cos(el) * bz).toFloat()
        Matrix.perspectiveM(proj, 0, pack.fov3d, w / h.toFloat(), 1000f, 40000f)
        // straight down has no "up" of its own: lean on the car's forward direction there
        val upY = if (height > 89f) 0f else 1f
        Matrix.setLookAtM(view, 0, eye[0], eye[1], eye[2], tg[0].toFloat(), tg[1].toFloat(), tg[2].toFloat(), if (upY == 0f) Math.cos(t).toFloat() else 0f, upY, if (upY == 0f) -Math.sin(t).toFloat() else 0f)
        Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)

        GLES20.glViewport(x, y, w, h)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST); GLES20.glScissor(x, y, w, h)
        GLES20.glClearColor(0f, 0f, 0f, 0f)        // cover 0: the cameras' shares are added up in it (see fillFs)
        GLES20.glDepthMask(true)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

        // the bowl: each camera's share added up; only its inside, so the near wall does not hide the car
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glEnable(GLES20.GL_CULL_FACE); GLES20.glFrontFace(GLES20.GL_CCW); GLES20.glCullFace(GLES20.GL_FRONT)
        GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE)
        GLES20.glUseProgram(pBowl)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        GLES20.glUniform1i(u(pBowl, "uCam"), 0)
        GLES20.glUniformMatrix4fv(u(pBowl, "uTexM"), 1, false, texM, 0)
        GLES20.glUniformMatrix4fv(u(pBowl, "uMvp"), 1, false, mvp, 0)
        val fold = folded && foldBuf[0] != 0
        val bowlCounts = if (fold) pack.foldBowlCounts else pack.bowlCounts
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, if (fold) foldBuf[0] else buf[0])
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, if (fold) foldBuf[1] else buf[1])
        GLES20.glEnableVertexAttribArray(0); GLES20.glEnableVertexAttribArray(1); GLES20.glEnableVertexAttribArray(2)
        // per point: x, y, z; across and down for each camera; the four cameras' shares
        GLES20.glVertexAttribPointer(0, 3, GLES20.GL_FLOAT, false, 60, 0)
        GLES20.glVertexAttribPointer(2, 4, GLES20.GL_FLOAT, false, 60, 44)
        GLES20.glUniform4fv(u(pBowl, "uActive"), 1, active, 0)
        var first = 0
        for (k in 0 until 4) {
            if (active[k] >= 0.5f) {
                GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 60, 12 + 8 * k)
                GLES20.glUniform4f(u(pBowl, "uSel"), if (k == 0) 1f else 0f, if (k == 1) 1f else 0f, if (k == 2) 1f else 0f, if (k == 3) 1f else 0f)
                GLES20.glUniform3f(u(pBowl, "uGain"), gain[k * 3], gain[k * 3 + 1], gain[k * 3 + 2])
                GLES20.glDrawElements(GLES20.GL_TRIANGLES, bowlCounts[k], GLES20.GL_UNSIGNED_INT, first * 4)
            }
            first += bowlCounts[k]
        }
        GLES20.glDisableVertexAttribArray(1); GLES20.glDisableVertexAttribArray(2)
        GLES20.glDisable(GLES20.GL_CULL_FACE)

        // ground no camera gave, from the ground memory: only as much as the cameras left empty
        val filled = ground != 0 && pose != null
        if (filled) {
            GLES20.glBlendFuncSeparate(GLES20.GL_ONE_MINUS_DST_ALPHA, GLES20.GL_ONE, GLES20.GL_ZERO, GLES20.GL_ONE)
            GLES20.glUseProgram(pFill)
            GLES20.glUniformMatrix4fv(u(pFill, "uMvp"), 1, false, mvp, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ground)
            GLES20.glUniform1i(u(pFill, "uGround"), 2)
            val fg = fillGain; GLES20.glUniform3f(u(pFill, "uFillGain"), fg[0], fg[1], fg[2])
            GLES20.glUniform4fv(u(pFill, "uPose"), 1, pose, 0)
            GLES20.glUniform1f(u(pFill, "uHalfC"), groundHalf)
            GLES20.glUniform4fv(u(pFill, "uActive"), 1, active, 0)
            GLES20.glUniform1f(u(pFill, "uBodyHalf"), (pack.carWidth / 2).toFloat())
            GLES20.glUniform1f(u(pFill, "uNight"), if (night) 1f else 0f)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buf[5])
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 8, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        }
        // the cover value has done its work: whole again, as the rest of the screen has it
        GLES20.glColorMask(false, false, false, true); GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glColorMask(true, true, true, true)

        // the dark patch under the car: nearly black when there is nothing to show there, a shadow when there is
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(pShadow)
        GLES20.glUniformMatrix4fv(u(pShadow, "uMvp"), 1, false, mvp, 0)
        GLES20.glUniform2f(u(pShadow, "uHalf"), pack.shadowHalf[0], pack.shadowHalf[1])
        GLES20.glUniform1f(u(pShadow, "uDark"), if (filled) 0.50f else 0.80f)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buf[4])
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 8, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        // Guide lines: bands lying on the ground inside the scene. They take part in "what is in front", so the
        // car, drawn next, hides the parts behind it.
        val g = guide
        if (g != null && g.size >= 15) {
            if (g !== guideDrawn) {
                var fb = guideBuf
                if (fb == null || fb.capacity() < g.size) {
                    fb = java.nio.ByteBuffer.allocateDirect(g.size * 4 + 4096).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
                    guideBuf = fb
                }
                fb!!.position(0); fb.put(g); guideDrawn = g
            }
            val fb = guideBuf!!
            GLES20.glEnable(GLES20.GL_DEPTH_TEST); GLES20.glDepthFunc(GLES20.GL_LEQUAL)
            GLES20.glUseProgram(pLine)
            GLES20.glUniformMatrix4fv(u(pLine, "uMvp"), 1, false, mvp, 0)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
            GLES20.glEnableVertexAttribArray(1)
            fb.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 20, fb)
            fb.position(2); GLES20.glVertexAttribPointer(1, 3, GLES20.GL_FLOAT, false, 20, fb)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, g.size / 5)
            fb.position(0)
        }
        GLES20.glDisable(GLES20.GL_BLEND)

        // the car
        var blending = drawCar(mvp, eye[0], eye[1], eye[2], true)
        // the lit lamps' halos: light added on top, hidden where the car stands in front of the lamp
        if (anyLit(7) && pack.carGlows.size >= 6) {
            GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE); GLES20.glDepthMask(false)
            GLES20.glUseProgram(pGlow)
            GLES20.glUniformMatrix4fv(u(pGlow, "uMvp"), 1, false, mvp, 0)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
            GLES20.glDisableVertexAttribArray(1); GLES20.glDisableVertexAttribArray(2)
            glowQuad.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 8, glowQuad)
            val g = pack.carGlows
            for (k in 0 until g.size / 6) {
                val id = g[k * 6].toInt()
                val l = if (id in 1..7) lit[id] else 0f
                if (l <= 0f) continue
                if (id * 3 + 2 < pack.lampColours.size) GLES20.glUniform3f(u(pGlow, "uCol"), pack.lampColours[id * 3], Math.max(pack.lampColours[id * 3 + 1], 0.05f), pack.lampColours[id * 3 + 2])
                // where the lamp is now: a mirror's lamp goes where the mirror goes (folded, or out with its door)
                at[0] = g[k * 6 + 1]; at[1] = g[k * 6 + 2]; at[2] = g[k * 6 + 3]; at[3] = 1f
                val part = g[k * 6 + 4].toInt()
                if (moving && part in 1 until pack.carParts.size) { Matrix.multiplyMV(at, 4, partM, part * 16, at, 0); System.arraycopy(at, 4, at, 0, 3) }
                // a square facing the eye, a little nearer than the lamp so the lamp's own glass does not cut it
                var ex = eye[0] - at[0]; var ey = eye[1] - at[1]; var ez = eye[2] - at[2]
                val el2 = Math.sqrt((ex * ex + ey * ey + ez * ez).toDouble()).toFloat().coerceAtLeast(1f)
                ex /= el2; ey /= el2; ez /= el2
                var rx = ez; var rz = -ex                                   // up (0, 1, 0) x to-the-eye
                val rl = Math.sqrt((rx * rx + rz * rz).toDouble()).toFloat()
                if (rl < 1e-4f) { rx = 0f; rz = 1f } else { rx /= rl; rz /= rl }
                val ux = ey * rz; val uy = ez * rx - ex * rz; val uz = -ey * rx     // to-the-eye x right
                GLES20.glUniform3f(u(pGlow, "uAt"), at[0] + ex * 100f, at[1] + ey * 100f, at[2] + ez * 100f)
                GLES20.glUniform3f(u(pGlow, "uRight"), rx, 0f, rz); GLES20.glUniform3f(u(pGlow, "uUp"), ux, uy, uz)
                GLES20.glUniform1f(u(pGlow, "uHalfMm"), g[k * 6 + 5] * (if (id == 3 && highNow) HIGH_WIDER else 1f))
                GLES20.glUniform1f(u(pGlow, "uLit"), l)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            }
            GLES20.glEnableVertexAttribArray(1); GLES20.glEnableVertexAttribArray(2)
            blending = true
        }
        // open doors and the boot lid as coloured panels: only for a model whose doors cannot move
        val pn = if (moving) null else panels
        if (pn != null && pn.size >= 18) {
            if (pn !== panelsDrawn) {
                var fb = panelBuf
                if (fb == null || fb.capacity() < pn.size) { fb = java.nio.ByteBuffer.allocateDirect(pn.size * 4 + 1024).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer(); panelBuf = fb }
                fb!!.position(0); fb.put(pn); panelsDrawn = pn
            }
            val fb = panelBuf!!
            GLES20.glDepthMask(true)
            if (!blending) GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glUseProgram(pPanel)
            GLES20.glUniformMatrix4fv(u(pPanel, "uMvp"), 1, false, mvp, 0)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
            GLES20.glDisableVertexAttribArray(2)
            fb.position(0); GLES20.glVertexAttribPointer(0, 3, GLES20.GL_FLOAT, false, 24, fb)
            fb.position(3); GLES20.glVertexAttribPointer(1, 3, GLES20.GL_FLOAT, false, 24, fb)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, pn.size / 6)
            fb.position(0)
        }
        // back to how the other pictures expect things
        GLES20.glDepthMask(true)
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glDisableVertexAttribArray(1); GLES20.glDisableVertexAttribArray(2)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0); GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }
}
