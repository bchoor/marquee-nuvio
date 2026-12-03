package com.notdxbi.dxbi.tv.marquee

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Rotten Tomatoes and Metacritic scores by IMDb id. With a Marquee server they come from it (its key,
 * its cache, its daily allowance); the key typed in Settings is only the fallback when the server
 * can't answer, or when there is no server.
 * Each title is looked up once and kept on the TV for the days set in Settings, so rows reuse the
 * cache. A free key allows a limited number of lookups a day: Marquee stops at [DAILY_STOP].
 */
object Omdb {
    /** [imdb]: OMDb's IMDb rating, for titles whose details have none (shows) */
    class Scores(val rt: String, val mc: String, val imdb: String = "")

    sealed class Test {
        class Works(val rt: String?) : Test()
        class Rejected(val why: String) : Test()
        class Unreachable(val why: String) : Test()
    }

    private const val DAILY_STOP = 900
    private val memory = ConcurrentHashMap<String, Scores>()
    private val asking = ConcurrentHashMap.newKeySet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val limit = Semaphore(3)
    private var cache: android.content.SharedPreferences? = null

    fun init(context: Context) { cache = context.applicationContext.getSharedPreferences("omdb", Context.MODE_PRIVATE) }

    fun clear(context: Context) {
        memory.clear()
        context.getSharedPreferences("omdb", Context.MODE_PRIVATE).edit().clear().apply()
    }

    val enabled get() = (MarqueeServer.connected || Prefs.omdbKey.isNotEmpty() || stub != null) && (Prefs.showRt || Prefs.showMc || Prefs.showImdb)

    /** Debug builds only: `setprop debug.marquee.omdb "94%|92|8.9"` answers every title with these scores, for the emulator check */
    private val stub get() = debugProp("omdb").split('|').takeIf { it.size == 3 }?.let { Scores(it[0], it[1], it[2]) }

    /** "🍅 92%" and "Metacritic 80", as switched on in Settings: empty until the title is looked up */
    fun labels(id: String): List<String> {
        val o = known(id) ?: return emptyList()
        return listOfNotNull(
            o.rt.takeIf { it.isNotEmpty() && Prefs.showRt }?.let { "🍅 $it" },
            o.mc.takeIf { it.isNotEmpty() && Prefs.showMc }?.let { "Metacritic $it" },
        )
    }

    private fun imdbOf(id: String) = id.substringBefore(':').takeIf { it.startsWith("tt") }

    /** The scores already known for a title (from memory or the TV's cache), else null */
    fun known(id: String): Scores? {
        val tt = imdbOf(id) ?: return null
        stub?.let { return it }
        memory[tt]?.let { return it }
        val saved = cache?.getString(tt, null) ?: return null
        val parts = saved.split('|')
        // saved before the IMDb rating was kept (3 parts): looked up again once
        if (parts.size < 4) return null
        val age = System.currentTimeMillis() - (parts[2].toLongOrNull() ?: 0)
        if (age > Prefs.cacheDays * 86_400_000L) return null
        return Scores(parts[0], parts[1], parts[3]).also { memory[tt] = it }
    }

    /** Looks the title up when it isn't known yet, then calls [done] on the main thread */
    fun fetch(id: String, done: () -> Unit) {
        if (!enabled) return
        val tt = imdbOf(id) ?: return
        if (known(id) != null || !asking.add(tt)) return
        scope.launch {
            val s = limit.withPermit { withContext(Dispatchers.IO) { lookup(tt) } }
            asking.remove(tt)
            if (s == null) return@launch
            memory[tt] = s
            cache?.edit()?.putString(tt, "${s.rt}|${s.mc}|${System.currentTimeMillis()}|${s.imdb}")?.apply()
            done()
        }
    }

    /** One lookup with a new key (The Shawshank Redemption), before it's saved */
    suspend fun test(key: String): Test = withContext(Dispatchers.IO) {
        try {
            val r = Api.http.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
                .newCall(Request.Builder().url("https://www.omdbapi.com/?i=tt0111161&apikey=${java.net.URLEncoder.encode(key, "UTF-8")}").build()).execute()
            r.use {
                val body = it.body?.string().orEmpty()
                val json = try { JSONObject(body) } catch (_: Exception) { null }
                when {
                    json?.optString("Response") == "True" -> Test.Works(read(json).rt.ifEmpty { null })
                    json != null -> Test.Rejected(json.optString("Error", "HTTP ${it.code}"))
                    else -> Test.Rejected("HTTP ${it.code}")
                }
            }
        } catch (e: Exception) { Test.Unreachable(e.message ?: "no answer") }
    }

    private sealed class Answer {
        class Got(val s: Scores) : Answer()
        object Ask : Answer() // the server can't answer: ask OMDb directly if a key is set
        object Stop : Answer() // no scores, or the server's daily stop: don't ask anywhere today
    }

    /** The server first; the TV's own key only when the server can't answer */
    private fun lookup(tt: String): Scores? {
        if (MarqueeServer.connected) when (val a = fromServer(tt)) {
            is Answer.Got -> return a.s
            Answer.Stop -> return null
            Answer.Ask -> {}
        }
        val key = Prefs.omdbKey
        if (key.isEmpty() || !countToday()) return null
        val json = call(key, tt) ?: return null
        return if (json.optString("Response") == "True") read(json) else null
    }

    /** GET /omdb/{tt}.json on the server: {"imdb": "8.9", "rt": "92%", "mc": "80"} */
    private fun fromServer(tt: String): Answer = try {
        MarqueeServer.http.newCall(Request.Builder().url(MarqueeServer.normal(MarqueeServer.address) + "/omdb/$tt.json").build()).execute().use { r ->
            when {
                r.isSuccessful -> JSONObject(r.body?.string().orEmpty()).let { Answer.Got(Scores(it.optString("rt"), it.optString("mc"), it.optString("imdb"))) }
                // looked up, nothing there (a server without an OMDb key says so without this header)
                r.code == 404 && r.header("X-Server-Cache") != null -> Answer.Stop
                r.code == 429 -> Answer.Stop
                else -> Answer.Ask
            }
        }
    } catch (_: Exception) { Answer.Ask }

    private fun call(key: String, tt: String): JSONObject? = try {
        Api.http.newCall(Request.Builder().url("https://www.omdbapi.com/?i=$tt&apikey=${java.net.URLEncoder.encode(key, "UTF-8")}").build()).execute().use {
            JSONObject(it.body?.string().orEmpty())
        }
    } catch (_: Exception) { null }

    private fun read(json: JSONObject): Scores {
        val ratings = json.optJSONArray("Ratings").objects()
        val rt = ratings.firstOrNull { it.optString("Source") == "Rotten Tomatoes" }?.optString("Value").orEmpty()
        val mc = json.optString("Metascore").takeIf { it.isNotEmpty() && it != "N/A" }.orEmpty()
        val imdb = json.optString("imdbRating").takeIf { it.isNotEmpty() && it != "N/A" }.orEmpty()
        return Scores(rt, mc, imdb)
    }

    /** Counts a lookup against today's allowance; false once it's used up */
    @Synchronized private fun countToday(): Boolean {
        val c = cache ?: return true
        val day = System.currentTimeMillis() / 86_400_000L
        val n = if (c.getLong("_day", -1) == day) c.getInt("_count", 0) else 0
        if (n >= DAILY_STOP) return false
        c.edit().putLong("_day", day).putInt("_count", n + 1).apply()
        return true
    }
}
