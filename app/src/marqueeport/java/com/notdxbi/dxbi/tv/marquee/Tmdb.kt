package com.notdxbi.dxbi.tv.marquee

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Browsing rows from TMDB: trending, popular, top rated and the best of a genre, plus
 * "More like this" for a title. Through your Marquee server when one is set (it holds the key), else
 * with the key typed in Settings; with neither, these rows are simply left out. No key is built in.
 *
 * TMDB lists name titles by TMDB id, while sources, the library and ratings go by IMDb id, so
 * each title's IMDb id is looked up once and kept on the TV (it never changes).
 */
object Tmdb {
    private const val API = "https://api.themoviedb.org/3"
    private const val IMG = "https://image.tmdb.org/t/p/"
    /** The key pasted in Settings (the short API Key or the long Read Access Token) */
    private val token get() = Prefs.text("tmdb_key")
    /** marquee-server, when one is set, holds the key and answers TMDB for us (its /tmdb/3 pass-through, cached) */
    private val viaServer get() = MarqueeServer.connected
    val enabled get() = token.isNotEmpty() || viaServer || Api.preview

    /** One lookup with a pasted key (Fight Club), before it's saved: null when it works, else why not */
    suspend fun test(key: String): String? = withContext(Dispatchers.IO) {
        try {
            http.newCall(request("$API/movie/550", key)).execute().use { r ->
                when { r.isSuccessful -> null; r.code == 401 -> "TMDB rejected it"; else -> "TMDB said ${r.code}" }
            }
        } catch (e: Exception) { "couldn't reach TMDB (${e.message})" }
    }

    /** A long token goes in the Authorization header; a short API Key goes in the address */
    private fun request(url: String, key: String): Request =
        if (key.length > 40) Request.Builder().url(url).header("Authorization", "Bearer $key").header("accept", "application/json").build()
        else Request.Builder().url(url + (if ('?' in url) "&" else "?") + "api_key=$key").header("accept", "application/json").build()

    private val http by lazy { Api.http.newBuilder().callTimeout(12, TimeUnit.SECONDS).build() }
    private val limit = Semaphore(8)
    private val imdbMemory = ConcurrentHashMap<String, String>()
    private var cache: android.content.SharedPreferences? = null

    fun init(context: Context) { cache = context.applicationContext.getSharedPreferences("tmdb_ids", Context.MODE_PRIVATE) }

    /** One Home row: its title, the TMDB path, and Stremio's type for it */
    private class List(val title: String, val path: String, val type: String)

    private const val COMEDY = 35
    private val LISTS = listOf(
        List("Trending Movies", "/trending/movie/week", "movie"),
        List("Trending Shows", "/trending/tv/week", "series"),
        List("Popular Bollywood", "/discover/movie?with_original_language=hi&sort_by=popularity.desc&vote_count.gte=50", "movie"),
        List("Best Comedies", discover("movie", COMEDY), "movie"),
        List("Best Comedy Shows", discover("tv", COMEDY), "series"),
        List("Top Rated Movies", "/movie/top_rated", "movie"),
        List("Top Rated Shows", "/tv/top_rated", "series"),
        List("Best Thrillers", discover("movie", 53), "movie"),
        List("Best Sci-Fi", discover("movie", 878), "movie"),
        List("Best Action", discover("movie", 28), "movie"),
        List("Best Crime Shows", discover("tv", 80), "series"),
        List("Best Documentaries", discover("movie", 99), "movie"),
    )

    /** The genre's best by score, among titles enough people rated */
    private fun discover(kind: String, genre: Int) =
        "/discover/$kind?with_genres=$genre&sort_by=vote_average.desc&vote_count.gte=${if (kind == "movie") 2000 else 500}"

    private suspend fun call(path: String): JSONObject? = withContext(Dispatchers.IO) {
        // the emulator walk (debug build, signed out): sample answers from the debug assets, so Discover has posters
        if (Api.preview && token.isEmpty() && !viaServer) return@withContext previewCall(path)
        val tail = path + (if ('?' in path) "&" else "?") + "language=en-US"
        // the server first (the key stays there); the key typed on this TV only when there's no server or it can't answer
        if (viaServer) get(Request.Builder().url(MarqueeServer.normal(MarqueeServer.address) + "/tmdb/3" + tail).header("accept", "application/json").build())
            ?.let { return@withContext it }
        if (token.isEmpty()) null else get(request(API + tail, token))
    }

    private suspend fun get(req: Request): JSONObject? = try {
        limit.withPermit {
            http.newCall(req).execute().use { r -> if (r.isSuccessful) JSONObject(r.body?.string().orEmpty()) else null }
        }
    } catch (_: Exception) { null }

    private fun previewCall(path: String): JSONObject? {
        val sample = Api.previewAsset("tmdb-discover.json") ?: return null
        return when {
            path.startsWith("/genre/") -> Api.previewAsset("tmdb-genres.json")
            path.contains("/external_ids") -> JSONObject().put("imdb_id", sample.optJSONObject("imdb")?.optString(path.split('/')[2]).orEmpty())
            // films and shows alike (the same sample), so Discover's count shows both kinds were asked for
            path.startsWith("/discover/") || path.contains("/recommendations") || path.contains("/similar") -> sample
            // a show's id and one season's episodes (the card check's episode scores)
            // a person: one name search answer and their credits (the Search screen's person rows)
            path.startsWith("/search/person") -> Api.previewAsset("tmdb-person.json")?.optJSONObject("search")
            path.matches(Regex("^/person/\\d+/combined_credits$")) -> Api.previewAsset("tmdb-person.json")?.optJSONObject("credits")
            // a season's trailers (debug sample: two seasons have some, one with a teaser)
            Regex("^/tv/\\d+/season/\\d+/videos$").matches(path.substringBefore('?')) ->
                Api.previewAsset("tmdb-videos.json")?.optJSONArray(path.substringBefore('?').split('/')[4])?.let { JSONObject().put("results", it) }
            path.startsWith("/find/") -> JSONObject().put("tv_results", org.json.JSONArray().put(JSONObject().put("id", 1396)))
            Regex("^/tv/\\d+/season/\\d+$").matches(path.substringBefore('?')) -> Api.previewAsset("tmdb-season.json")
            else -> null
        }
    }

    /** Every Home row, in order; rows that fail to load are left out */
    suspend fun rows(): kotlin.collections.List<Row> = if (!enabled || (Api.preview && token.isEmpty())) emptyList() else offMain {
        LISTS.map { l -> async { items(l.path, l.type).takeIf { it.isNotEmpty() }?.let { Row(l.title, it, kind = l.type) } } }
            .awaitAll().filterNotNull()
    }

    /** Titles TMDB recommends for one title, by its IMDb id */
    suspend fun moreLikeThis(imdb: String, type: String): kotlin.collections.List<Item> = offMain {
        if (!enabled || !imdb.startsWith("tt")) return@offMain emptyList()
        val found = call("/find/$imdb?external_source=imdb_id") ?: return@offMain emptyList()
        val kind = if (type == "movie") "movie" else "tv"
        val id = found.optJSONArray(if (kind == "movie") "movie_results" else "tv_results").objects().firstOrNull()?.optInt("id") ?: return@offMain emptyList()
        imdbMemory["$kind/$id"] = imdb
        return@offMain items("/$kind/$id/recommendations", type)
    }

    private val tvIds = ConcurrentHashMap<String, Int>()

    /** One season's trailers and teasers on YouTube (trailers first, oldest first), as YouTube ids */
    suspend fun seasonTrailers(imdb: String, season: Int): kotlin.collections.List<String> = offMain {
        if (!enabled || !imdb.startsWith("tt") || season < 1) return@offMain emptyList()
        val id = tvIds[imdb] ?: call("/find/$imdb?external_source=imdb_id")?.optJSONArray("tv_results").objects().firstOrNull()?.optInt("id")
            ?.also { tvIds[imdb] = it } ?: return@offMain emptyList()
        return@offMain call("/tv/$id/season/$season/videos?include_video_language=en,null")?.optJSONArray("results").objects()
            .filter { it.optString("site") == "YouTube" && it.optString("type") in setOf("Trailer", "Teaser") && it.optString("key").isNotEmpty() }
            .sortedWith(compareBy({ if (it.optString("type") == "Trailer") 0 else 1 }, { it.optString("published_at") }))
            .map { it.optString("key") }.distinct()
    }

    /** One episode as TMDB has it: its plot ("" when none) and its score ("8.4", "" when nobody has voted) */
    class Episode(val overview: String, val score: String)

    private val seasons = java.util.concurrent.ConcurrentHashMap<String, Map<Int, Episode>>()

    /**
     * One season's episodes by number, in ONE call per season (the server caches it): the plots for shows whose
     * add-on has none (Seinfeld on Cinemeta) and each episode's TMDB score (Bikram, 2026-11-29). Kept for the session.
     */
    suspend fun season(imdb: String, season: Int): Map<Int, Episode> = offMain {
        if (!enabled || !imdb.startsWith("tt")) return@offMain emptyMap()
        seasons["$imdb:$season"]?.let { return@offMain it }
        val id = tvIds[imdb] ?: call("/find/$imdb?external_source=imdb_id")?.optJSONArray("tv_results").objects().firstOrNull()?.optInt("id")
            ?.also { tvIds[imdb] = it } ?: return@offMain emptyMap()
        val eps = call("/tv/$id/season/$season")?.optJSONArray("episodes").objects().associate { e ->
            val score = e.optDouble("vote_average", 0.0).takeIf { it > 0 && e.optInt("vote_count") > 0 }?.let { String.format(java.util.Locale.US, "%.1f", it) }.orEmpty()
            e.optInt("episode_number") to Episode(e.optString("overview").trim().takeIf { it != "null" }.orEmpty(), score)
        }
        if (eps.isNotEmpty()) seasons["$imdb:$season"] = eps
        return@offMain eps
    }

    private suspend fun items(path: String, type: String): kotlin.collections.List<Item> =
        toItems(call(path)?.optJSONArray("results").objects().map { (if (type == "movie") "movie" else "tv") to it })

    // ---- Search by person ----

    /** The rows for the people a search names, and whether the search reads as a person's name */
    class People(val rows: kotlin.collections.List<Row>, val strong: Boolean)

    // a role that isn't a part in the story: goes to Appearances
    private val CAMEO = Regex("""\b(cameo|special appearance|uncredited|himself|herself|themselves|self|guest|host|archive)\b""", RegexOption.IGNORE_CASE)
    private val TALK = setOf(10767, 10763, 10764) // TMDB genres: talk, news, reality
    private const val DOCUMENTARY = 99

    /**
     * People whose name matches the search (actors and directors), each as rows of their work:
     * Starring (billed in the top 3, or in 4+ episodes of a show), Supporting (billed 4th to 8th),
     * Directed by (only if they directed anything), Appearances (cameos, playing themselves, talk shows,
     * one or two episodes; a talk show shows its episode). Movies and shows mixed, newest first, with
     * films not out yet first. A misspelt name ("Varun Shawna") finds nobody as a whole, so each word
     * is tried on its own and the names closest to what was typed are kept.
     */
    suspend fun people(text: String): People = offMain {
        if (!enabled || text.trim().length < 3) return@offMain People(emptyList(), false)
        // marquee-server does the same grouping (GET /search/people), so the app and the server's own page agree;
        // the code below runs only when there's no server or it can't answer
        if (viaServer) serverPeople(text.trim())?.let { return@offMain it }
        suspend fun find(q: String) = call("/search/person?query=${java.net.URLEncoder.encode(q, "UTF-8")}&include_adult=false")
            ?.optJSONArray("results").objects()
            .filter { it.optString("known_for_department") in setOf("Acting", "Directing") && it.optDouble("popularity", 0.0) >= 0.3 }
        val typed = text.trim().lowercase()
        var found = find(typed)
        if (found.isEmpty()) {
            val words = typed.split(Regex("""\s+""")).filter { it.length >= 3 }
            if (words.size > 1) found = words.map { w -> async { find(w) } }.awaitAll().flatten()
                .distinctBy { it.optInt("id") }
                .sortedWith(compareBy<JSONObject> { -closeness(typed, it.optString("name").lowercase()) }.thenByDescending { it.optDouble("popularity", 0.0) })
                .filter { closeness(typed, it.optString("name").lowercase()) >= 0.5 }
        }
        val strong = found.firstOrNull()?.let { isName(typed, it) } == true
        android.util.Log.i("Marquee", "people \"$typed\": ${found.size} found, strong=$strong, ${found.take(3).joinToString { it.optString("name") }}")
        // a clear match shows that one person; otherwise up to two
        val shown = if (strong) found.take(1) + found.drop(1).take(1).filter { isName(typed, it) } else found.take(2)
        People(shown.map { p -> async { personRows(p) } }.awaitAll().flatten(), strong)
    }

    private val ROW_LABEL = mapOf("starring" to "Starring", "supporting" to "Supporting", "directed" to "Directed by", "appearances" to "Appearances")

    /** The server's answer to a person search, as rows; null when there's no answer (then the app works it out itself) */
    private suspend fun serverPeople(text: String): People? = withContext(Dispatchers.IO) {
        val url = MarqueeServer.normal(MarqueeServer.address) + "/search/people?q=" + java.net.URLEncoder.encode(text, "UTF-8")
        val j = try {
            serverHttp.newCall(Request.Builder().url(url).header("accept", "application/json").build()).execute()
                .use { r -> if (r.isSuccessful) JSONObject(r.body?.string().orEmpty()) else null }
        } catch (_: Exception) { null } ?: return@withContext null
        val rows = j.optJSONArray("people").objects().flatMap { p ->
            p.optJSONArray("rows").objects().mapNotNull { row ->
                val label = ROW_LABEL[row.optString("kind")] ?: return@mapNotNull null
                val items = row.optJSONArray("items").objects().map { m ->
                    val s = m.optInt("season"); val e = m.optInt("episode")
                    Item(
                        id = m.optString("imdb"), type = m.optString("type"), name = m.optString("name"),
                        poster = m.optString("poster"), background = m.optString("backdrop"),
                        description = m.optString("overview"), year = m.optString("year"), rating = m.optString("rating"),
                        videoId = if (s > 0) "${m.optString("imdb")}:$s:$e" else "",
                        subtitle = when { s > 0 -> "S$s E$e"; m.optBoolean("coming") -> "Coming"; else -> "" },
                    )
                }.filter { it.id.startsWith("tt") }
                if (items.isEmpty()) null else Row("${p.optString("name")} · $label", items, kind = "person")
            }
        }
        android.util.Log.i("Marquee", "people \"$text\" from server: ${rows.size} rows, strong=${j.optBoolean("strong")}")
        People(rows, j.optBoolean("strong"))
    }

    /** The server looks up a person's whole career (many TMDB calls on a cold cache), so it gets longer than one TMDB call (inside the search screen's 20 s) */
    private val serverHttp by lazy { Api.http.newBuilder().callTimeout(18, TimeUnit.SECONDS).build() }

    /** The typed text names this person: nearly their whole name, or one of their names with them well known ("nolan") */
    private fun isName(typed: String, p: JSONObject): Boolean {
        val name = p.optString("name").lowercase()
        if (closeness(typed, name) >= 0.85) return true
        val words = name.split(Regex("""[\s.-]+""")).toSet()
        return typed.split(Regex("""\s+""")).all { it in words } && p.optDouble("popularity", 0.0) >= 5.0
    }

    private suspend fun personRows(p: JSONObject): kotlin.collections.List<Row> = coroutineScope {
        val name = p.optString("name")
        val credits = call("/person/${p.optInt("id")}/combined_credits") ?: return@coroutineScope emptyList()
        val today = java.time.LocalDate.now().toString()
        fun date(r: JSONObject) = r.optString(if (r.optString("media_type") == "movie") "release_date" else "first_air_date")
        fun genres(r: JSONObject) = r.optJSONArray("genre_ids")?.let { g -> (0 until g.length()).map { g.optInt(it) } }.orEmpty()
        // films not out yet first, then newest to oldest; titles with no date at all are left out (mostly rumours)
        fun newest(list: kotlin.collections.List<JSONObject>) = list.filter { date(it).isNotEmpty() }.sortedByDescending { date(it) }
        val cast = credits.optJSONArray("cast").objects()
            .filter { it.optString("media_type") in setOf("movie", "tv") }
            .distinctBy { it.optString("media_type") + it.optInt("id") }
        val directing = p.optString("known_for_department") == "Directing"
        val starring = mutableListOf<JSONObject>(); val supporting = mutableListOf<JSONObject>(); val appearances = mutableListOf<JSONObject>()
        for (c in cast) {
            val movie = c.optString("media_type") == "movie"
            val order = c.optInt("order", -1)
            val episodes = c.optInt("episode_count", 0)
            when {
                // a director's acting credits are mostly playing themselves (Nolan: festival films, making-ofs)
                directing -> appearances
                CAMEO.containsMatchIn(c.optString("character")) -> appearances
                DOCUMENTARY in genres(c) -> appearances
                !movie && (genres(c).any { it in TALK } || episodes <= 2) -> appearances
                movie && order >= 8 -> appearances
                movie && order in 0..2 -> starring
                !movie && episodes >= 4 -> starring
                else -> supporting
            }.add(c)
        }
        val directed = credits.optJSONArray("crew").objects()
            .filter { it.optString("job") == "Director" && it.optString("media_type") in setOf("movie", "tv") }
            .distinctBy { it.optString("media_type") + it.optInt("id") }
        fun coming(r: JSONObject, it: Item) = if (date(r) > today) it.copy(subtitle = "Coming") else it
        val rows = mutableListOf<Row>()
        val star = async { toItems(newest(starring).take(40).map { it.optString("media_type") to it }, ::coming) }
        val sup = async { toItems(newest(supporting).take(30).map { it.optString("media_type") to it }, ::coming) }
        val dir = async { toItems(newest(directed).take(30).map { it.optString("media_type") to it }, ::coming) }
        val app = async { appearanceItems(newest(appearances).take(20)) }
        val parts = listOf("Starring" to star.await(), "Supporting" to sup.await(), "Directed by" to dir.await(), "Appearances" to app.await())
            .let { if (directing) it.sortedBy { (t, _) -> if (t == "Directed by") 0 else 1 } else it }
        for ((t, items) in parts) if (items.isNotEmpty()) rows.add(Row("$name · $t", items, kind = "person"))
        rows
    }

    /** Appearances as posters; a show also names the episode she or he was in (TMDB's credit details), and OK plays it */
    private suspend fun appearanceItems(list: kotlin.collections.List<JSONObject>): kotlin.collections.List<Item> = coroutineScope {
        val entries = list.mapIndexed { i, c ->
            async {
                if (c.optString("media_type") != "tv" || i >= 12) return@async listOf(c)
                val eps = call("/credit/${c.optString("credit_id")}")?.optJSONObject("media")?.optJSONArray("episodes").objects()
                    .filter { it.optInt("season_number") > 0 && it.optInt("episode_number") > 0 }
                    .sortedByDescending { it.optString("air_date") }
                    .take(3)
                if (eps.isEmpty()) listOf(c)
                else eps.map { e -> JSONObject(c.toString()).put("_s", e.optInt("season_number")).put("_e", e.optInt("episode_number")).put("_air", e.optString("air_date")) }
            }
        }.awaitAll().flatten()
        toItems(entries.map { it.optString("media_type") to it }) { r, it ->
            if (!r.has("_s")) it
            else it.copy(videoId = "${it.id}:${r.optInt("_s")}:${r.optInt("_e")}", subtitle = "S${r.optInt("_s")} E${r.optInt("_e")}",
                year = r.optString("_air").take(4).ifEmpty { it.year })
        }
    }

    /** How alike two names are, 0 to 1: the share of letters in matching order (longest common subsequence) */
    private fun closeness(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 1..a.length) for (j in 1..b.length)
            d[i][j] = if (a[i - 1] == b[j - 1]) d[i - 1][j - 1] + 1 else maxOf(d[i - 1][j], d[i][j - 1])
        return d[a.length][b.length].toDouble() / maxOf(a.length, b.length)
    }

    // ---- Discover ----

    /** A genre to filter by: TMDB's id and name */
    class Genre(val id: Int, val name: String)

    private val genreLists = ConcurrentHashMap<String, kotlin.collections.List<Genre>>()

    /** TMDB's genres for movies ("movie") or shows ("tv") */
    suspend fun genres(kind: String): kotlin.collections.List<Genre> = genreLists[kind] ?: offMain { call("/genre/$kind/list")?.optJSONArray("genres").objects()
        .map { Genre(it.optInt("id"), it.optString("name")) }
        .also { if (it.isNotEmpty()) genreLists[kind] = it } }

    /** What Discover asks TMDB for; years are inclusive, 0 means open */
    data class Filter(val kind: String = "movie", val genre: String = "", val from: Int = 0, val to: Int = 0, val score: Double = 0.0, val sort: String = "popularity.desc", val lang: String = "")

    /** One page of Discover: its titles, whether more pages follow, and how many titles match in all */
    class Page(val items: kotlin.collections.List<Item>, val more: Boolean, val total: Int)

    /** One page of titles that pass the filter; [Filter.genre] is TMDB ids joined with "|" (any of them) */
    suspend fun discover(f: Filter, page: Int): Page = offMain {
        if (!enabled) return@offMain Page(emptyList(), false, 0)
        val date = if (f.kind == "movie") "primary_release_date" else "first_air_date"
        val today = java.time.LocalDate.now().toString()
        val sort = when (f.sort) { "date.desc" -> "$date.desc"; else -> f.sort }
        val q = buildString {
            append("/discover/${f.kind}?page=$page&sort_by=$sort&include_adult=false")
            if (f.genre.isNotEmpty()) append("&with_genres=${f.genre}")
            // Bollywood: Hindi-language films
            if (f.lang.isNotEmpty()) append("&with_original_language=${f.lang}")
            if (f.from > 0) append("&$date.gte=${f.from}-01-01")
            append("&$date.lte=${if (f.to > 0) "${f.to}-12-31" else today}")
            if (f.score > 0) append("&vote_average.gte=${f.score}")
            // a score needs enough voters to mean something; "top rated" needs more
            append("&vote_count.gte=${when { f.sort.startsWith("vote_average") -> if (f.kind == "movie") 1000 else 300; f.score > 0 -> 150; else -> 20 }}")
        }
        val j = call(q) ?: return@offMain Page(emptyList(), false, 0)
        val items = toItems(j.optJSONArray("results").objects().map { f.kind to it })
        return@offMain Page(items, page < j.optInt("total_pages", 1).coerceAtMost(500), j.optInt("total_results"))
    }

    /** A title picked to find more like it */
    class Seed(val kind: String, val id: Int, val name: String, val year: String, val poster: String)

    /** A title already open in Marquee (by its IMDb id) as a seed for Like these */
    suspend fun seedFor(imdb: String, type: String): Seed? = offMain {
        if (!enabled || !imdb.startsWith("tt")) return@offMain null
        val kind = if (type == "movie") "movie" else "tv"
        val r = call("/find/$imdb?external_source=imdb_id")?.optJSONArray(if (kind == "movie") "movie_results" else "tv_results").objects().firstOrNull() ?: return@offMain null
        imdbMemory["$kind/${r.optInt("id")}"] = imdb
        return@offMain Seed(kind, r.optInt("id"), r.optString(if (kind == "movie") "title" else "name"),
            r.optString(if (kind == "movie") "release_date" else "first_air_date").take(4),
            r.optString("poster_path").let { if (it.isEmpty() || it == "null") "" else IMG + "w185" + it })
    }

    /** Movies and shows whose name matches, most popular first */
    suspend fun findSeeds(text: String): kotlin.collections.List<Seed> = offMain {
        if (!enabled || text.isBlank()) return@offMain emptyList()
        val q = java.net.URLEncoder.encode(text.trim(), "UTF-8")
        return@offMain call("/search/multi?query=$q&include_adult=false")?.optJSONArray("results").objects()
            .filter { it.optString("media_type") in setOf("movie", "tv") }
            .take(10)
            .map { r ->
                val kind = r.optString("media_type")
                Seed(kind, r.optInt("id"), r.optString(if (kind == "movie") "title" else "name"),
                    r.optString(if (kind == "movie") "release_date" else "first_air_date").take(4),
                    r.optString("poster_path").let { if (it.isEmpty() || it == "null") "" else IMG + "w185" + it })
            }
    }

    /**
     * Titles like all the seeds together: each seed's recommendations and similar titles (two pages),
     * ranked by how many seeds point at them, then by how high each seed ranks them. Seeds themselves are left out.
     */
    suspend fun likeThese(seeds: kotlin.collections.List<Seed>, keep: (kind: String, r: JSONObject) -> Boolean = { _, _ -> true }): kotlin.collections.List<Item> = offMain {
        if (!enabled || seeds.isEmpty()) return@offMain emptyList()
        val score = HashMap<String, Double>()
        val hits = HashMap<String, Int>()
        val found = HashMap<String, Pair<String, JSONObject>>()
        val answers = seeds.flatMap { s ->
            listOf("recommendations?page=1", "recommendations?page=2", "similar?page=1").map { tail ->
                async { s to call("/${s.kind}/${s.id}/$tail")?.optJSONArray("results").objects() }
            }
        }.awaitAll()
        val seen = HashMap<Seed, MutableSet<String>>()
        for ((s, results) in answers) {
            val mine = seen.getOrPut(s) { HashSet() }
            results.forEachIndexed { i, r ->
                val k = "${s.kind}/${r.optInt("id")}"
                if (seeds.any { "${it.kind}/${it.id}" == k }) return@forEachIndexed
                found[k] = s.kind to r
                score[k] = (score[k] ?: 0.0) + 1.0 / (i + 2)
                if (mine.add(k)) hits[k] = (hits[k] ?: 0) + 1
            }
        }
        // [keep]: the kinds ticked in Like these (Bollywood: Hindi-language films)
        val ranked = found.keys.filter { found.getValue(it).let { (k, r) -> keep(k, r) } }
            .sortedWith(compareByDescending<String> { hits[it] ?: 0 }.thenByDescending { score[it] ?: 0.0 })
            .take(60).map { found.getValue(it) }
        toItems(ranked)
    }

    /** TMDB results (each with its kind) as posters, with their IMDb ids; anime and titles with no poster are left out */
    private suspend fun toItems(results: kotlin.collections.List<Pair<String, JSONObject>>,
                                adjust: (JSONObject, Item) -> Item = { _, it -> it }): kotlin.collections.List<Item> = coroutineScope {
        results
            // anime stays hidden: Japanese animation is left out of these rows
            .filter { (_, r) -> !(r.optString("original_language") == "ja" && r.optJSONArray("genre_ids")?.let { g -> (0 until g.length()).any { g.optInt(it) == 16 } } == true) }
            .filter { (_, r) -> r.optString("poster_path").let { it.isNotEmpty() && it != "null" } }
            .map { (kind, r) ->
            async {
                val type = if (kind == "movie") "movie" else "series"
                val imdb = imdbOf(kind, r.optInt("id")) ?: return@async null
                val date = r.optString(if (kind == "movie") "release_date" else "first_air_date")
                val vote = r.optDouble("vote_average", 0.0)
                traced("mq.parse") { Item(
                    id = imdb,
                    type = type,
                    name = r.optString(if (kind == "movie") "title" else "name"),
                    poster = IMG + "w342" + r.optString("poster_path"),
                    background = r.optString("backdrop_path").takeIf { it.isNotEmpty() && it != "null" }?.let { IMG + "w1280" + it }.orEmpty(),
                    description = r.optString("overview"),
                    year = date.take(4),
                    rating = if (vote > 0) String.format(java.util.Locale.US, "%.1f", vote) else "",
                ).let { adjust(r, it) } }
            }
        }.awaitAll().filterNotNull()
    }

    /** A TMDB title's IMDb id: from memory, the TV's cache, or one lookup */
    private suspend fun imdbOf(kind: String, id: Int): String? {
        val key = "$kind/$id"
        imdbMemory[key]?.let { return it }
        cache?.getString(key, null)?.let { imdbMemory[key] = it; return it }
        val tt = call("/$kind/$id/external_ids")?.optString("imdb_id")?.takeIf { it.startsWith("tt") } ?: return null
        imdbMemory[key] = tt
        cache?.edit()?.putString(key, tt)?.apply()
        return tt
    }

    // ---- IN THEATERS on a film's poster (Bikram, 2026-11-30: in cinemas only, so good sources are unlikely) ----
    private const val DAY = 86_400_000L
    /** IMDb id to (in cinemas only, when checked); a film is checked again after a day */
    private val theaters = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val theatersAsking = ConcurrentHashMap.newKeySet<String>()
    private val theatersScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main)

    /** Whether the film is known to be in cinemas only (false until checked) */
    fun inTheaters(item: Item) = theaters[item.id]?.first == true

    /** Checks a film from this year or last once a day, then calls [done]; other titles are never asked about */
    fun checkTheaters(item: Item, done: () -> Unit) {
        val year = Session.yearOf(item).take(4).toIntOrNull() ?: return
        if (item.type != "movie" || !enabled || !item.id.startsWith("tt") || year < java.util.Calendar.getInstance().get(java.util.Calendar.YEAR) - 1) return
        theaters[item.id]?.let { if (System.currentTimeMillis() - it.second < DAY) return }
        if (!theatersAsking.add(item.id)) return
        theatersScope.launch {
            val out = offMain { theatersNow(item.id) }
            theatersAsking.remove(item.id)
            if (out != null) { theaters[item.id] = out to System.currentTimeMillis(); if (out) done() }
        }
    }

    /** TMDB release dates: a theatrical one (type 2 or 3) has come, and no digital, disc or TV one (4, 5, 6) yet, in any country; null when TMDB can't answer */
    private suspend fun theatersNow(imdb: String): Boolean? {
        val now = System.currentTimeMillis()
        val film = (call("/find/$imdb?external_source=imdb_id") ?: return null).optJSONArray("movie_results").objects().firstOrNull() ?: return false
        val first = dayOf(film.optString("release_date")) ?: return false
        if (first > now || now - first > 183 * DAY) return false
        val types = (call("/movie/${film.optInt("id")}/release_dates") ?: return null).optJSONArray("results").objects()
            .flatMap { it.optJSONArray("release_dates").objects() }
            .filter { (dayOf(it.optString("release_date")) ?: Long.MAX_VALUE) <= now }
            .map { it.optInt("type") }
        return types.any { it == 2 || it == 3 } && types.none { it == 4 || it == 5 || it == 6 }
    }

    private fun dayOf(date: String): Long? = try {
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.parse(date.take(10))?.time
    } catch (_: Exception) { null }
}
