package io.deskdroid.app

/**
 * Follows the desktop's media players (MPRIS on the session bus) and says
 * what the one in charge is playing: the player playing (the last to start,
 * if several), else the last one that played, else any. That's the player
 * KWin sends the phone's media keys to (nativedesk_bridge.cpp's target()),
 * so the title on a watch or car stereo is the song its buttons control.
 *
 * Plain Kotlin on a [DBusClient]; every call back runs on its reading thread.
 */
class MprisWatcher(private val bus: DBusClient, private val changed: (NowPlaying?) -> Unit) {
    data class NowPlaying(
        val player: String,      // the player's name (Identity), e.g. "Sasha"
        val title: String,
        val artist: String,
        val album: String,
        val albumArtist: String,
        val artUrl: String,      // mpris:artUrl (file:, http(s): or data:), or ""
        val url: String,         // xesam:url, the track itself, or ""
        val lengthMs: Long,      // 0 when unknown
        val positionMs: Long,    // at the moment this was made; -1 when unknown
        val playing: Boolean,
        val canSeek: Boolean,
    )

    private class Player(val name: String) {
        var identity = ""
        var status = ""
        var metadata: Map<*, *> = emptyMap<Any, Any>()
        var positionUs = -1L
        var positionAt = 0L // System.nanoTime() of positionUs
        var canSeek = false
    }

    private val players = LinkedHashMap<String, Player>() // by unique name (the owner)
    private var lastActive = ""
    private var last: NowPlaying? = null
    private var lastAt = 0L

    fun start() {
        bus.onSignal = ::signal
        match("type='signal',sender='$BUS',interface='$BUS',member='NameOwnerChanged',arg0namespace='org.mpris.MediaPlayer2'")
        match("type='signal',interface='$PROPS',member='PropertiesChanged',path='$PATH'")
        match("type='signal',interface='$PLAYER',member='Seeked',path='$PATH'")
        bus.call(BUS, BUS_PATH, BUS, "ListNames") { r ->
            @Suppress("UNCHECKED_CAST")
            for (name in (r.body.firstOrNull() as? List<String>).orEmpty()) {
                if (!name.startsWith(PREFIX)) continue
                bus.call(BUS, BUS_PATH, BUS, "GetNameOwner", "s", listOf(name)) { o ->
                    (o.body.firstOrNull() as? String)?.let { add(name, it) }
                }
            }
        }
    }

    private fun match(rule: String) = bus.call(BUS, BUS_PATH, BUS, "AddMatch", "s", listOf(rule))

    private fun signal(m: DBusClient.Message) {
        when (m.member) {
            "NameOwnerChanged" -> {
                val name = m.body.getOrNull(0) as? String ?: return
                val old = m.body.getOrNull(1) as? String ?: ""
                val new = m.body.getOrNull(2) as? String ?: ""
                if (!name.startsWith(PREFIX)) return
                if (old.isNotEmpty()) { players.remove(old); if (lastActive == old) lastActive = "" }
                if (new.isNotEmpty()) add(name, new)
                report()
            }
            "PropertiesChanged" -> {
                val p = players[m.sender] ?: return
                val iface = m.body.getOrNull(0) as? String
                val props = m.body.getOrNull(1) as? Map<*, *> ?: return
                @Suppress("UNCHECKED_CAST")
                val invalidated = m.body.getOrNull(2) as? List<String> ?: emptyList()
                when (iface) {
                    // Volume, Position and the like change often and show nowhere on the phone.
                    PLAYER -> if (props.keys.any { it in WATCHED } || invalidated.any { it in WATCHED }) {
                        val track = trackOf(p)
                        apply(m.sender!!, p, props)
                        if ("Metadata" in invalidated || "PlaybackStatus" in invalidated) getAll(m.sender, p)
                        // A new song or play/pause moves the position: ask again.
                        else if (props.containsKey("PlaybackStatus") || trackOf(p) != track) position(m.sender, p)
                    }
                    ROOT -> (props["Identity"] as? String)?.let { p.identity = it; report() }
                }
            }
            "Seeked" -> {
                val p = players[m.sender] ?: return
                p.positionUs = (m.body.getOrNull(0) as? Long) ?: return
                p.positionAt = System.nanoTime()
                report()
            }
        }
    }

    private fun add(name: String, owner: String) {
        if (players.containsKey(owner)) return
        val p = Player(name)
        players[owner] = p
        getAll(owner, p)
        bus.call(owner, PATH, PROPS, "Get", "ss", listOf(ROOT, "Identity")) { r ->
            (r.body.firstOrNull() as? String)?.let { p.identity = it; report() }
        }
        report()
    }

    private fun getAll(owner: String, p: Player) {
        bus.call(owner, PATH, PROPS, "GetAll", "s", listOf(PLAYER)) { r ->
            if (players[owner] !== p) return@call
            (r.body.firstOrNull() as? Map<*, *>)?.let { apply(owner, p, it) }
            (r.body.firstOrNull() as? Map<*, *>)?.get("Position")?.let { (it as? Long)?.let { us -> p.positionUs = us; p.positionAt = System.nanoTime() } }
            report()
        }
    }

    private fun position(owner: String, p: Player) {
        bus.call(owner, PATH, PROPS, "Get", "ss", listOf(PLAYER, "Position")) { r ->
            if (players[owner] !== p) return@call
            (r.body.firstOrNull() as? Long)?.let { p.positionUs = it; p.positionAt = System.nanoTime() }
            report()
        }
        report()
    }

    private fun apply(owner: String, p: Player, props: Map<*, *>) {
        (props["PlaybackStatus"] as? String)?.let { s ->
            if (s == "Playing" && p.status != s) lastActive = owner
            if (s != p.status) {
                // Keep the position counting the right way across the change.
                p.positionUs = positionUs(p); p.positionAt = System.nanoTime()
            }
            p.status = s
        }
        (props["Metadata"] as? Map<*, *>)?.let {
            val track = trackOf(p)
            p.metadata = it
            // A new song starts at the top, until the player says otherwise.
            if (trackOf(p) != track) { p.positionUs = 0; p.positionAt = System.nanoTime() }
        }
        (props["CanSeek"] as? Boolean)?.let { p.canSeek = it }
        report()
    }

    private fun trackOf(p: Player) = p.metadata["mpris:trackid"] ?: p.metadata["xesam:title"]

    private fun positionUs(p: Player): Long {
        if (p.positionUs < 0) return -1
        if (p.status != "Playing") return p.positionUs
        return p.positionUs + (System.nanoTime() - p.positionAt) / 1000
    }

    private fun target(): String? {
        if (players[lastActive]?.status == "Playing") return lastActive
        players.entries.firstOrNull { it.value.status == "Playing" }?.let { return it.key }
        if (players.containsKey(lastActive)) return lastActive
        return players.keys.firstOrNull()
    }

    @Volatile private var seekable: Pair<String, String>? = null // owner and track id, for seekTo

    /** Moves the player in charge to [ms] into its song (MPRIS SetPosition); any thread. */
    fun seekTo(ms: Long) {
        val (owner, track) = seekable ?: return
        bus.call(owner, PATH, PLAYER, "SetPosition", "ox", listOf(track, ms.coerceAtLeast(0) * 1000))
    }

    private fun report() {
        val owner = target()
        seekable = owner?.let { o -> players[o]?.takeIf { it.canSeek }?.let { p -> (p.metadata["mpris:trackid"] as? String)?.let { o to it } } }
        val now = owner?.let { players[it] }?.let { p ->
            val md = p.metadata
            fun text(key: String): String = when (val v = md[key]) {
                is String -> v
                is List<*> -> v.filterIsInstance<String>().joinToString(", ")
                else -> ""
            }
            val length = when (val v = md["mpris:length"]) { is Number -> v.toLong() / 1000; else -> 0L }
            val pos = positionUs(p)
            NowPlaying(
                player = p.identity.ifEmpty { p.name.removePrefix(PREFIX).substringBefore('.').replaceFirstChar { it.uppercase() } },
                title = text("xesam:title"),
                artist = text("xesam:artist"),
                album = text("xesam:album"),
                albumArtist = text("xesam:albumArtist"),
                artUrl = text("mpris:artUrl"),
                url = text("xesam:url"),
                lengthMs = length,
                positionMs = if (pos < 0) -1 else pos / 1000,
                playing = p.status == "Playing",
                canSeek = seekable != null,
            )
        }
        // The position keeps moving by itself: only a jump is news.
        val prev = last
        if (now == prev) return
        if (now != null && prev != null && now.copy(positionMs = 0) == prev.copy(positionMs = 0) &&
            now.positionMs >= 0 && prev.positionMs >= 0) {
            val expected = prev.positionMs + if (prev.playing) (System.nanoTime() - lastAt) / 1_000_000 else 0
            if (kotlin.math.abs(now.positionMs - expected) < 1500) return
        }
        last = now
        lastAt = System.nanoTime()
        changed(now)
    }

    companion object {
        private const val BUS = DBusClient.BUS
        private const val BUS_PATH = DBusClient.BUS_PATH
        private const val PROPS = "org.freedesktop.DBus.Properties"
        private const val PREFIX = "org.mpris.MediaPlayer2."
        private const val PATH = "/org/mpris/MediaPlayer2"
        private const val ROOT = "org.mpris.MediaPlayer2"
        private const val PLAYER = "org.mpris.MediaPlayer2.Player"
        private val WATCHED = setOf("PlaybackStatus", "Metadata", "CanSeek")
    }
}
