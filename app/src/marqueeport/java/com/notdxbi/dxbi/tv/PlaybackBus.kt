package com.notdxbi.dxbi.tv

import android.content.Context
import android.content.pm.PackageManager
import org.json.JSONObject

/**
 * The player tells the main screen where it is, so Stremio keeps the watch progress.
 *
 * The stream being played and how it closed are kept here rather than in the page or the main
 * screen: Android can restart the page (and MainActivity recreates itself) while a video plays,
 * and the restarted page picks them up from here.
 */
object PlaybackBus {
    interface Listener {
        fun onProgress(positionMs: Long, durationMs: Long, paused: Boolean)
        fun onClosed()
        fun onPartyTick(positionMs: Long, durationMs: Long, paused: Boolean, buffering: Boolean, rate: Float)
        fun onPartyLeave()
        /** The player went to the background on purpose (Home, TV off): not an interruption */
        fun onLeft() {}
        /** The first picture of a source is on screen: it plays */
        fun onFirstFrame() {}
        /** The last source Play tried is dead and no other is tried by itself: it is marked and the viewer is told to pick */
        fun onDeadFinal() {}
    }

    /** The open player, for what the page's watch party asks of it */
    @Volatile
    var player: PlayerActivity? = null

    @Volatile
    var listener: Listener? = null

    /** What the page handed to the player (its route and video included), while it plays */
    @Volatile
    var activePlayback: String? = null
        private set

    @Volatile
    private var pendingClose: String? = null

    fun started(json: String) {
        activePlayback = json
        pendingClose = null
    }

    fun closed(positionMs: Long, durationMs: Long, ended: Boolean, error: String?, next: Boolean = false, auto: Boolean = false, dead: Boolean = false, switch: Boolean = false) {
        val stream = try { JSONObject(activePlayback ?: "{}") } catch (_: Exception) { JSONObject() }
        pendingClose = JSONObject()
            .put("timeMs", positionMs)
            .put("durationMs", durationMs)
            .put("ended", ended)
            .put("next", next)
            .put("auto", auto)
            // the source is dead (taken down, fake): Play marks it and tries the next one from this spot (timeMs)
            .put("dead", dead)
            // a source was picked in the Sources panel over the player: Play starts it from this spot
            .put("switch", switch)
            .put("error", error ?: JSONObject.NULL)
            .put("hash", stream.optString("hash"))
            .put("videoId", stream.optString("videoId"))
            .toString()
        activePlayback = null
        listener?.onClosed()
    }

    /** The player stopped with the app still running (Home, TV off) */
    fun left() { listener?.onLeft() }

    @Synchronized
    fun takePendingClose(): String? = pendingClose.also { pendingClose = null }
}

object BuildConfigVersion {
    fun name(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
    } catch (_: PackageManager.NameNotFoundException) {
        "0"
    }
}
