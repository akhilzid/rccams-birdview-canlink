package com.rcc.canlink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.view.View

/**
 * What is playing on the stereo, from Android's own list of media sessions (the one its media controls use): Bluetooth
 * music, the stereo's players, Android Auto if it keeps one. For the home screen's "now playing" (redesign, 18 Dec
 * 2026). Reading every app's session needs MEDIA_CONTENT_CONTROL, which CAN Link has as a system app; without it (the
 * sim build) nothing is shown.
 */
class NowPlaying(private val ctx: Context, private val handler: Handler, private val changed: () -> Unit) {
    class Track(val title: String, val artist: String, val art: Bitmap?, val playing: Boolean, val source: String)
    var track: Track? = null; private set
    private val msm = ctx.getSystemService(MediaSessionManager::class.java)
    private var controllers: List<MediaController> = emptyList()
    private var current: MediaController? = null
    private var told = false
    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(m: MediaMetadata?) { refresh() }
        override fun onPlaybackStateChanged(s: PlaybackState?) { refresh() }
        override fun onSessionDestroyed() { refresh() }
    }
    private val sessions = MediaSessionManager.OnActiveSessionsChangedListener { list -> use(list ?: emptyList()) }

    fun start() {
        try { msm.addOnActiveSessionsChangedListener(sessions, null, handler); use(msm.getActiveSessions(null)) }
        catch (e: SecurityException) { if (!told) { told = true; L.i("now playing: the media sessions cannot be read here (${e.message})") } }
    }

    fun stop() {
        try { msm.removeOnActiveSessionsChangedListener(sessions) } catch (_: Throwable) {}
        for (c in controllers) try { c.unregisterCallback(callback) } catch (_: Throwable) {}
        controllers = emptyList()
    }

    private var listed = ""
    private fun use(list: List<MediaController>) {
        // which apps keep a media session, once per change (the stereo's Android Auto keeps none of its own: checked
        // in its program 19 Dec 2026; this line shows it on the car)
        val names = list.joinToString { it.packageName }
        if (names != listed) { listed = names; L.i("now playing: media sessions: ${names.ifEmpty { "none" }}") }
        for (c in controllers) try { c.unregisterCallback(callback) } catch (_: Throwable) {}
        controllers = list
        for (c in list) try { c.registerCallback(callback, handler) } catch (_: Throwable) {}
        refresh()
    }

    @Volatile var refreshes = 0L; private set         // how often the sessions told of a change (for the log while Android Auto shows)

    private fun refresh() {
        refreshes++
        // the one playing, else the first that has a title
        val c = controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: controllers.firstOrNull { it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) != null }
        current = c
        val m = c?.metadata
        val title = m?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: m?.getString(MediaMetadata.METADATA_KEY_TITLE)
        track = if (c == null || title.isNullOrBlank()) null else Track(
            title,
            m?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: m?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: "",
            m?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: m?.getBitmap(MediaMetadata.METADATA_KEY_ART) ?: m?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON),
            c.playbackState?.state == PlaybackState.STATE_PLAYING,
            try { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(c.packageName, 0)).toString() } catch (_: Throwable) { c.packageName })
        changed()
    }

    fun previous() { current?.transportControls?.skipToPrevious() }
    fun next() { current?.transportControls?.skipToNext() }
    fun playPause() { val c = current ?: return; if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause() else c.transportControls.play() }
}

/** A drawn media button: 0 previous, 1 play or pause (by `playing`), 2 next. */
class MediaButton(ctx: Context, private val kind: Int) : View(ctx) {
    var playing = false
        set(v) { if (field != v) { field = v; invalidate() } }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Cluster.TEXT; style = Paint.Style.FILL }
    override fun onDraw(cv: Canvas) {
        val s = minOf(width, height) * 0.5f; val cx = width / 2f; val cy = height / 2f
        val path = Path()
        when (kind) {
            0 -> { path.moveTo(cx + s * 0.45f, cy - s * 0.5f); path.lineTo(cx - s * 0.25f, cy); path.lineTo(cx + s * 0.45f, cy + s * 0.5f); path.close()
                   cv.drawRect(cx - s * 0.5f, cy - s * 0.5f, cx - s * 0.32f, cy + s * 0.5f, p) }
            2 -> { path.moveTo(cx - s * 0.45f, cy - s * 0.5f); path.lineTo(cx + s * 0.25f, cy); path.lineTo(cx - s * 0.45f, cy + s * 0.5f); path.close()
                   cv.drawRect(cx + s * 0.32f, cy - s * 0.5f, cx + s * 0.5f, cy + s * 0.5f, p) }
            else -> if (playing) { cv.drawRect(cx - s * 0.42f, cy - s * 0.55f, cx - s * 0.12f, cy + s * 0.55f, p); cv.drawRect(cx + s * 0.12f, cy - s * 0.55f, cx + s * 0.42f, cy + s * 0.55f, p) }
                    else { path.moveTo(cx - s * 0.4f, cy - s * 0.6f); path.lineTo(cx + s * 0.55f, cy); path.lineTo(cx - s * 0.4f, cy + s * 0.6f); path.close() }
        }
        cv.drawPath(path, p)
    }
}
