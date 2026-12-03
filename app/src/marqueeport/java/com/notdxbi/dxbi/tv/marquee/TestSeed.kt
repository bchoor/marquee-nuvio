package com.notdxbi.dxbi.tv.marquee

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Debug builds only (tools/screens/tests/home-live.sh): seeds Home with a Continue watching row (the
 * preview library) and a small channel playlist with recently watched channels, on main's code as well as
 * this change's, so the test runs the same on both. Uses only Prefs and the playlist file the app keeps.
 */
object TestSeed {
    /** The library Api.library() answers with in the debug preview (signed out); empty when none was seeded */
    fun library(): List<JSONObject> = Prefs.text("test_library").takeIf { it.isNotEmpty() }?.let { JSONArray(it).objects() }.orEmpty()

    /** "testSlowMs": the preview library answers this much later, so a page's loading moment can be seen */
    suspend fun slow() { Prefs.text("test_slow").toLongOrNull()?.takeIf { it > 0 }?.let { kotlinx.coroutines.delay(it) } }

    fun apply(ctx: Context, i: Intent) {
        if (i.hasExtra("testSlowMs")) Prefs.setText("test_slow", i.getIntExtra("testSlowMs", 0).toString())
        // "testLibrary": two titles part-way through, so Home has a Continue watching row
        // "testShowType": the kind the show's entry was written with (tools/screens/tests/cw-show.sh: not "series")
        if (i.hasExtra("testLibrary")) Prefs.setText("test_library", JSONArray()
            .put(entry("tt0903747", i.getStringExtra("testShowType") ?: "series", "Breaking Bad", "tt0903747:1:2", "2026-11-30T10:00:00.000Z"))
            .put(entry("tt0111161", "movie", "The Shawshank Redemption", "tt0111161", "2026-11-29T10:00:00.000Z"))
            .toString())
        // "testWatchlist": two films on My List, nothing in progress (tools/screens/tests/poster-cards.sh)
        if (i.hasExtra("testWatchlist")) Prefs.setText("test_library", JSONArray()
            .put(JSONObject().put("_id", "tt30144839").put("type", "movie").put("name", "Film In Cinemas").put("poster", "").put("removed", false).put("temp", false).put("_mtime", "2026-11-30T10:00:00.000Z"))
            .put(JSONObject().put("_id", "tt26581740").put("type", "movie").put("name", "Film Streaming").put("poster", "").put("removed", false).put("temp", false).put("_mtime", "2026-11-29T10:00:00.000Z"))
            .toString())
        // "testLive": a base URL serving test.mp4 and logo.png; four channels, three of them watched (C3 newest)
        i.getStringExtra("testLive")?.let { base ->
            val m3u = StringBuilder("#EXTM3U\n")
            for (n in 1..4) m3u.append("#EXTINF:-1 tvg-id=\"c$n\" tvg-logo=\"$base/logo.png\" group-title=\"US News\",Channel $n\n$base/test.mp4\n")
            File(ctx.filesDir, "live-playlist.m3u").writeText(m3u.toString())
            Prefs.setText("live_playlist", "$base/playlist.m3u")
            Prefs.setText("live_recent", i.getStringExtra("testLiveRecent") ?: "US News|c3\nUS News|c1\nUS News|c2")
        }
    }

    private fun entry(id: String, type: String, name: String, video: String, last: String) = JSONObject()
        .put("_id", id).put("type", type).put("name", name).put("poster", "").put("removed", false).put("temp", false)
        .put("_mtime", last)
        .put("state", JSONObject().put("timeOffset", 600_000).put("duration", 3_000_000).put("lastWatched", last).put("video_id", video))
}
