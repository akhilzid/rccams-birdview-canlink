package com.rcc.birdview

import android.opengl.GLES11Ext
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Evens out the cameras' brightness and colour: where two neighbouring cameras see the same ground, each camera
 * gets a factor so that they agree there. The arithmetic is the simulator's (sim/gains.py, checked there against
 * the full method to within 0.02); the app reads only the sample points the simulator picked (up to 256 in each
 * of the four overlaps), by drawing them as single dots into a small hidden picture and reading that back.
 */
class GainMeter(private val pack: Pack) {
    /** Factors per camera (front, right, rear, left) and colour (red, green, blue), smoothed over time. */
    val gain = FloatArray(12) { 1f }
    @Volatile var used = 0                     // how many of the four overlaps counted at the last reading
    private val per = pack.gainPer
    private var prog = 0
    private var fbo = 0
    private val dotSets = arrayOfNulls<FloatBuffer>(2)       // mirrors out, mirrors folded
    private val counts = IntArray(2)
    /** Which set of sample points is read: the one for folded mirrors when they are. */
    @Volatile var folded = false
    private val pixels: ByteBuffer = ByteBuffer.allocateDirect(per * 2 * 4 * 4).order(ByteOrder.nativeOrder())

    private val vs = """
        attribute vec2 aDot; attribute vec2 aUv; uniform vec2 uSize; varying vec2 vUv;
        void main() { vUv = aUv; gl_PointSize = 1.0; gl_Position = vec4((aDot + 0.5) / uSize * 2.0 - 1.0, 0.0, 1.0); }
    """
    private val fs = """
        #extension GL_OES_EGL_image_external : require
        precision highp float;
        uniform samplerExternalOES uCam; uniform mat4 uTexM; varying vec2 vUv;
        void main() { gl_FragColor = vec4(texture2D(uCam, (uTexM * vec4(vUv.x, 1.0 - vUv.y, 0.0, 1.0)).xy).rgb, 1.0); }
    """

    fun create() {
        val p = GLES20.glCreateProgram()
        for ((type, src) in listOf(GLES20.GL_VERTEX_SHADER to vs, GLES20.GL_FRAGMENT_SHADER to fs)) {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) L.i("brightness shader failed: " + GLES20.glGetShaderInfoLog(s))
            GLES20.glAttachShader(p, s)
        }
        GLES20.glBindAttribLocation(p, 0, "aDot"); GLES20.glBindAttribLocation(p, 1, "aUv")
        GLES20.glLinkProgram(p)
        prog = p
        // one dot per sample: row = overlap, column = sample (camera a's first, then camera b's)
        for ((which, samples) in listOf(pack.gainSamples, pack.foldGainSamples).withIndex()) {
            val s = samples?.asFloatBuffer() ?: continue
            val data = ArrayList<Float>()
            for (n in 0 until 4) for (i in 0 until per) {
                val o = (n * per + i) * 4
                if (s.get(o) < 0f) continue
                data.add(i.toFloat()); data.add(n.toFloat()); data.add(s.get(o)); data.add(s.get(o + 1))
                data.add((per + i).toFloat()); data.add(n.toFloat()); data.add(s.get(o + 2)); data.add(s.get(o + 3))
            }
            counts[which] = data.size / 4
            dotSets[which] = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(data.toFloatArray()); position(0) }
        }
        val count = counts[0]
        val t = IntArray(1); val f = IntArray(1)
        GLES20.glGenTextures(1, t, 0); GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE5)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, per * 2, 4, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0)
        val ok = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        fbo = if (ok) f[0] else 0
        L.i("brightness evening ready: $count dots" + (if (ok) "" else ", but no hidden picture to draw them in"))
    }

    /** Reads the sample points from the camera picture that is current and moves the factors towards what they say. */
    fun measure(oes: Int, texM: FloatArray, active: FloatArray, memory: Float = 0.5f) {
        val which = if (folded && dotSets[1] != null) 1 else 0
        val d = dotSets[which] ?: return
        val count = counts[which]
        if (fbo == 0 || count == 0) return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, per * 2, 4)
        GLES20.glClearColor(0f, 0f, 0f, 0f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uCam"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTexM"), 1, false, texM, 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "uSize"), per * 2f, 4f)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glEnableVertexAttribArray(0); GLES20.glEnableVertexAttribArray(1)
        d.position(0); GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 16, d)
        d.position(2); GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 16, d)
        GLES20.glDrawArrays(GLES20.GL_POINTS, 0, count)
        d.position(0)
        GLES20.glDisableVertexAttribArray(1)
        pixels.position(0)
        GLES20.glReadPixels(0, 0, per * 2, 4, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        // middle values of each camera in each overlap, over the points that are neither black nor burnt out
        val medA = Array(4) { FloatArray(3) }; val medB = Array(4) { FloatArray(3) }; val ok = BooleanArray(4)
        val a = Array(3) { FloatArray(per) }; val b = Array(3) { FloatArray(per) }
        var n4 = 0
        for (n in 0 until 4) {
            var m = 0
            for (i in 0 until per) {
                val pa = (n * per * 2 + i) * 4; val pb = (n * per * 2 + per + i) * 4
                if (pixels.get(pa + 3).toInt() == 0) continue            // no dot was drawn here
                val ar = pixels.get(pa).toInt() and 255; val ag = pixels.get(pa + 1).toInt() and 255; val ab = pixels.get(pa + 2).toInt() and 255
                val br = pixels.get(pb).toInt() and 255; val bg = pixels.get(pb + 1).toInt() and 255; val bb = pixels.get(pb + 2).toInt() and 255
                val ma = maxOf(ar, ag, ab); val mb = maxOf(br, bg, bb)
                if (ma >= 240 || mb >= 240 || ma <= 12 || mb <= 12) continue
                a[0][m] = ar.toFloat(); a[1][m] = ag.toFloat(); a[2][m] = ab.toFloat()
                b[0][m] = br.toFloat(); b[1][m] = bg.toFloat(); b[2][m] = bb.toFloat()
                m++
            }
            if (m < 16) continue                                      // too dark or burnt out there: says nothing
            if (active[pack.gainPairs[n][0]] < 0.5f || active[pack.gainPairs[n][1]] < 0.5f) continue      // a camera out of use must not pull the others
            for (ch in 0 until 3) { medA[n][ch] = median(a[ch], m) + 1f; medB[n][ch] = median(b[ch], m) + 1f }
            ok[n] = true; n4++
        }
        used = n4
        val pairs = pack.gainPairs
        for (ch in 0 until 3) {
            val A = Array(4) { DoubleArray(5) }
            var trace = 0.0
            for (n in 0 until 4) {
                if (!ok[n]) continue
                val ca = pairs[n][0]; val cb = pairs[n][1]
                val ma = medA[n][ch].toDouble(); val mb = medB[n][ch].toDouble()
                A[ca][ca] += ma * ma; A[cb][cb] += mb * mb; A[ca][cb] -= ma * mb; A[cb][ca] -= ma * mb
                trace += ma * ma + mb * mb
            }
            val lam = 0.3 * trace / 4 + 1e-6                          // pulls towards "no change", so the whole does not drift
            for (k in 0 until 4) { A[k][k] += lam; A[k][4] = lam }
            val g = solve(A)
            val mean = (g[0] + g[1] + g[2] + g[3]) / 4
            for (k in 0 until 4) {
                val v = (g[k] / mean).coerceIn(0.75, 1.3).toFloat()
                gain[k * 3 + ch] = memory * gain[k * 3 + ch] + (1 - memory) * v
            }
        }
    }

    private fun median(v: FloatArray, n: Int): Float {
        val c = v.copyOf(n); c.sort()
        return if (n % 2 == 1) c[n / 2] else (c[n / 2 - 1] + c[n / 2]) / 2
    }

    /** Four equations in four unknowns (the fifth column is the right-hand side). */
    private fun solve(A: Array<DoubleArray>): DoubleArray {
        for (i in 0 until 4) {
            var p = i
            for (r in i + 1 until 4) if (Math.abs(A[r][i]) > Math.abs(A[p][i])) p = r
            val t = A[i]; A[i] = A[p]; A[p] = t
            val d = A[i][i]
            if (Math.abs(d) < 1e-12) return doubleArrayOf(1.0, 1.0, 1.0, 1.0)
            for (c in i until 5) A[i][c] /= d
            for (r in 0 until 4) if (r != i) { val f = A[r][i]; for (c in i until 5) A[r][c] -= f * A[i][c] }
        }
        return DoubleArray(4) { A[it][4] }
    }
}
