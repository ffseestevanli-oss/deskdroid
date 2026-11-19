package io.deskdroid.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.MediaMetadataRetriever
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.view.KeyEvent
import java.io.File
import java.util.concurrent.Executors

/**
 * Desktop media on the phone's side: a media session for whatever a desktop
 * app plays (Sasha, a Flatpak player...).
 *
 * The phone's media buttons (a Bluetooth earpiece, a remote, a headset's
 * button) only go to a media session, so while a desktop app plays (KWin
 * watches its MPRIS players, protocol.h's PLAYING) DeskDroid keeps one that
 * passes the keys on. KWin sends them to the player (MPRIS), the way
 * Plasma's own media keys work.
 *
 * What's playing comes from the same MPRIS players, read here straight from
 * the desktop's session bus ([MprisWatcher]): title, artist, album, cover
 * and position go into the session, so a Bluetooth stereo, a car or a watch
 * shows the song instead of just "DeskDroid", and a media notification puts
 * it on the lock screen and in the quick settings with its controls.
 *
 * Desktop apps play their own sound as before: the session asks for no audio
 * focus and plays nothing, so Android's apps and desktop apps don't pause
 * each other. With nothing playing or paused on the desktop it goes away,
 * with its notification, and the buttons belong to Android's apps again.
 *
 * Each key holds the phone awake for a few seconds. A paused player is
 * silent now (no AudioTrack running, so nothing else keeps the processor
 * up), and with the screen off the phone went back to sleep before the key
 * had made its way through KWin, D-Bus and the player to new sound.
 */
object DesktopMedia {
    private val main = Handler(Looper.getMainLooper())
    private var session: MediaSession? = null
    private var state = 0

    private const val ACTIONS = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
        PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND

    private val MEDIA_KEYS = setOf(
        KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE)

    private val callback = object : MediaSession.Callback() {
        override fun onMediaButtonEvent(intent: Intent): Boolean {
            @Suppress("DEPRECATION")
            val e = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
            if (e.keyCode !in MEDIA_KEYS || !NativeDesk.running) return false
            stayAwake()
            when (e.action) {
                KeyEvent.ACTION_DOWN -> if (e.repeatCount == 0) NativeDesk.nativeKey(e.keyCode, 0, true)
                KeyEvent.ACTION_UP -> NativeDesk.nativeKey(e.keyCode, 0, false)
            }
            return true
        }
        // The same, from controls that call the session directly.
        override fun onPlay() = tap(KeyEvent.KEYCODE_MEDIA_PLAY)
        override fun onPause() = tap(KeyEvent.KEYCODE_MEDIA_PAUSE)
        override fun onStop() = tap(KeyEvent.KEYCODE_MEDIA_STOP)
        override fun onSkipToNext() = tap(KeyEvent.KEYCODE_MEDIA_NEXT)
        override fun onSkipToPrevious() = tap(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        override fun onFastForward() = tap(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
        override fun onRewind() = tap(KeyEvent.KEYCODE_MEDIA_REWIND)
        // The progress bar on the lock screen or a watch (MPRIS SetPosition).
        override fun onSeekTo(pos: Long) {
            stayAwake()
            watcher?.seekTo(pos)
        }
    }

    private fun tap(code: Int) {
        if (!NativeDesk.running) return
        stayAwake()
        NativeDesk.nativeKey(code, 0, true)
        NativeDesk.nativeKey(code, 0, false)
    }

    @Volatile private var app: Context? = null
    private var wake: PowerManager.WakeLock? = null

    /** Long enough for the key to reach the player and its sound to start (which then keeps the phone up). */
    private fun stayAwake() {
        val c = app ?: return
        val w = wake ?: c.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "deskdroid:media-key")
            .apply { setReferenceCounted(false) }
            .also { wake = it }
        w.acquire(KEY_AWAKE_MS)
    }

    private const val KEY_AWAKE_MS = 10_000L

    /** The desktop started. */
    fun start(c: Context) {
        app = c.applicationContext
    }

    /** From the compositor (any thread): protocol.h's NDESK_PLAYING_* (0 none, 1 paused, 2 playing). */
    fun desktopState(playing: Int) {
        main.post { apply(app, playing) }
    }

    /** The desktop stopped. */
    fun stop() {
        watching = false
        try { socket?.shutdownInput() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        main.post { nowPlaying = null; apply(null, 0) }
    }

    private fun apply(c: Context?, playing: Int) {
        if (playing == state && (playing == 0 || session != null)) return
        state = playing
        if (playing == 0 || c == null) {
            session?.run { isActive = false; release() }
            session = null
            shown = null
            notified = null
            (c ?: app)?.let { notifications(it).cancel(NOTIFICATION_ID) }
            return
        }
        val s = session ?: MediaSession(c, "DeskDroid desktop").also {
            it.setCallback(callback, main)
            it.setSessionActivity(openDesktop(c))
            session = it
            shown = null
            notified = null
        }
        show(c, s)
        s.isActive = true
    }

    // ---- what's playing ---------------------------------------------------------

    @Volatile private var watching = false
    @Volatile private var socket: LocalSocket? = null
    @Volatile private var watcher: MprisWatcher? = null
    private var nowPlaying: MprisWatcher.NowPlaying? = null
    private var nowPlayingAt = 0L // SystemClock.elapsedRealtime() of its position
    private var shown: MprisWatcher.NowPlaying? = null // what the session's metadata says

    /**
     * Follows the desktop's players on its session bus ([bus]: the socket of
     * NativeDesk's dbus-daemon), for as long as the desktop runs.
     */
    fun watch(bus: File) {
        if (watching) return
        watching = true
        Thread({
            var quiet = false
            while (watching) {
                try {
                    LocalSocket().use { s ->
                        s.connect(LocalSocketAddress(bus.path, LocalSocketAddress.Namespace.FILESYSTEM))
                        socket = s
                        if (!watching) return@use
                        val client = DBusClient(s.inputStream, s.outputStream)
                        client.connect(android.os.Process.myUid())
                        val w = MprisWatcher(client) { np -> main.post { nowPlaying(np) } }
                        watcher = w
                        w.start()
                        AppLog.i("Desktop media: following the desktop's players for the phone's media controls")
                        quiet = false
                        client.run()
                    }
                } catch (e: Exception) {
                    if (watching && !quiet) AppLog.i("Desktop media: session bus: $e")
                    quiet = true // once, not every retry
                }
                watcher = null
                socket = null
                main.post { nowPlaying(null) }
                if (watching) try { Thread.sleep(2000) } catch (_: InterruptedException) {}
            }
        }, "deskdroid-mpris").apply { isDaemon = true }.start()
    }

    private fun nowPlaying(np: MprisWatcher.NowPlaying?) {
        nowPlaying = np
        nowPlayingAt = SystemClock.elapsedRealtime()
        val c = app ?: return
        session?.let { show(c, it) }
    }

    /** Puts what's playing into the session and the notification. */
    private fun show(c: Context, s: MediaSession) {
        val np = nowPlaying
        val playing = np?.playing ?: (state == 2)
        var actions = ACTIONS
        if (np?.canSeek == true && np.lengthMs > 0) actions = actions or PlaybackState.ACTION_SEEK_TO
        s.setPlaybackState(PlaybackState.Builder()
            .setActions(actions)
            .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                np?.positionMs?.takeIf { it >= 0 } ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                if (playing) 1f else 0f, nowPlayingAt)
            .build())
        // A new song or cover means new metadata; a position or play/pause alone doesn't.
        val old = shown
        if (old == null || np == null || old.copy(positionMs = 0, playing = false) != np.copy(positionMs = 0, playing = false)) {
            shown = np
            s.setMetadata(np?.let { metadata(it, artFor(it)) })
        }
        // Re-post the notification only when what it shows changes: each post
        // redraws the media card in System UI (and wakes a connected watch).
        val card = np?.let { listOf(it.title, it.artist, it.album, it.player, playing, art) }
        if (card != notified) {
            notified = card
            notification(c, s, np, playing)
        }
    }

    private var notified: List<Any?>? = null

    private fun metadata(np: MprisWatcher.NowPlaying, art: Bitmap?): MediaMetadata =
        MediaMetadata.Builder().apply {
            putString(MediaMetadata.METADATA_KEY_TITLE, np.title.ifEmpty { np.player })
            if (np.artist.isNotEmpty()) putString(MediaMetadata.METADATA_KEY_ARTIST, np.artist)
            if (np.album.isNotEmpty()) putString(MediaMetadata.METADATA_KEY_ALBUM, np.album)
            if (np.albumArtist.isNotEmpty()) putString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST, np.albumArtist)
            if (np.lengthMs > 0) putLong(MediaMetadata.METADATA_KEY_DURATION, np.lengthMs)
            if (art != null) {
                putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                putBitmap(MediaMetadata.METADATA_KEY_ART, art)
            }
        }.build()

    // ---- the notification ---------------------------------------------------

    private fun notifications(c: Context) = c.getSystemService(NotificationManager::class.java)

    private fun openDesktop(c: Context) = PendingIntent.getActivity(
        c, 20, Intent(c, NativeDeskActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE)

    private fun button(c: Context, code: Int, icon: Int, title: String) = Notification.Action.Builder(
        android.graphics.drawable.Icon.createWithResource(c, icon), title,
        PendingIntent.getBroadcast(c, code, Intent(c, Button::class.java).putExtra(Button.KEY, code),
            PendingIntent.FLAG_IMMUTABLE)).build()

    /** Android 13 and up draw the controls from the session; older versions show these buttons. */
    private fun notification(c: Context, s: MediaSession, np: MprisWatcher.NowPlaying?, playing: Boolean) {
        val nm = notifications(c)
        if (np == null) { nm.cancel(NOTIFICATION_ID); return }
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Desktop media", NotificationManager.IMPORTANCE_LOW).apply {
            description = "What a desktop app plays, with its controls"
            setShowBadge(false)
        })
        val n = Notification.Builder(c, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(np.title.ifEmpty { np.player })
            .setContentText(np.artist.ifEmpty { np.album })
            .setSubText(np.player)
            .setLargeIcon(artFor(np))
            .setContentIntent(openDesktop(c))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(playing)
            .setShowWhen(false)
            .addAction(button(c, KeyEvent.KEYCODE_MEDIA_PREVIOUS, android.R.drawable.ic_media_previous, "Previous"))
            .addAction(if (playing) button(c, KeyEvent.KEYCODE_MEDIA_PAUSE, android.R.drawable.ic_media_pause, "Pause")
                       else button(c, KeyEvent.KEYCODE_MEDIA_PLAY, android.R.drawable.ic_media_play, "Play"))
            .addAction(button(c, KeyEvent.KEYCODE_MEDIA_NEXT, android.R.drawable.ic_media_next, "Next"))
            .setStyle(Notification.MediaStyle().setMediaSession(s.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
        try { nm.notify(NOTIFICATION_ID, n) } catch (_: SecurityException) { /* notifications are off */ }
    }

    /** The notification's buttons. */
    class Button : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val code = intent.getIntExtra(KEY, 0)
            if (code != 0) tap(code)
        }
        companion object { const val KEY = "key" }
    }

    // ---- covers -------------------------------------------------------------------

    private val loader = Executors.newSingleThreadExecutor { Thread(it, "deskdroid-cover").apply { isDaemon = true } }
    private var artKey: String? = null
    private var art: Bitmap? = null

    /** The cover for [np] if it's loaded; otherwise starts loading it, and shows it once it's there. */
    private fun artFor(np: MprisWatcher.NowPlaying): Bitmap? {
        val key = np.artUrl + "\n" + np.url
        if (key == artKey) return art
        artKey = key
        art = null
        loader.execute {
            val bitmap = try { loadArt(np) } catch (e: Exception) {
                AppLog.i("Desktop media: no cover from ${np.artUrl.take(80)}: $e"); null
            }
            main.post {
                if (artKey != key || bitmap == null) return@post
                art = bitmap
                val c = app ?: return@post
                session?.let { shown = null; show(c, it) }
            }
        }
        return null
    }

    /** From mpris:artUrl (a file, a web address or data:), else the song file's own picture, else a cover file beside it. */
    private fun loadArt(np: MprisWatcher.NowPlaying): Bitmap? {
        val u = np.artUrl
        val bytes: ByteArray? = when {
            u.startsWith("file:") -> Uri.parse(u).path?.let { File(it) }?.takeIf { it.isFile && it.length() < MAX_ART }?.readBytes()
            u.startsWith("/") -> File(u).takeIf { it.isFile && it.length() < MAX_ART }?.readBytes()
            u.startsWith("http://") || u.startsWith("https://") -> download(u)
            u.startsWith("data:") && u.substringBefore(',').endsWith(";base64") ->
                Base64.decode(u.substringAfter(','), Base64.DEFAULT)
            else -> null
        } ?: songPicture(np.url)
        return bytes?.let { scaled(it) }
    }

    private fun download(u: String): ByteArray? {
        val conn = java.net.URL(u).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        return try {
            if (conn.responseCode != 200 || conn.contentLengthLong > MAX_ART) null
            else conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_ART) return null
                }
                out.toByteArray()
            }
        } finally { conn.disconnect() }
    }

    private fun songPicture(url: String): ByteArray? {
        val song = (if (url.startsWith("file:")) Uri.parse(url).path else url.takeIf { it.startsWith("/") })
            ?.let { File(it) }?.takeIf { it.isFile } ?: return null
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(song.path)
            r.embeddedPicture?.let { return it }
        } catch (_: Exception) {
        } finally { r.release() }
        return song.parentFile?.listFiles()?.firstOrNull {
            it.isFile && it.nameWithoutExtension.lowercase() in COVER_NAMES &&
                it.extension.lowercase() in COVER_TYPES && it.length() < MAX_ART
        }?.readBytes()
    }

    /** Small enough for the session's binder calls (Android scales it down further itself). */
    private fun scaled(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= ART_SIZE) sample *= 2
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val big = maxOf(b.width, b.height)
        if (big <= ART_SIZE) return b
        val f = ART_SIZE.toFloat() / big
        return Bitmap.createScaledBitmap(b, (b.width * f).toInt().coerceAtLeast(1), (b.height * f).toInt().coerceAtLeast(1), true)
    }

    private const val CHANNEL = "desktop-media"
    private const val NOTIFICATION_ID = 7
    private const val ART_SIZE = 512
    private const val MAX_ART = 8L * 1024 * 1024
    private val COVER_NAMES = setOf("cover", "folder", "front", "album", "albumart")
    private val COVER_TYPES = setOf("jpg", "jpeg", "png", "webp")
}
