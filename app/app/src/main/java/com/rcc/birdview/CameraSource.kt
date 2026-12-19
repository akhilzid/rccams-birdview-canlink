package com.rcc.birdview

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface

/**
 * Feeds the four-camera picture into one drawing surface: from the stereo's camera (one camera id gives all
 * four cameras as a 2 x 2 picture), or from a recording file for trying things without the car.
 */
class CameraSource(private val ctx: Context) {
    @Volatile var state = "not started"
    @Volatile var size = Size(0, 0)
    private val thread = HandlerThread("camera", -10).also { it.start() }
    private val handler = Handler(thread.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var player: MediaPlayer? = null
    private var surface: Surface? = null

    fun describe() {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            for (id in cm.cameraIdList) {
                val c = cm.getCameraCharacteristics(id)
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.joinToString(" ") { "${it.width}x${it.height}" }
                val yuv = map?.getOutputSizes(ImageFormat.YUV_420_888)?.size
                L.i("camera $id: level ${c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)}, sizes $sizes, yuv sizes $yuv")
            }
        } catch (e: Exception) { L.e("listing cameras", e) }
    }

    @SuppressLint("MissingPermission")
    fun openCamera(id: String, want: Size?, texture: SurfaceTexture) {
        close()
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val map = cm.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
            val pick = sizes.firstOrNull { want != null && it == want } ?: sizes.maxByOrNull { it.width * it.height } ?: Size(1920, 1080)
            size = pick
            texture.setDefaultBufferSize(pick.width, pick.height)
            val s = Surface(texture); surface = s
            state = "opening camera $id at ${pick.width}x${pick.height}"
            L.i(state)
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    L.i("camera $id opened")
                    try {
                        val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(s) }
                        d.createCaptureSession(listOf(s), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(cs: CameraCaptureSession) {
                                session = cs
                                try {
                                    cs.setRepeatingRequest(req.build(), null, handler)
                                    state = "camera $id running at ${pick.width}x${pick.height}"
                                } catch (e: Exception) { state = "camera $id: could not start the stream"; L.e(state, e) }
                                L.i(state)
                            }
                            override fun onConfigureFailed(cs: CameraCaptureSession) {
                                state = "camera $id: the stream was refused at ${pick.width}x${pick.height}"; L.i(state)
                            }
                        }, handler)
                    } catch (e: Exception) { state = "camera $id: session failed"; L.e(state, e) }
                }
                override fun onDisconnected(d: CameraDevice) {
                    state = "camera $id was taken away by another app"; L.i(state)
                    d.close(); if (device === d) device = null
                }
                override fun onError(d: CameraDevice, error: Int) {
                    val why = when (error) {
                        ERROR_CAMERA_IN_USE -> "in use by another app"
                        ERROR_MAX_CAMERAS_IN_USE -> "too many cameras open"
                        ERROR_CAMERA_DISABLED -> "disabled"
                        ERROR_CAMERA_DEVICE -> "camera fault"
                        ERROR_CAMERA_SERVICE -> "camera service fault"
                        else -> "error $error"
                    }
                    state = "camera $id: $why"; L.i(state)
                    d.close(); if (device === d) device = null
                }
            }, handler)
        } catch (e: CameraAccessException) {
            state = "camera $id: refused (${e.reason}: ${e.message})"; L.e(state, e)
        } catch (e: Exception) {
            state = "camera $id: ${e.javaClass.simpleName} ${e.message}"; L.e(state, e)
        }
    }

    fun playFile(path: String, texture: SurfaceTexture) {
        close()
        try {
            val s = Surface(texture); surface = s
            val p = MediaPlayer()
            p.setDataSource(path)
            p.setSurface(s)
            p.isLooping = true
            p.setOnVideoSizeChangedListener { _, w, h -> size = Size(w, h); texture.setDefaultBufferSize(w, h) }
            p.setOnPreparedListener { it.start(); state = "playing ${path.substringAfterLast('/')}"; L.i(state) }
            p.setOnErrorListener { _, what, extra -> state = "player error $what $extra"; L.i(state); true }
            p.prepareAsync()
            player = p
            state = "opening recording"
        } catch (e: Exception) { state = "recording: ${e.message}"; L.e(state, e) }
    }

    // ---- a drive played as one: its files one after another -------------------------------------------------

    private var items: List<String> = emptyList()
    private var tex: SurfaceTexture? = null
    @Volatile var segment = 0; private set          // which file of the drive is playing
    @Volatile var ended = false; private set        // the last file has run out
    @Volatile var held = false; private set         // paused by the owner
    private var prepared = false                    // the player may be told to pause, go on or change speed
    private var rate = 1f

    /** Plays `files` in a row from `index` at `offsetMs`. Called on the main thread; the player's notices come back there. */
    fun playDrive(files: List<String>, index: Int, offsetMs: Int, texture: SurfaceTexture, hold: Boolean = false) {
        close()
        items = files; tex = texture; held = hold
        try { surface = Surface(texture) } catch (e: Exception) { state = "recording: ${e.message}"; L.e(state, e); return }
        openItem(index.coerceIn(0, Math.max(0, files.size - 1)), offsetMs)
    }

    private var wanted = 0                          // where in the file to go once it is playing (ms; 0 = from its start)
    private var retried = false
    private val main = Handler(android.os.Looper.getMainLooper())

    /**
     * Opens one file of the drive and goes to `offsetMs` in it.
     *
     * The jump is made only after the file has begun to play. Asked for straight after "ready", before the start,
     * the stereo's player answered with an error every time (seen 16 Dec 2026: "This recording cannot be played"
     * whenever the place chosen lay in another one-minute file of the drive); the virtual device's player took
     * it. So: start, wait for the first picture (or 0.4 s), then jump, then pause if it is to stand still. And
     * the jump goes to the whole picture before the place (one a second), the way every player app asks.
     */
    private fun openItem(i: Int, offsetMs: Int, again: Boolean = false) {
        try { player?.release() } catch (_: Exception) {}
        player = null; prepared = false
        if (i >= items.size) { ended = true; return }
        segment = i; ended = false; wanted = offsetMs; retried = again
        val s = surface ?: return
        try {
            val p = MediaPlayer()
            p.setDataSource(items[i])
            p.setSurface(s)
            p.isLooping = false
            p.setOnVideoSizeChangedListener { _, w, h -> size = Size(w, h); tex?.setDefaultBufferSize(w, h) }
            var jumped = false
            fun settle() {                          // once the file is playing: go to the place, stand still if held
                if (player !== p || jumped) return
                jumped = true
                try {
                    if (wanted > 0) p.seekTo(wanted) else if (held) p.pause()
                    if (!held && rate != 1f) p.playbackParams = p.playbackParams.setSpeed(rate)
                } catch (e: Exception) { L.e("player", e) }
            }
            p.setOnPreparedListener {
                if (player !== it) return@setOnPreparedListener
                prepared = true
                try { it.start() } catch (e: Exception) { L.e("player", e) }
                state = "playing ${items[i].substringAfterLast('/')}"
                main.postDelayed({ settle() }, 400)
            }
            p.setOnInfoListener { mp, what, _ -> if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START && mp === player) settle(); false }
            p.setOnSeekCompleteListener { if (player === it && held) try { it.pause() } catch (_: Exception) {} }
            p.setOnCompletionListener { if (player === it) { if (segment + 1 < items.size) openItem(segment + 1, 0) else { ended = true; state = "end of the recording" } } }
            p.setOnErrorListener { mp, what, extra ->
                if (mp !== player) return@setOnErrorListener true
                // once more from the same place before giving up
                if (!retried) { L.i("player: error $what $extra in ${items[i].substringAfterLast('/')}, opening it once more"); val at = wanted; main.postDelayed({ if (player === mp) openItem(i, at, again = true) }, 300) }
                else { state = "player error $what $extra"; L.i(state) }
                true
            }
            p.prepareAsync()
            player = p
        } catch (e: Exception) { state = "recording: ${e.message}"; L.e(state, e) }
    }

    val positionMs: Int get() = try { if (ended) 0 else player?.currentPosition ?: 0 } catch (_: Exception) { 0 }

    fun pausePlay() { held = true; if (prepared) try { player?.pause() } catch (_: Exception) {} }

    fun resumePlay() {
        held = false
        if (ended) { openItem(0, 0); return }
        if (prepared) try { player?.let { it.start(); if (rate != 1f) it.playbackParams = it.playbackParams.setSpeed(rate) } } catch (e: Exception) { L.e("player", e) }
    }

    /** To another place in the drive: the file's number and the milliseconds into it. */
    fun seek(index: Int, offsetMs: Int) {
        if (index == segment && !ended && player != null && prepared) try { wanted = offsetMs; player!!.seekTo(offsetMs); return } catch (_: Exception) {}
        openItem(index, offsetMs)
    }

    fun setRate(x: Float) {
        rate = x
        // (setting it on a paused player would start it: it is applied when playing goes on)
        if (!held && !ended && prepared) try { player?.let { it.playbackParams = it.playbackParams.setSpeed(x) } } catch (e: Exception) { L.e("player", e) }
    }

    fun close() {
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        try { surface?.release() } catch (_: Exception) {}
        session = null; device = null; player = null; surface = null
        items = emptyList(); tex = null; ended = false; held = false; rate = 1f; prepared = false
    }
}
