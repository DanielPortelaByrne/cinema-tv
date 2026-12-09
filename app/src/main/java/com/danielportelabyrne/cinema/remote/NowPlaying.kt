package com.danielportelabyrne.cinema.remote

import org.json.JSONObject

/**
 * What the TV's player has on screen right now, for the paired Life OS phone (GET /lifeos/now-playing).
 * The player updates it on start, play/pause and stop; reads never touch the player itself.
 */
object NowPlaying {
    private data class Snap(
        val title: String, val season: Int?, val episode: Int?, val live: Boolean,
        val positionMs: Long, val durationMs: Long, val playing: Boolean, val at: Long,
    )

    @Volatile private var snap: Snap? = null

    fun update(title: String, season: Int?, episode: Int?, live: Boolean, positionMs: Long, durationMs: Long, playing: Boolean) {
        if (title.isBlank()) return
        snap = Snap(title, season, episode, live, positionMs.coerceAtLeast(0), durationMs.coerceAtLeast(0), playing, System.currentTimeMillis())
    }

    fun clear() { snap = null }

    fun json(now: Long = System.currentTimeMillis()): String {
        val s = snap ?: return JSONObject().put("state", "idle").toString()
        val pos = if (s.playing) s.positionMs + (now - s.at) else s.positionMs
        return JSONObject()
            .put("state", if (s.playing) "playing" else "paused")
            .put("title", s.title)
            .put("live", s.live)
            .apply { s.season?.let { put("season", it) }; s.episode?.let { put("episode", it) } }
            .put("positionMs", if (s.durationMs > 0) pos.coerceAtMost(s.durationMs) else pos)
            .put("durationMs", s.durationMs)
            .put("updatedAt", s.at)
            .toString()
    }
}
