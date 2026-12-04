package com.jarvis.assistant.automation.nickname

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import java.io.File

/** Plays a local audio file inside ARKITAK (so it can be paused/stopped by voice) and opens other files in the phone's viewer. */
object NicknamePlayer {
    private const val TAG = "NicknamePlayer"
    private val lock = Any()
    private var mp: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null
    private var pausedByFocus = false
    @Volatile var currentTitle: String? = null
        private set
    @Volatile private var lastCtx: Context? = null

    // "Now playing" on the lock screen / status bar - the same system media control that the phone's
    // own player shows (Android has no literal "Dynamic Island"; this is that control's Android name).
    private const val CHANNEL = "arkitak_nowplaying"
    private const val NOTIF_ID = 7731
    private var session: MediaSession? = null

    private fun icon(ctx: Context): Bitmap {
        val size = 192
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.parseColor("#8E24AA"))
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 110f; textAlign = Paint.Align.CENTER }
        c.drawText("\u266A", size / 2f, size / 2f + 38f, p)
        return bmp
    }

    private fun ensureSession(ctx: Context): MediaSession {
        session?.let { return it }
        val app = ctx.applicationContext
        val s = MediaSession(app, "ARKITAK")
        s.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { resume() }
            override fun onPause() { pause() }
            override fun onStop() { stop(app) }
        })
        s.isActive = true
        session = s
        return s
    }

    private fun mediaIntent(ctx: Context, action: String): PendingIntent {
        val i = Intent(ctx, com.jarvis.assistant.automation.nickname.NicknameMediaReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(ctx, action.hashCode(), i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /**
     * Shows (or refreshes) the system "now playing" control: title, play/pause state, a Pause/Stop action.
     * If notifications are blocked (the usual, silent reason this never appears), this tries to fix that itself
     * through Shizuku - if the owner granted Shizuku, no song should ever play invisibly again - and otherwise
     * logs the real reason once instead of quietly doing nothing.
     */
    private fun showNowPlaying(ctx: Context, title: String, playing: Boolean) {
        try {
            val app = ctx.applicationContext
            if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) {
                try { com.jarvis.assistant.shizuku.ShizukuGrant.grantNamed(app, "all") } catch (e: Throwable) { com.jarvis.assistant.util.Swallow.log("NicknamePlayer", e) }
                if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) {
                    Log.w(TAG, "now-playing hidden: notifications are OFF for ARKITAK (Settings > Apps > ARKITAK > Notifications, or grant via Shizuku)")
                    return
                }
            }
            val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Now playing (ARKITAK)", NotificationManager.IMPORTANCE_LOW))
            }
            val s = ensureSession(app)
            s.setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "ARKITAK")
                .build())
            s.setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP or PlaybackState.ACTION_PLAY_PAUSE)
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, 0, 1f)
                .build())
            val n = Notification.Builder(app, CHANNEL)
                .setSmallIcon(com.jarvis.assistant.R.drawable.ic_stat_arkitak)
                .setLargeIcon(icon(app))
                .setContentTitle(title)
                .setContentText(if (playing) "ARKITAK \u2022 Playing" else "ARKITAK \u2022 Paused")
                .setOngoing(playing)
                .addAction(Notification.Action.Builder(android.R.drawable.ic_media_pause,
                    if (playing) "Pause" else "Resume", mediaIntent(app, if (playing) ACTION_PAUSE else ACTION_RESUME)).build())
                .addAction(Notification.Action.Builder(android.R.drawable.ic_media_pause, "Stop", mediaIntent(app, ACTION_STOP)).build())
                .setStyle(Notification.MediaStyle().setMediaSession(s.sessionToken).setShowActionsInCompactView(0, 1))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .build()
            nm.notify(NOTIF_ID, n)
        } catch (e: Exception) {
            Log.w(TAG, "now-playing notification failed: ${e.message}")
        }
    }

    private fun hideNowPlaying(ctx: Context) {
        try { (ctx.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIF_ID) } catch (_: Exception) { /* cleanup */ }
        try { session?.isActive = false; session?.release() } catch (_: Exception) { /* release cleanup */ }
        session = null
    }

    const val ACTION_PAUSE = "com.jarvis.assistant.NICK_PAUSE"
    const val ACTION_RESUME = "com.jarvis.assistant.NICK_RESUME"
    const val ACTION_STOP = "com.jarvis.assistant.NICK_STOP"

    fun isPlaying(): Boolean = synchronized(lock) { try { mp?.isPlaying == true } catch (_: Exception) { false } }

    private fun audioManager(ctx: Context) = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun play(ctx: Context, path: String, title: String, mediaId: Long): Boolean {
        val app = ctx.applicationContext
        stop(app)
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        val m = MediaPlayer()
        try {
            m.setAudioAttributes(attrs)
            var ready = false
            try { m.setDataSource(path); ready = true } catch (e: Exception) { Log.w(TAG, "path not readable: ${e.message}") }
            if (!ready && mediaId > 0) {
                m.reset(); m.setAudioAttributes(attrs)
                m.setDataSource(app, ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId))
                ready = true
            }
            if (!ready) { m.release(); return false }
            try { m.setWakeMode(app, PowerManager.PARTIAL_WAKE_LOCK) } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("NicknamePlayer", e) }
            m.setOnCompletionListener { stop(app) }
            m.setOnErrorListener { _, _, _ -> stop(app); true }
            m.prepare()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { change ->
                    synchronized(lock) {
                        val p = mp ?: return@synchronized
                        try {
                            when (change) {
                                AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (p.isPlaying) { p.pause(); pausedByFocus = true }
                                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> p.setVolume(0.25f, 0.25f)
                                AudioManager.AUDIOFOCUS_GAIN -> { p.setVolume(1f, 1f); if (pausedByFocus) { p.start(); pausedByFocus = false } }
                            }
                        } catch (e: Exception) { com.jarvis.assistant.util.Swallow.log("NicknamePlayer", e) }
                    }
                }.build()
            audioManager(app).requestAudioFocus(req)
            synchronized(lock) { mp = m; focus = req; currentTitle = title; pausedByFocus = false }
            lastCtx = app
            m.start()
            showNowPlaying(app, title, playing = true)
            return true
        } catch (e: Exception) {
            Log.w(TAG, "play failed: ${e.message}")
            try { m.release() } catch (_: Exception) { /* release cleanup */ }
            synchronized(lock) { if (mp === m) mp = null }
            return false
        }
    }

    fun pause(): Boolean {
        val done = synchronized(lock) { try { val p = mp; if (p != null && p.isPlaying) { p.pause(); pausedByFocus = false; true } else false } catch (_: Exception) { false } }
        if (done) { val c = lastCtx; val t = currentTitle; if (c != null && t != null) showNowPlaying(c, t, playing = false) }
        return done
    }
    fun resume(): Boolean {
        val done = synchronized(lock) { try { val p = mp; if (p != null && !p.isPlaying) { p.start(); true } else false } catch (_: Exception) { false } }
        if (done) { val c = lastCtx; val t = currentTitle; if (c != null && t != null) showNowPlaying(c, t, playing = true) }
        return done
    }

    fun stop(ctx: Context? = null): Boolean {
        var was = false
        var req: AudioFocusRequest? = null
        synchronized(lock) {
            val p = mp
            if (p != null) {
                was = true
                try { if (p.isPlaying) p.stop() } catch (_: Exception) { /* stop cleanup */ }
                try { p.release() } catch (_: Exception) { /* release cleanup */ }
            }
            mp = null; req = focus; focus = null; currentTitle = null; pausedByFocus = false
        }
        val r = req
        if (r != null && ctx != null) try { audioManager(ctx).abandonAudioFocusRequest(r) } catch (_: Exception) { /* audio focus cleanup */ }
        if (was) { (ctx ?: lastCtx)?.let { hideNowPlaying(it) } }
        lastCtx = null
        return was
    }

    /** Opens any file (document, video, image ...) with the app the phone uses for that type. */
    fun openExternally(ctx: Context, path: String): Boolean {
        val app = ctx.applicationContext
        return try {
            val f = File(path)
            if (!f.exists()) return false
            val uri = FileProvider.getUriForFile(app, app.packageName + ".nickfiles", f)
            val ext = f.extension.lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            app.startActivity(i)
            true
        } catch (e: Exception) {
            Log.w(TAG, "open failed: ${e.message}")
            false
        }
    }
}
