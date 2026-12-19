package com.rcc.birdview

import android.opengl.GLES11Ext
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Are the mirrors folded? The car's adapter does not say (tested 16 Dec 2026), so the pictures have to.
 *
 * With a mirror folded the car's own door stands at a fixed place in that mirror camera's picture, and the door's
 * edge with it. The simulator has laid pairs of points across that edge (sim/fold_detect.py (not included): only where four
 * different places all showed it, and where the picture of an unfolded mirror has no edge). Here the pairs are read
 * from the camera picture (as single dots drawn into a small hidden picture, like the brightness points), and the
 * step from the one point to the other is worked out for each: about 0 for unfolded mirrors (-0.01 to 0.02 in the
 * recordings), 0.12 to 0.21 for folded ones, by day, at dusk and under a lamp. In the dark neither shows a step:
 * then nothing is said and the state stays what it was.
 */
class FoldWatch(private val pack: Pack) {
    /** The step found at the last reading, left and right camera averaged; NaN before the first. */
    @Volatile var score = Float.NaN
    private var prog = 0; private var fbo = 0
    private var dots: FloatBuffer? = null
    private var count = 0
    private val pairs = pack.foldPairs?.size?.div(4) ?: 0
    private val pixels: ByteBuffer = ByteBuffer.allocateDirect(Math.max(1, pairs) * 2 * 4).order(ByteOrder.nativeOrder())

    private val vs = """
        attribute vec2 aDot; attribute vec2 aUv; uniform vec2 uSize; varying vec2 vUv;
        void main() { vUv = aUv; gl_PointSize = 1.0; gl_Position = vec4((aDot + 0.5) / uSize * 2.0 - 1.0, 0.0, 1.0); }
    """
    // each point is read as the middle of a small cross (the simulator read a slightly smoothed picture)
    private val fs = """
        #extension GL_OES_EGL_image_external : require
        precision highp float;
        uniform samplerExternalOES uCam; uniform mat4 uTexM; uniform vec2 uPx; varying vec2 vUv;
        vec3 cam(vec2 uv) { return texture2D(uCam, (uTexM * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy).rgb; }
        void main() {
            vec3 c = cam(vUv) * 2.0 + cam(vUv + vec2(uPx.x, 0.0)) + cam(vUv - vec2(uPx.x, 0.0)) + cam(vUv + vec2(0.0, uPx.y)) + cam(vUv - vec2(0.0, uPx.y));
            gl_FragColor = vec4(c / 6.0, 1.0);
        }
    """

    fun create() {
        val src = pack.foldPairs ?: return
        if (pairs == 0) return
        val p = GLES20.glCreateProgram()
        for ((type, text) in listOf(GLES20.GL_VERTEX_SHADER to vs, GLES20.GL_FRAGMENT_SHADER to fs)) {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, text); GLES20.glCompileShader(s)
            val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) L.i("mirror watch shader failed: " + GLES20.glGetShaderInfoLog(s))
            GLES20.glAttachShader(p, s)
        }
        GLES20.glBindAttribLocation(p, 0, "aDot"); GLES20.glBindAttribLocation(p, 1, "aUv")
        GLES20.glLinkProgram(p)
        prog = p
        // one dot per point: the pair's darker-side point at column 2k, its brighter-side point at 2k + 1
        val data = FloatArray(pairs * 2 * 4)
        for (k in 0 until pairs) {
            data[k * 8] = (2 * k).toFloat(); data[k * 8 + 1] = 0f; data[k * 8 + 2] = src[k * 4]; data[k * 8 + 3] = src[k * 4 + 1]
            data[k * 8 + 4] = (2 * k + 1).toFloat(); data[k * 8 + 5] = 0f; data[k * 8 + 6] = src[k * 4 + 2]; data[k * 8 + 7] = src[k * 4 + 3]
        }
        count = pairs * 2
        dots = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(data); position(0) }
        val t = IntArray(1); val f = IntArray(1)
        GLES20.glGenTextures(1, t, 0); GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE5)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, pairs * 2, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0)
        val ok = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        fbo = if (ok) f[0] else 0
        L.i("mirror watch ready: $pairs pairs of points" + (if (ok) "" else ", but no hidden picture to draw them in"))
    }

    /** Reads the pairs from the camera picture that is current. Returns the step found (see `score`), NaN if it cannot be read. */
    fun measure(oes: Int, texM: FloatArray): Float {
        val d = dots ?: return Float.NaN
        if (fbo == 0 || count == 0) return Float.NaN
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, pairs * 2, 1)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glClearColor(0f, 0f, 0f, 0f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uCam"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTexM"), 1, false, texM, 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uSize"), pairs * 2f, 1f)
        // the cross reaches 1.5 points of one camera's recorded picture (960 x 540; the four-camera picture is twice that each way)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uPx"), 1.5f / 1920f, 1.5f / 1080f)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glEnableVertexAttribArray(0); GLES20.glEnableVertexAttribArray(1)
        d.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 16, d)
        d.position(2); GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 16, d)
        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, count)
        d.position(0)
        GLES20.glDisableVertexAttribArray(1)
        pixels.position(0)
        GLES20.glReadPixels(0, 0, pairs * 2, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        fun grey(i: Int) = 0.299f * (pixels.get(i).toInt() and 255) + 0.587f * (pixels.get(i + 1).toInt() and 255) + 0.114f * (pixels.get(i + 2).toInt() and 255)
        // for each camera: every pair's step (brighter side minus darker, over their sum), the middle half averaged
        val per = pack.foldPairsPerSide.coerceIn(1, pairs)
        var sum = 0f; var sides = 0
        var k0 = 0
        while (k0 < pairs) {
            val n = Math.min(per, pairs - k0)
            val c = FloatArray(n) { val a = grey((k0 + it) * 8); val b = grey((k0 + it) * 8 + 4); (b - a) / (a + b + 8f) }
            c.sort()
            val q = n / 4
            var s = 0f
            for (i in q until n - q) s += c[i]
            sum += s / Math.max(1, n - 2 * q); sides++
            k0 += n
        }
        score = if (sides > 0) sum / sides else Float.NaN
        return score
    }
}
