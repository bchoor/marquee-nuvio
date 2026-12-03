package com.notdxbi.dxbi.tv.marquee

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Movie collections (Movies › Collections), from the TMDB Collections Stremio add-on, which needs no
 * key. Each collection's meta lists its films with IMDb ids, so watched state comes straight from the
 * Stremio library. Featured franchises are kept here; the MCU isn't one TMDB collection, so it's a
 * fixed list read from Cinemeta.
 */
object Collections {
    /** The add-on's default settings (English, search on), as its configure page writes them */
    private const val CONFIG = """{"enableAdultContent":false,"enableSearch":true,"enableCollectionFromMovie":true,"language":"en","catalogList":["popular","newReleases","topRated","topRatedByCountry","topRatedByCompany"],"discoverOnly":{"popular":false,"newReleases":false,"topRated":false,"topRatedByCountry":true,"topRatedByCompany":true}}"""
    private val BASE = "https://61ab9c85a149-tmdb-collections.baby-beamup.club/" + java.net.URLEncoder.encode(CONFIG, "UTF-8").replace("+", "%20")
    private const val CINEMETA = "https://v3-cinemeta.strem.io"
    const val TYPE = "collections"

    class Film(val id: String, val title: String, val released: String, val picture: String, val rating: String) {
        val year get() = released.take(4)
        fun item() = Item(id, "movie", title, "https://images.metahub.space/poster/medium/$id/img", picture, "", year, rating = rating)
    }

    class Featured(val id: String, val name: String, val subtitle: String, val parts: List<String> = emptyList(), val films: List<String> = emptyList())

    val FEATURED = listOf(
        Featured("mq.mcu", "Marvel Cinematic Universe", "In release order", films = listOf(
            "tt0371746", "tt0800080", "tt1228705", "tt0800369", "tt0458339", "tt0848228", "tt1300854", "tt1981115", "tt1843866",
            "tt2015381", "tt2395427", "tt0478970", "tt3498820", "tt1211837", "tt3896198", "tt2250912", "tt3501632", "tt1825683",
            "tt4154756", "tt5095030", "tt4154664", "tt4154796", "tt6320628", "tt3480822", "tt9376612", "tt9032400", "tt10872600",
            "tt9419884", "tt10648342", "tt9114286", "tt10954600", "tt6791350", "tt10676048", "tt6263850", "tt14513804", "tt20969586",
            "tt10676052")),
        Featured("mq.bond", "James Bond 007", "Dr. No to No Time to Die", parts = listOf("ctmdb.645")),
        Featured("mq.wizarding", "Wizarding World", "Harry Potter and Fantastic Beasts", parts = listOf("ctmdb.1241", "ctmdb.435259")),
        Featured("mq.starwars", "Star Wars", "The Skywalker saga", parts = listOf("ctmdb.10")),
        Featured("mq.middleearth", "The Lord of the Rings & The Hobbit", "The Middle-earth films", parts = listOf("ctmdb.119", "ctmdb.121938")),
        Featured("mq.mi", "Mission: Impossible", "Ethan Hunt's missions", parts = listOf("ctmdb.87359")),
        Featured("mq.fast", "Fast & Furious", "The whole family", parts = listOf("ctmdb.9485")),
        Featured("mq.wick", "John Wick", "Four chapters", parts = listOf("ctmdb.404609")),
        Featured("mq.jurassic", "Jurassic Park", "Park and World", parts = listOf("ctmdb.328")),
        Featured("mq.bourne", "Bourne", "Identity to Jason Bourne", parts = listOf("ctmdb.31562")),
    )

    private val films = ConcurrentHashMap<String, List<Film>>()
    private val items = ConcurrentHashMap<String, Item>()
    private val limit = Semaphore(4)

    /** A collection row from one of the add-on's catalogs: popular, topRated or newReleases */
    suspend fun catalog(id: String): List<Item> = try {
        Api.read("$BASE/catalog/$TYPE/ctmdb.$id.json", 20_000) { j -> j.optJSONArray("metas").objects()
            .map { Item.from(it).copy(type = TYPE) }.filter { it.id.startsWith("ctmdb.") } }
            .onEach { items.putIfAbsent(it.id, it) }
    } catch (_: Exception) { emptyList() }

    fun known(id: String): Item? = items[id]

    /** Collections whose name matches (the add-on's ctmdb.search catalog): "thor" finds the Thor Collection */
    suspend fun search(q: String): List<Item> = try {
        val extra = "search=" + java.net.URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        Api.read("$BASE/catalog/$TYPE/ctmdb.search/$extra.json", 15_000) { j -> j.optJSONArray("metas").objects()
            .map { Item.from(it).copy(type = TYPE) }.filter { it.id.startsWith("ctmdb.") } }
            .onEach { items.putIfAbsent(it.id, it) }
    } catch (_: Exception) { emptyList() }

    /** A featured franchise as a tile: the picture is its first part's (or first film's) */
    suspend fun featuredItems(): List<Item> = offMain {
        FEATURED.map { f -> async {
            items[f.id] ?: run {
                val pic = if (f.parts.isNotEmpty()) part(f.parts.first())?.let { it.optString("background") to it.optString("poster") }
                    else cinemeta(f.films.first())?.let { it.picture to "" }
                Item(f.id, TYPE, f.name, pic?.second.orEmpty(), pic?.first.orEmpty(), f.subtitle, "").also { items[f.id] = it }
            }
        } }.awaitAll()
    }

    /** The films of a collection that are out already, oldest first */
    suspend fun films(id: String): List<Film> = offMain {
        films[id]?.let { return@offMain it }
        val f = FEATURED.firstOrNull { it.id == id }
        val list = coroutineScope {
            when {
                f != null && f.films.isNotEmpty() -> f.films.map { async { cinemeta(it) } }.awaitAll().filterNotNull()
                f != null -> f.parts.map { async { partFilms(it) } }.awaitAll().flatten()
                else -> partFilms(id)
            }
        }
        val today = java.time.LocalDate.now().toString()
        val out = list.filter { Regex("""tt\d+""").matches(it.id) && it.released.isNotEmpty() && it.released.take(10) <= today }
            .distinctBy { it.id }.sortedBy { it.released }
        if (out.isNotEmpty()) films[id] = out
        return@offMain out
    }

    private suspend fun part(id: String): JSONObject? = limit.withPermit {
        try { Api.read("$BASE/meta/movie/$id.json", 20_000) { it.optJSONObject("meta") } } catch (_: Exception) { null }
    }

    private val ratingIn = Regex("""IMDB:\s*([\d.]+)""")

    private suspend fun partFilms(id: String): List<Film> {
        val meta = part(id) ?: return emptyList()
        meta.optString("description").takeIf { it.isNotEmpty() }?.let { d -> items[id]?.let { if (it.description.isEmpty()) items[id] = it.copy(description = d) } }
        return meta.optJSONArray("videos").objects().map { v ->
            Film(v.optString("id"), v.optString("title"), v.optString("released"), v.optString("thumbnail"),
                ratingIn.find(v.optString("overview"))?.groupValues?.get(1).orEmpty())
        }
    }

    private suspend fun cinemeta(tt: String): Film? = limit.withPermit {
        try {
            Api.read("$CINEMETA/meta/movie/$tt.json", 20_000) { j ->
                j.optJSONObject("meta")?.let { m -> Film(tt, m.optString("name"), m.optString("released"), m.optString("background"), m.optString("imdbRating")) }
            }
        } catch (_: Exception) { null }
    }

    // ---- What you've watched, from the Stremio library ----
    fun watched(tt: String) = WatchState.watched(tt) || Play.library[tt]?.optJSONObject("state")?.let { it.optInt("timesWatched") > 0 || it.optInt("flaggedWatched") > 0 } == true

    fun progress(tt: String): Float = Play.library[tt]?.optJSONObject("state")?.let { s ->
        if (watched(tt)) 0f else (s.optLong("timeOffset").toFloat() / s.optLong("duration").coerceAtLeast(1)).coerceIn(0f, 1f)
    } ?: 0f

    class Standing(val watched: Int, val total: Int, val next: Film?, val lastWatched: String)

    fun standing(list: List<Film>): Standing {
        val done = list.count { watched(it.id) }
        val next = list.firstOrNull { !watched(it.id) }
        val last = list.mapNotNull { Play.library[it.id]?.optJSONObject("state")?.optString("lastWatched") }.maxOrNull().orEmpty()
        return Standing(done, list.size, next, last)
    }

    fun years(list: List<Film>) = if (list.isEmpty()) "" else list.first().year.let { a -> list.last().year.let { b -> if (a == b) a else "$a–$b" } }

    /** Keep going: started (one film watched or under way) but not finished, the one watched last first */
    suspend fun keepGoing(candidates: List<Item>): List<Item> = offMain {
        candidates.distinctBy { it.id }.map { c -> async { c to films(c.id) } }.awaitAll()
            .mapNotNull { (c, list) ->
                val s = standing(list)
                val started = s.watched > 0 || list.any { progress(it.id) > 0f }
                if (!started || s.watched >= s.total || s.total == 0) null else Triple(c, s, list)
            }
            .sortedByDescending { it.second.lastWatched }
            .map { (c, s, _) -> c.copy(progress = s.watched.toFloat() / s.total, subtitle = "${s.watched} / ${s.total}" + (s.next?.let { " · Next: ${it.title}" } ?: "")) }
    }

    // ---- Pinned collections: your own list, kept on this TV (the Stremio library holds titles only) ----

    fun pinned(): List<Item> = try {
        JSONArray(Prefs.text("pinned_collections").ifEmpty { "[]" }).objects().map { o ->
            Item(o.optString("id"), TYPE, o.optString("name"), o.optString("poster"), o.optString("background"), o.optString("description"), "")
        }.onEach { items.putIfAbsent(it.id, it) }
    } catch (_: Exception) { emptyList() }

    fun isPinned(id: String) = pinned().any { it.id == id }

    /** Pins or unpins; the newest pin comes first. Answers whether it's pinned now. */
    fun togglePin(item: Item): Boolean {
        val now = pinned()
        val on = now.none { it.id == item.id }
        val next = if (on) listOf(item) + now else now.filter { it.id != item.id }
        Prefs.setText("pinned_collections", JSONArray(next.map { i ->
            JSONObject().put("id", i.id).put("name", i.name).put("poster", i.poster).put("background", i.background).put("description", i.description)
        }).toString())
        return on
    }

    /** Tiles elsewhere: a ✓ on finished ones, "n / total" on started ones */
    fun marked(item: Item): Item {
        val list = films[item.id] ?: return item
        val s = standing(list)
        return when {
            s.total > 0 && s.watched >= s.total -> item.copy(subtitle = "✓ Watched all ${s.total}", progress = 1f)
            s.watched > 0 -> item.copy(subtitle = "${s.watched} / ${s.total}", progress = s.watched.toFloat() / s.total)
            else -> item.copy(subtitle = item.subtitle.ifEmpty { "${s.total} films" })
        }
    }

}
