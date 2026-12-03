package com.notdxbi.dxbi.tv.marquee

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import com.notdxbi.dxbi.tv.BuildConfig
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The TV home screen's Continue watching row (Android TV's Watch Next, which Google TV shows), Bikram 2026-11-29.
 * One card per title: a film, or the show for an episode. It follows the resume spot:
 * - a film or episode left part-way is a Continue card at its spot;
 * - an episode finished becomes a Next card for the episode after it;
 * - a film finished (90%) or marked Watched, or an episode marked watched, loses its card.
 * The card opens Marquee on that title and plays it (HomeActivity, [ACTION]), where the title page resumes at the spot.
 * Android 8 and newer only. Every provider call runs off the main thread and any failure is ignored, so a TV
 * without the provider (Fire OS) is left as it was.
 */
object WatchNext {
    const val ACTION = "com.bchoor.marquee.WATCH_NEXT"
    private const val KEY = "watch_next"
    private const val TAG = "MarqueeWatchNext"
    private val worker = Executors.newSingleThreadExecutor()
    private var app: Context? = null

    fun init(context: Context) { app = context.applicationContext }

    private val on get() = Build.VERSION.SDK_INT >= 26 && app != null

    /** Left part-way: [videoId] at [ms] of [durationMs] (an episode's card stands for its show) */
    fun progress(item: Item, videoId: String, ms: Long, durationMs: Long) {
        if (!on || item.id.isEmpty() || videoId.isEmpty()) return
        run { put(item, videoId, TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE, ms, durationMs, "") }
    }

    /** An episode of [show] finished: its card becomes the next one, from the start */
    fun upNext(show: Item, next: Play.Next) {
        if (!on || show.id.isEmpty() || next.videoId.isEmpty()) return
        run { put(show, next.videoId, TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT, 0, 0, next.thumbnail) }
    }

    /** [videoId] finished or marked watched: the card showing it goes */
    fun remove(videoId: String) {
        if (!on || videoId.isEmpty()) return
        run {
            val map = cards()
            val title = map.keys().asSequence().firstOrNull { map.optJSONObject(it)?.optString("v") == videoId } ?: return@run
            map.optJSONObject(title)?.optLong("p")?.takeIf { it > 0 }?.let { id ->
                app!!.contentResolver.delete(TvContractCompat.buildWatchNextProgramUri(id), null, null)
            }
            map.remove(title)
            Prefs.setText(KEY, map.toString())
        }
    }

    private fun cards(): JSONObject = try { JSONObject(Prefs.text(KEY).ifEmpty { "{}" }) } catch (_: Exception) { JSONObject() }

    private fun run(work: () -> Unit) = worker.execute {
        try { work(); if (BuildConfig.DEBUG) logRows() } catch (t: Throwable) { if (BuildConfig.DEBUG) android.util.Log.w(TAG, "failed: $t") }
    }

    private fun put(item: Item, videoId: String, kind: Int, ms: Long, durationMs: Long, still: String) {
        val ctx = app ?: return
        val episode = item.type == "series"
        val parts = videoId.split(':')
        val intent = Intent(ctx, HomeActivity::class.java).setAction(ACTION)
            .putExtra("id", item.id).putExtra("type", item.type).putExtra("name", item.name)
            .putExtra("poster", item.poster).putExtra("background", item.background)
            .putExtra("description", item.description).putExtra("year", item.year).putExtra("videoId", if (episode) videoId else "")
        val art = listOf(still, item.background, item.poster).firstOrNull { it.startsWith("http") }
        val b = WatchNextProgram.Builder()
            .setWatchNextType(kind)
            .setType(if (episode) TvContractCompat.PreviewProgramColumns.TYPE_TV_EPISODE else TvContractCompat.PreviewProgramColumns.TYPE_MOVIE)
            .setTitle(item.name)
            .setDescription(item.description)
            .setLastEngagementTimeUtcMillis(System.currentTimeMillis())
            .setLastPlaybackPositionMillis(ms.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
            .setDurationMillis(durationMs.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
            .setContentId(videoId)
            .setInternalProviderId(item.id)
            .setIntent(intent)
        if (episode && parts.size >= 3) {
            parts[parts.size - 2].toIntOrNull()?.let { b.setSeasonNumber(it) }
            parts.last().toIntOrNull()?.let { b.setEpisodeNumber(it) }
        }
        if (art != null) b.setPosterArtUri(Uri.parse(art)).setPosterArtAspectRatio(
            if (art == item.poster) TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_2_3 else TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9)
        val values = b.build().toContentValues()
        val map = cards()
        val known = map.optJSONObject(item.id)?.optLong("p") ?: 0L
        // the card already there is updated; one removed from the home screen (or never made) is made again
        val updated = known > 0 && ctx.contentResolver.update(TvContractCompat.buildWatchNextProgramUri(known), values, null, null) > 0
        val id = if (updated) known else ctx.contentResolver.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, values)?.let { ContentUris.parseId(it) } ?: return
        map.put(item.id, JSONObject().put("p", id).put("v", videoId))
        Prefs.setText(KEY, map.toString())
        if (BuildConfig.DEBUG) android.util.Log.i(TAG, "intent ${intent.toUri(Intent.URI_INTENT_SCHEME)}")
    }

    /** Debug builds: Marquee's own rows, as the provider holds them (tools/screens/tests/watch-next.sh reads this) */
    private fun logRows() {
        val ctx = app ?: return
        val rows = mutableListOf<String>()
        ctx.contentResolver.query(TvContractCompat.WatchNextPrograms.CONTENT_URI, null, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val p = WatchNextProgram.fromCursor(c)
                val kind = when (p.watchNextType) {
                    TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE -> "CONTINUE"
                    TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT -> "NEXT"
                    else -> "TYPE${p.watchNextType}"
                }
                rows += "$kind ${p.contentId} ${p.lastPlaybackPositionMillis}"
            }
        }
        android.util.Log.i(TAG, "rows: ${rows.joinToString(" | ")}")
    }
}
