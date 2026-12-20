package com.rcc.birdview

import android.opengl.GLES11Ext
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Is the charging socket's lid open? The car has no switch on it and its bus says nothing (looked for, 20 Dec 2026),
 * so the left mirror camera has to (the owner: "there is no sensor ... use the camera visuals to detect it").
 *
 * The lid is on the left rear wing and swings out forwards, so that its inside, painted like the car, faces the
 * mirror: with the mirrors out it stands at a fixed place at the left edge of that camera's picture, a round patch
 * of the car's blue about 22 points across (of the camera's recorded 960 x 540). On the recordings of that day the
 * patch was blue over 93 % of its points with the lid open (hue 212 degrees, strongly coloured, lit by daylight
 * from the garage's open side) and over none with it shut (the wing in shadow, nearly black), and the ring round
 * the patch was blue over 7 %. The charging gun sits behind the lid as the camera sees it and hides nothing of it.
 *
 * So: a small square round the lid's place is read from the camera picture; the lid counts as open while enough of
 * the patch is that blue and clearly more of it than of the ring round it (a blue wall or car beside it would colour
 * both). In the dark the patch is not blue either way: then nothing is seen open, and nothing is said of it. Only
 * with the mirrors out (folded, the camera looks elsewhere). The place and the colour are this car's; another car
 * needs its own.
 *
 * The same afternoon, outdoors beside a fence (the owner's three states, each from the screen's four-camera view):
 * there the open lid's inside is in the car's own shade and shows as a dark navy disc (red 16, green 20, blue 35:
 * the blue hue, well coloured, but only 14 % bright), and a lid a hand's width open as a pale sliver of the same hue
 * (48, 56, 68). With "blue" as any such hue that is coloured at all and not black, the patch read 70-72 % open,
 * 40-51 % partly open and 1-4 % shut, the ring 11-21 %, 12-21 % and 4-5 %. The first rule (strongly coloured and
 * bright, most of the patch) saw neither of the two outdoors. A simulation with the camera's calibration had shown
 * that a partly open lid stays in the same place, only narrower: so the same patch serves, with less asked of it.
 */
class LidWatch {
    /** The share of the patch that is blue at the last reading, and of the ring round it; NaN before the first. */
    @Volatile var patch = Float.NaN; private set
    @Volatile var ring = Float.NaN; private set
    private var prog = 0; private var fbo = 0
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    private val pixels: ByteBuffer = ByteBuffer.allocateDirect(N * N * 4).order(ByteOrder.nativeOrder())

    private val vs = "attribute vec2 aPos; varying vec2 vP; void main() { vP = aPos; gl_Position = vec4(aPos, 0.0, 1.0); }"
    private val fs = """
        #extension GL_OES_EGL_image_external : require
        precision highp float;
        uniform samplerExternalOES uCam; uniform mat4 uTexM; uniform vec2 uMid; uniform vec2 uHalf; varying vec2 vP;
        void main() {
            vec2 uv = uMid + vP * uHalf;
            gl_FragColor = vec4(texture2D(uCam, (uTexM * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy).rgb, 1.0);
        }
    """

    fun create() {
        val p = GLES20.glCreateProgram()
        for ((type, text) in listOf(GLES20.GL_VERTEX_SHADER to vs, GLES20.GL_FRAGMENT_SHADER to fs)) {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, text); GLES20.glCompileShader(s)
            val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) L.i("lid watch shader failed: " + GLES20.glGetShaderInfoLog(s))
            GLES20.glAttachShader(p, s)
        }
        GLES20.glBindAttribLocation(p, 0, "aPos")
        GLES20.glLinkProgram(p)
        prog = p
        val t = IntArray(1); val f = IntArray(1)
        GLES20.glGenTextures(1, t, 0); GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE5)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, N, N, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0)
        val ok = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        fbo = if (ok) f[0] else 0
        L.i("lid watch ready: the charging lid's place in the left mirror camera's picture" + (if (ok) "" else ", but no hidden picture to read it in"))
    }

    /** Reads the lid's place from the camera picture that is current. Returns whether the lid is seen open; null if it cannot be read. */
    fun measure(oes: Int, texM: FloatArray): Boolean? {
        if (fbo == 0) return null
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, N, N)
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_DEPTH_TEST); GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uCam"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTexM"), 1, false, texM, 0)
        // the left camera's recorded picture is the four-camera picture's lower left quarter (as the fold's pairs have it)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uMid"), (X + 0.5f) / 1920f, (540f + Y + 0.5f) / 1080f)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uHalf"), REACH / 1920f, REACH / 1080f)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glEnableVertexAttribArray(0); quad.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        pixels.position(0)
        GLES20.glReadPixels(0, 0, N, N, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val rgb = IntArray(N * N * 3)
        for (i in 0 until N * N) for (k in 0..2) rgb[i * 3 + k] = pixels.get(i * 4 + k).toInt() and 255
        val s = shares(rgb, N, REACH)
        patch = s[0]; ring = s[1]
        return open(s[0], s[1])
    }

    companion object {
        const val N = 24                         // the hidden picture's points each way
        // the lid's middle in the left camera's recorded picture (960 x 540) and how far it reaches (points of that picture)
        const val X = 73f; const val Y = 260f; const val RADIUS = 11f
        const val REACH = 26f                    // half the square read: the patch and a ring round it
        const val RING_FROM = 16f
        /** Open: the patch at least this blue, and by this much more of it than of the ring. */
        const val PATCH_MIN = 0.35f; const val MORE_THAN_RING = 0.2f

        /**
         * The car's blue as the camera shows the lid's inside: hue 195-250 degrees, coloured (saturation over 0.28)
         * and not black (over 20 of 255). Lit in the garage it read hue 212, saturation 0.99, value 0.41; shaded
         * outdoors hue 227, 0.54, 0.14; a hand's width open hue 214, 0.33, 0.22.
         */
        fun blue(r: Int, g: Int, b: Int): Boolean {
            val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
            if (mx <= 20 || mx - mn <= mx * 0.28f) return false
            val d = (mx - mn).toFloat()
            val h = when (mx) { r -> ((g - b) / d + 6f) % 6f; g -> (b - r) / d + 2f; else -> (r - g) / d + 4f } * 60f
            return h in 195f..250f
        }

        /** Of a square of `n` x `n` points (red, green, blue each) reaching `reach` to each side of the lid's middle: the blue share of the patch and of the ring round it. */
        fun shares(rgb: IntArray, n: Int, reach: Float): FloatArray {
            var inPatch = 0; var bluePatch = 0; var inRing = 0; var blueRing = 0
            for (y in 0 until n) for (x in 0 until n) {
                val dx = ((x + 0.5f) / n * 2f - 1f) * reach; val dy = ((y + 0.5f) / n * 2f - 1f) * reach
                val d = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
                val i = (y * n + x) * 3
                val isBlue = blue(rgb[i], rgb[i + 1], rgb[i + 2])
                if (d <= RADIUS) { inPatch++; if (isBlue) bluePatch++ } else if (d >= RING_FROM && d <= reach) { inRing++; if (isBlue) blueRing++ }
            }
            return floatArrayOf(if (inPatch > 0) bluePatch.toFloat() / inPatch else 0f, if (inRing > 0) blueRing.toFloat() / inRing else 0f)
        }

        fun open(patch: Float, ring: Float) = patch >= PATCH_MIN && patch - ring >= MORE_THAN_RING
    }
}
