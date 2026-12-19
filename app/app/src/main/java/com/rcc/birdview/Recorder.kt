package com.rcc.birdview

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Records the four-camera picture as the stock app does, for the simulator and as the car's recording while this
 * app holds the cameras. The stereo's encoder (OMX.MTK.VIDEO.ENCODER.AVC) takes 1920x1080 at most, so that is the
 * size: each camera 960x540. Files of one minute each (BV_<date>_<time>.mp4), so a power cut costs a minute at
 * most, and beside each a table with one row per picture: its time, the steering number, the car's flags, speed, indicators.
 *
 * Where they go (the owner, 16 Dec 2026): on the same external disk the stock app records on, in its own folder
 * "Birdview" with one folder a day, turning over like a CCTV recorder: when the disk runs short the oldest recording
 * goes, unless it is starred. A starred one has "_star" in its name and is never deleted by the app; the stock
 * app's own kept files ("_impact") count as starred too. When there is no such disk, or no room can be made on it,
 * the recording goes to the stereo's own storage as before, with its 8 GB limit.
 *
 * The drawing thread paints each camera picture into `surface`; the encoder's output is written on a thread of
 * the recorder's own.
 */
class Recorder(val dir: File, private val signals: CarSignals) {
    val width = 1920
    val height = 1080
    var bitrate = 12_000_000
    var segmentUs = 60_000_000L
    var limitBytes = 8L shl 30                 // on the stereo's own storage: no more than this in all
    var keepFreeBytes = 2L shl 30              // on the stereo's own storage: leave this much free

    /** The external disk's folder for our recordings (Storage.find), or null when there is none. */
    @Volatile var disk: File? = null
    /** The stock app's recordings on that disk: part of the turning over only when told so (`stockToo`). */
    @Volatile var stockDir: File? = null
    @Volatile var stockToo: () -> Boolean = { false }
    /** Run before every recording start: the disk is looked for again (it can be pulled out and put back). */
    @Volatile var beforeStart: (() -> Unit)? = null
    // On the disk: make room until 1.5 GB is free when the disk is ours to keep in order ("always on": the stock
    // app's recordings are then cleared too). While the stock app still looks after the disk it keeps about 1 GB
    // free itself (seen 16 Dec 2026); then ours only needs room for a few files, and clears only its own.
    var diskKeepFree = 1536L shl 20
    var diskKeepFreeBeside = 300L shl 20
    var diskLimitBytes = 0L                    // on the disk: no limit of our own (0), the disk's size is the limit
    @Volatile var where = ""                   // where the current recording is going, for the screen
    private var current: File? = null          // the file being written, without its ending
    private var previous: File? = null         // the one before
    @Volatile private var starCurrent = false
    private val day = SimpleDateFormat("yyyyMMdd", Locale.US)

    /**
     * Stars what is being recorded now, and the file before it (so the last one to two minutes are kept): they
     * get "_star" in their names and are never deleted by the turning over. Any thread.
     */
    fun star(): String {
        if (!active) return "not recording: nothing to star"
        starCurrent = true
        val p = previous
        previous = null
        val also = if (p != null && rename(p, true)) " and ${p.name}" else ""
        return "starred: ${current?.name ?: "this recording"}$also"
    }

    private fun rename(base: File, star: Boolean): Boolean {
        if (base.name.endsWith("_star") == star) return true
        val to = File(base.parentFile, if (star) base.name + "_star" else base.name.removeSuffix("_star"))
        var ok = false
        for (ext in listOf(".mp4", ".csv", ".can")) { val f = File(base.path + ext); if (f.isFile) ok = f.renameTo(File(to.path + ext)) || ok }
        return ok
    }

    @Volatile var active = false
    @Volatile var fileName = ""
    @Volatile var startedAt = 0L
    @Volatile var written = 0L                 // pictures written in this recording
    @Volatile var problem = ""
    var surface: Surface? = null
        private set

    private var codec: MediaCodec? = null
    private var thread: HandlerThread? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var format: MediaFormat? = null
    private var segStart = -1L
    private var segFrames = 0
    private var csv: FileWriter? = null
    private var can: FileWriter? = null
    private val canLock = Any()
    private val meta = ConcurrentHashMap<Long, String>()
    private val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    /** The last recording's file is still being closed: a new one has to wait a moment. */
    val closing get() = !active && codec != null

    /** Called on the drawing thread. Returns the surface to paint the pictures into, or null. */
    fun start(): Surface? {
        if (active) return surface
        problem = ""
        try { beforeStart?.invoke() } catch (e: Throwable) { L.e("looking for the disk", e) }
        try {
            dir.mkdirs()
            val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            f.setInteger(MediaFormat.KEY_FRAME_RATE, 25)
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val th = HandlerThread("recorder", -6).also { it.start() }
            c.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {}
                override fun onOutputFormatChanged(mc: MediaCodec, fmt: MediaFormat) { format = fmt }
                override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) { problem = "encoder: ${e.message}"; L.i("recording: $problem") }
                override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    try { output(mc, index, info) } catch (e: Throwable) { problem = "${e.javaClass.simpleName} ${e.message}"; L.e("recording", e); try { mc.releaseOutputBuffer(index, false) } catch (_: Exception) {} }
                }
            }, Handler(th.looper))
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = c.createInputSurface()
            c.start()
            codec = c; thread = th
            written = 0; segStart = -1; startedAt = SystemClock.elapsedRealtime()
            queue.clear(); queued.set(0); dropping = false; waitingMost = 0
            writer = Thread({ write() }, "disk").also { it.start() }
            active = true
            L.i("recording started: ${c.name}, ${width}x$height, ${bitrate / 1000000} Mbit/s, into $dir")
            return surface
        } catch (e: Throwable) {
            problem = "could not start: ${e.javaClass.simpleName} ${e.message}"
            L.e("recording", e)
            release()
            return null
        }
    }

    /** Called on the drawing thread for each picture painted, before it is handed to the encoder. */
    fun note(ptsNs: Long, cameraNs: Long) {
        if (meta.size > 600) meta.clear()
        val s = signals.steeringRaw
        meta[ptsNs / 1000] = "${System.currentTimeMillis()},$cameraNs,${if (s.isNaN()) "" else "%.0f".format(s)},${if (signals.flags >= 0) signals.flags else ""},${signals.kmh.let { if (it.isNaN()) "" else "%.1f".format(it) }},${signals.indicator},${motion()}"
    }

    /**
     * One encoded picture on its way to the disk. The encoder's thread only copies it and hands it on (`output`);
     * the writing is done by a thread of its own (`write`), so that a disk that stalls does not hold the encoder,
     * and through it the cameras, up. Seen on the stereo's USB disk, 16 Dec 2026: a second after a new one-minute
     * file was begun the disk did nothing for 2 to 3.6 s, three times in an hour, and the pictures of that time
     * were lost. Up to `queueLimit` bytes wait in memory (about 16 s of video).
     */
    /**
     * For looking into the ground memory afterwards: the rear wheels' turns a minute, the steering in tenths of a degree
     * and the selector's R as CAN Link last told them (empty while it is not heard), then what moved the memory for this
     * picture (w wheels, p pictures, empty: not at work) and where it took the car to be (mm, mm, degrees).
     */
    private fun motion(): String {
        val heard = !signals.wheelKmh.isNaN()
        val w = signals.wheelRpm
        val a = if (heard && w != null && w.size >= 4) "${w[2]},${w[3]},${signals.steeringTenths},${if (signals.selectorReverse) 1 else 0}" else ",,,"
        val f = Engine.renderer.fill
        val b = if (f != null && f.ready && Engine.renderer.fillOn && !f.tooFast) "${if (f.byWheels) "w" else "p"},%.0f,%.0f,%.2f".format(f.pose[0], f.pose[1], Math.toDegrees(Math.atan2(f.pose[3].toDouble(), f.pose[2].toDouble()))) else ",,,"
        return "$a,$b"
    }

    private class Item(val data: ByteArray, val size: Int, val ptsUs: Long, val flags: Int, val row: String, val end: Boolean)
    private val queue = java.util.concurrent.LinkedBlockingQueue<Item>()
    private val queued = java.util.concurrent.atomic.AtomicLong()
    private val queueLimit = 24L shl 20
    private var dropping = false
    @Volatile var waitingMost = 0L             // the most that has waited for the disk, bytes (for the log)
    private var writer: Thread? = null

    private fun output(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            val row = meta.remove(info.presentationTimeUs) ?: ",,,,,"
            // the disk far behind: pictures are let go until it has caught up, and then from a whole picture on
            if (queued.get() > queueLimit && !dropping) { dropping = true; L.i("recording: the disk is not keeping up (${queued.get() shr 20} MB waiting), pictures are being left out") }
            if (dropping && key && queued.get() < queueLimit / 2) dropping = false
            if (!dropping) {
                val buf = mc.getOutputBuffer(index)!!
                val data = ByteArray(info.size)
                buf.position(info.offset); buf.get(data, 0, info.size)
                val q = queued.addAndGet(info.size.toLong())
                if (q > waitingMost) waitingMost = q
                queue.put(Item(data, info.size, info.presentationTimeUs, info.flags, row, false))
            }
        }
        mc.releaseOutputBuffer(index, false)
        if (end) queue.put(Item(ByteArray(0), 0, 0L, 0, "", true))
    }

    /** The writing thread: takes the pictures in order, begins a new file every minute at a whole picture. */
    private fun write() {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val it = try { queue.take() } catch (_: InterruptedException) { break }
            if (it.end) break
            queued.addAndGet(-it.size.toLong())
            try {
                val key = it.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                if (key && (muxer == null || it.ptsUs - segStart >= segmentUs)) { closeSegment(); openSegment(it.ptsUs) }
                val m = muxer ?: continue
                val pts = it.ptsUs - segStart
                info.set(0, it.size, pts, it.flags)
                m.writeSampleData(track, java.nio.ByteBuffer.wrap(it.data, 0, it.size), info)
                csv?.write("$segFrames,${pts / 1000.0},${it.row}\n")
                segFrames++; written++
            } catch (e: Throwable) { problem = "${e.javaClass.simpleName} ${e.message}"; L.e("recording", e) }
        }
        closeSegment(); release()
        queue.clear(); queued.set(0)
        L.i("recording closed, $written pictures")
    }

    private fun openSegment(pts: Long) {
        val fmt = format ?: return
        val now = Date()
        val name = "BV_" + stamp.format(now)
        // the external disk first, in a folder for the day; the stereo's own storage when there is no disk or no room on it
        var folder: File? = null
        val d = disk
        if (d != null) try {
            if (makeRoom(d, if (stockToo()) diskKeepFree else diskKeepFreeBeside, diskLimitBytes, true)) { val f = File(d, day.format(now)); if (f.isDirectory || f.mkdirs()) folder = f }
            else if (where != "full") { L.i("recording: no room on the disk (" + (if (stockToo()) "everything left there is starred" else "it is full, and while the stock app looks after it only our own recordings are cleared") + "): using the stereo's own storage"); where = "full" }
        } catch (e: Exception) { L.i("recording: the disk cannot be used (${e.message})") }
        var m: MediaMuxer? = null
        if (folder != null) try { m = MediaMuxer(File(folder, "$name.mp4").path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) }
            catch (e: Exception) { L.i("recording: the disk refused the file (${e.message}): using the stereo's own storage"); folder = null }
        if (m == null) {
            makeRoom(dir, keepFreeBytes, limitBytes, false)
            folder = dir
            m = MediaMuxer(File(dir, "$name.mp4").path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
        val place = if (folder == dir) "the stereo's own storage" else folder!!.path
        if (place != where && where != "full") L.i("recording into $place")
        if (where != "full" || folder != dir) where = place
        track = m.addTrack(fmt)
        m.start()
        muxer = m; segStart = pts; segFrames = 0; fileName = "$name.mp4"
        current = File(folder, name)
        csv = FileWriter(File(folder, "$name.csv")).also { it.write("picture,video_ms,clock_ms,camera_ns,steering,flags,speed,indicator,wheel_rl,wheel_rr,steering_tenths,reverse,memory_by,memory_x,memory_z,memory_heading\n") }
        // beside it, every raw message from the car's adapter box with its time (clock_ms,hex): what else the car
        // tells (a speed, perhaps) can then be looked for in any drive afterwards
        synchronized(canLock) { try { can?.close() } catch (_: Exception) {}; can = try { FileWriter(File(folder, "$name.can")) } catch (_: Exception) { null } }
        signals.onFrame = { hex -> synchronized(canLock) { try { can?.write("${System.currentTimeMillis()},$hex\n") } catch (_: Exception) {} } }
    }

    private fun closeSegment() {
        try { csv?.close() } catch (_: Exception) {}
        csv = null
        if (waitingMost > (4L shl 20)) L.i("recording: up to ${waitingMost shr 20} MB waited in memory for the disk during this file")
        waitingMost = 0
        synchronized(canLock) { try { can?.close() } catch (_: Exception) {}; can = null }
        val m = muxer ?: return
        muxer = null
        try { m.stop() } catch (e: Exception) { L.i("recording: file not closed cleanly: ${e.message}") }
        try { m.release() } catch (_: Exception) {}
        val c = current
        current = null
        // what this file took on the disk, for the room-making's accounts
        if (c != null && disk != null && c.path.startsWith(disk!!.path)) for (ext in arrayOf(".mp4", ".csv", ".can")) writtenOnDisk += File(c.path + ext).length()
        if (c != null) {
            if (starCurrent) { rename(c, true); previous = null } else previous = c
        }
        starCurrent = false
    }

    // Making room, oldest first, never a starred one: see Turnover.kt (one keeper of accounts for the disk, one for
    // the stereo's own storage).
    private val diskTurn = Turnover(log = { L.i(it) })
    private val ownTurn = Turnover(log = { L.i(it) })
    private var writtenOnDisk = 0L             // bytes written to the disk since room was last made there
    private fun makeRoom(root: File, keepFree: Long, limit: Long, onDisk: Boolean): Boolean {
        val w = if (onDisk) writtenOnDisk.also { writtenOnDisk = 0L } else 0L
        return (if (onDisk) diskTurn else ownTurn).makeRoom(root, keepFree, diskKeepFreeBeside, limit, onDisk, stockDir, stockToo(), current?.name, w)
    }

    /** Called on the drawing thread: no more pictures will come. The file is closed on the recorder's thread. */
    fun stop() {
        if (!active) return
        active = false
        try { codec?.signalEndOfInputStream() } catch (e: Exception) { L.i("recording: ${e.message}"); queue.put(Item(ByteArray(0), 0, 0L, 0, "", true)) }
    }

    private fun release() {
        active = false
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        try { surface?.release() } catch (_: Exception) {}
        codec = null; surface = null
        thread?.quitSafely(); thread = null
        meta.clear()
    }
}
