package com.notdxbi.dxbi.tv.marquee

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Sources that turned out dead (a takedown, a fake, a link that answers "none playable"), kept by the
 * source's key for a week. A dead source sorts last in the play order and its card carries a red DOWN chip, but
 * it stays pickable by hand: a takedown can be undone, and a source that plays is cleared again.
 */
object DeadSources {
    private const val PREF = "dead_sources"
    private const val KEEP_MS = 7L * 24 * 60 * 60 * 1000
    private var known: MutableMap<String, Long>? = null

    @Synchronized private fun map(): MutableMap<String, Long> {
        known?.let { return it }
        val now = System.currentTimeMillis()
        val loaded = HashMap<String, Long>()
        try {
            val j = JSONObject(Prefs.text(PREF).ifEmpty { "{}" })
            for (k in j.keys()) { val at = j.optLong(k); if (now - at < KEEP_MS) loaded[k] = at }
        } catch (_: Exception) { }
        known = loaded
        return loaded
    }

    @Synchronized fun isDead(key: String): Boolean = map()[key]?.let { System.currentTimeMillis() - it < KEEP_MS } == true

    @Synchronized fun mark(key: String) {
        val now = System.currentTimeMillis()
        map()[key] = now
        save()
        send(JSONObject().put(key, JSONObject().put("at", now).put("dead", true)))
    }

    @Synchronized fun clear(key: String) {
        if (map().remove(key) != null) {
            save()
            send(JSONObject().put(key, JSONObject().put("at", System.currentTimeMillis()).put("dead", false)))
        }
    }

    // ---- Shared by every TV through the Marquee server (GET/POST /dead-sources), per source, not per profile ----

    private val JSON = "application/json".toMediaType()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun send(marks: JSONObject) {
        if (!MarqueeServer.connected || marks.length() == 0) return
        val body = JSONObject().put("marks", marks).toString()
        scope.launch {
            try { MarqueeServer.http.newCall(Request.Builder().url(MarqueeServer.normal(MarqueeServer.address) + "/dead-sources").post(body.toRequestBody(JSON)).build()).execute().close() } catch (_: Exception) {}
        }
    }

    /**
     * Takes the server's marks (the newer mark or clear wins) and sends it the marks it lacks, such as
     * those made while it was down; true when a source's mark changed here. Without a server, or with it
     * down, this TV's own marks stand.
     */
    suspend fun pull(): Boolean = withContext(Dispatchers.IO) {
        if (!MarqueeServer.connected) return@withContext false
        val theirs = try {
            MarqueeServer.http.newCall(Request.Builder().url(MarqueeServer.normal(MarqueeServer.address) + "/dead-sources")
                .cacheControl(CacheControl.FORCE_NETWORK).build()).execute().use { r ->
                if (!r.isSuccessful) null else JSONObject(r.body?.string().orEmpty()).optJSONObject("marks")
            }
        } catch (_: Exception) { null } ?: return@withContext false
        val now = System.currentTimeMillis()
        val missing = JSONObject()
        val changed = synchronized(this@DeadSources) {
            val mine = map()
            val before = mine.keys.toSet()
            for (k in theirs.keys()) {
                val o = theirs.optJSONObject(k) ?: continue
                val at = o.optLong("at")
                val local = mine[k]
                if (o.optBoolean("dead")) { if (now - at < KEEP_MS && (local == null || local < at)) mine[k] = at }
                else if (local != null && local < at) mine.remove(k)
            }
            for ((k, at) in mine) if ((theirs.optJSONObject(k)?.optLong("at") ?: 0L) < at) missing.put(k, JSONObject().put("at", at).put("dead", true))
            save()
            before != mine.keys
        }
        send(missing)
        changed
    }

    /** Debug test hook (HomeActivity "testReset"): forget every dead source */
    @Synchronized fun reset() { known = HashMap(); save() }

    private fun save() {
        val j = JSONObject()
        for ((k, at) in map()) j.put(k, at)
        Prefs.setText(PREF, j.toString())
    }

    /** How a source is named in a Toast: "4K DV · GLHF" (resolution and picture, then its release group, else its add-on) */
    fun label(s: Source): String {
        val picture = listOf(s.resLabel.takeIf { it != "?" }.orEmpty(), s.pictureLabel.takeIf { it != "SDR" }.orEmpty()).filter { it.isNotEmpty() }.joinToString(" ")
        return listOf(picture, s.group.ifEmpty { TitleActivity.short(s.addon.name) }).filter { it.isNotEmpty() }.joinToString(" · ")
    }
}
