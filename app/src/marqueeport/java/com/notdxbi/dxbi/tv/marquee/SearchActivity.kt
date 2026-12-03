package com.notdxbi.dxbi.tv.marquee

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLEncoder

/**
 * Search, as in the UI system (Bikram, 2026-11-27): the browse frame. The page line holds the search
 * field (Android's SearchView; the keyboard has its own mic key), "6 results", and the recent searches; under it the hero and the result
 * rows with full-size posters. Every add-on that can search is asked as you type.
 * Opened with [PICK] (Discover's + Add a title), OK on a poster brings that title back instead.
 */
class SearchActivity : PageActivity() {
    override val area = "search"
    private val pick by lazy { intent.getBooleanExtra(PICK, false) }
    override val topLevel get() = !pick

    private val rows = RowsAdapter({ hero.show(it) }, { opened(it) })
    private lateinit var hero: Hero
    private lateinit var box: EditText
    private lateinit var count: TextView
    private lateinit var recentWord: TextView
    private val recents = mutableListOf<TextView>()
    private lateinit var line: PageLine
    private lateinit var list: RecyclerView
    private lateinit var results: Zone
    private var job: Job? = null
    private val collectionsFirst by lazy { intent.getBooleanExtra("collections", false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android's own SearchView: its text box, its magnifier and its clear (X) button. The TV's keyboard
        // (Gboard) owns every key while it is up: ▼ ▲ ◀ ▶ move over its keys and Back closes it. Once it is
        // closed, the frame's zones take the remote. Nothing here reads keys before the keyboard (docs/search.md).
        // SearchView's text box takes Back before the keyboard and calls clearFocus(), a phone habit: on a
        // TV the remote would drop onto whatever Android finds first. Here Back closes the keyboard when it
        // is up (the IME says whether it was), and otherwise is the frame's Back (the menu).
        val sv = object : android.widget.SearchView(this) {
            override fun clearFocus() {
                if (!(getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(windowToken, 0)) back()
            }
        }.apply {
            isIconifiedByDefault = false
            queryHint = when {
                pick -> "A movie or show you liked"
                collectionsFirst -> "Search collections, movies and shows"
                else -> "Search movies, shows, actors and collections"
            }
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            maxWidth = Int.MAX_VALUE
            // the caret sits at the end whenever the box gets the remote, so ▶ goes on to the clear (X)
            setOnQueryTextFocusChangeListener { _, has -> if (has) post { box.setSelection(box.length()) } }
            setOnQueryTextListener(object : android.widget.SearchView.OnQueryTextListener {
                override fun onQueryTextChange(newText: String?) = false
                // the keyboard's Search key: the keyboard closes and the remote stays on the box (▼ goes on to
                // the results). The Fire TV keyboard sends this on Back too, so it never moves the remote.
                override fun onQueryTextSubmit(query: String?): Boolean {
                    job?.cancel()
                    remember(box.text.toString())
                    (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(box.windowToken, 0)
                    job = lifecycleScope.launch { search(box.text.toString()) }
                    return true
                }
            })
        }
        box = sv.findViewById<EditText>(resources.getIdentifier("search_src_text", "id", "android")).apply {
            // OK on the box opens the keyboard, the way Leanback's SearchBar does it (an explicit show:
            // TV keyboards ignore the implicit one a plain EditText sends)
            @Suppress("DEPRECATION")
            setOnClickListener { (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(this, InputMethodManager.SHOW_FORCED) }
        }
        // stock look: no tint, no own box or ring around it (Bikram, 2026-11-28)
        count = label("", 11f, Ui.MUTED)
        recentWord = label("Recent", 11f, Ui.MUTED)
        line = PageLine(this).add(sv, width = dp(380)).add(count, push = true).add(recentWord)
        hero = Hero(this)
        // the same rows as Home: same posters, same docking, same room under the last row
        list = rowsList(this, rows)
        setFrame(browseLayout(line, hero, list))
        // the zones (nav-spec.md): the search line over the result rows
        val lineZone = zone("line", line.view) { entry = { box } }
        results = rowsZone("results", list)
        stack(lineZone, results)
        // ▼ from the search line goes to the results on screen now: Android's own pick, never a spot remembered from
        // earlier results (the frame takes ▼ before the box sees it, so a key listener on the box never ran)
        val firstOnScreen = results.entry
        results.entry = { currentFocus?.takeIf { lineZone.contains(it) }?.focusSearch(View.FOCUS_DOWN)?.takeIf { results.contains(it) } ?: firstOnScreen() }
        lineZone.down = Exit.To { results.apply { last = null; lastPos = androidx.recyclerview.widget.RecyclerView.NO_POSITION } }
        zones(lineZone, lineZone, results)

        // the last search is still there when you come back to Search (Bikram, 2026-11-28)
        val kept = if (pick) null else last
        // after the app was closed, the last search is asked again at once
        val again = if (pick || kept != null) null else prefs.getString("last_search", null)?.takeIf { it.length >= 2 }
        if (kept != null) {
            box.setText(kept.query)
            box.setSelection(kept.query.length)
            rows.rows.addAll(kept.rows)
            rows.swapIn(emptyList(), kept.rows, Row::title)
            count.text = kept.count
        }

        box.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                job?.cancel()
                val q = s?.toString().orEmpty()
                // a new query: the rows on screen are narrowed in place to the titles that still match, never blanked;
                // OK fetches the fresh answer (Bikram, 2026-12-01). Under 2 letters there is no search: clear.
                if (q.trim() != shownQuery) {
                    if (q.trim().length >= 2) narrow(q) else clearResults("")
                }
                // the fetch runs only on OK / the keyboard's Search key (Bikram, 2026-12-01)
            }
        })
        kept?.rows?.firstOrNull()?.items?.firstOrNull()?.let { hero.show(it) } ?: hero.clear()
        showRecent()
        box.requestFocus()
        if (again != null) {
            box.setText(again)
            box.setSelection(again.length)
            job?.cancel()
            job = lifecycleScope.launch { search(again) }
        }
    }

    /** The query whose results are on screen */
    private var shownQuery = ""

    private fun clearResults(status: String) {
        shownQuery = ""
        val before = rows.rows.toList()
        rows.rows.clear()
        rows.swapIn(before, emptyList(), Row::title)
        hero.clear()
        count.text = status
    }

    /**
     * Keeps the rows on screen whose titles hold every word typed (Backspace widens the query, so all stay).
     * If nothing would be left, the rows stay as they are until the fetch lands: the screen never goes empty.
     */
    private fun narrow(q: String) {
        val words = norm(q).split(' ').filter { it.isNotEmpty() }
        val before = rows.rows.toList()
        if (before.isEmpty() || words.isEmpty()) return
        val next = before.mapNotNull { r ->
            val keep = r.items.filter { i -> norm(i.name).let { n -> words.all { it in n } } }
            if (keep.isEmpty()) null else if (keep.size == r.items.size) r else r.copy(items = keep)
        }
        if (next.isEmpty() || next == before) return
        rows.rows.clear()
        rows.rows.addAll(next)
        rows.swapIn(before, next, Row::title)
        if (list.focusedChild == null) next.firstOrNull()?.items?.firstOrNull()?.let { hero.show(it) } ?: hero.clear()
    }

    /** OK on a result: open it, or (picking for Discover) bring it back */
    private fun opened(item: Item) {
        remember(box.text.toString())
        if (!pick) { Session.open(this, item); return }
        setResult(RESULT_OK, Intent().putExtra(PICKED_ID, item.id).putExtra(PICKED_TYPE, item.type).putExtra(PICKED_NAME, item.name))
        finish()
    }

    // ---- Recent searches, kept on this TV only: the last three on the page line ----
    private val prefs get() = getSharedPreferences("marquee", MODE_PRIVATE)

    private fun history(): List<String> =
        prefs.getString("searches", "").orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    private fun saveHistory(list: List<String>) = prefs.edit().putString("searches", list.take(12).joinToString("\n")).apply()

    private fun remember(text: String) {
        val q = text.trim()
        if (q.length < 2) return
        saveHistory(listOf(q) + history().filterNot { it.equals(q, ignoreCase = true) })
        showRecent()
    }

    private fun showRecent() {
        for (r in recents) line.view.removeView(r)
        recents.clear()
        val past = history().take(RECENT_SHOWN)
        recentWord.visibility = if (past.isEmpty()) View.GONE else View.VISIBLE
        for (q in past) {
            val chip = pill(listOf(q), sizeSp = 11f).apply {
                setPadding(dp(9), dp(3), dp(9), dp(3))
                setOnClickListener { box.setText(q); box.setSelection(q.length); remember(q); job?.cancel(); job = lifecycleScope.launch { search(q); goToResults() } }
                // Hold OK forgets it
                setOnLongClickListener { saveHistory(history().filterNot { it == q }); showRecent(); recents.firstOrNull()?.requestFocus() ?: box.requestFocus(); true }
            }
            recents += chip
            line.add(chip)
        }
    }

    private suspend fun search(text: String) {
        val q = text.trim()
        // the old answer is gone already (afterTextChanged); the new one comes in row by row, best first
        val fresh = mutableListOf<Row>()
        // rows from the last query stay on screen until the whole answer is in; then one swap
        val held = rows.rows.isNotEmpty() && q.length >= 2
        // a title called what you typed AND a person called it: that title leads, the person's rows follow it
        var personAhead = false
        fun show(done: Boolean) {
            if (held && !done) return
            val next = ranked(fresh, q, personAhead)
            val before = rows.rows.toList()
            rows.rows.clear()
            rows.rows.addAll(next)
            rows.swapIn(before, next, Row::title)
            // a new answer starts at its first row: the list otherwise keeps the old answer's scroll, and a row
            // put in above it sits off screen, where Down from the box cannot reach it
            if (list.focusedChild == null) list.scrollToPosition(0)
            // until the remote reaches a result, the hero shows the first one
            if (list.focusedChild == null) next.firstOrNull()?.items?.firstOrNull()?.let { hero.show(it) } ?: hero.clear()
        }
        shownQuery = q
        if (q.length < 2) { count.text = ""; show(true); if (!pick) { last = null; prefs.edit().remove("last_search").apply() }; return }
        val catalogs = Session.ensureAddons().flatMap { it.searchCatalogs() }
        if (!held) count.text = "Searching…"
        val extra = "search=" + URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        val coroutineScope = lifecycleScope
        // movie collections too ("thor" finds the Thor Collection); first when you came from Collections
        val collections = coroutineScope.async { if (pick) emptyList() else withTimeoutOrNull(15_000) { Collections.search(q) }.orEmpty() }
        // people too ("vidya balan" finds her work): Starring, Supporting, Directed by, Appearances
        val people = coroutineScope.async { if (pick) null else withTimeoutOrNull(20_000) { Tmdb.people(q) } }
        var found = 0
        fun addCollections(items: List<Item>) {
            if (items.isEmpty()) return
            fresh.add(Row("Collections", items, wide = true, kind = "collections"))
            show(false)
            found += items.size
        }
        val asked = catalogs.map { c ->
            c to coroutineScope.async {
                withTimeoutOrNull(15_000) {
                    try {
                        Api.read(c.addon.url("catalog", c.type, c.id, extra)) { j -> j.optJSONArray("metas").objects()
                            .map(Item::from).filter { it.id.isNotEmpty() }
                            .map { if (it.type.isEmpty()) it.copy(type = c.type) else it } }
                    } catch (_: Exception) { null }
                }
            }
        }
        for ((c, answer) in asked) {
            val items = answer.await()?.let { fillCaptions(it) }?.let { exactFirst(it, q) } ?: continue
            if (items.isEmpty()) continue
            // one row per kind: a second add-on's answers join the first one's row
            val title = typeName(c.type)
            val at = fresh.indexOfFirst { it.title == title }
            if (at >= 0) {
                val merged = (fresh[at].items + items).distinctBy { it.id }
                found += merged.size - fresh[at].items.size
                fresh[at] = Row(title, merged)
            } else {
                fresh.add(Row(title, items))
                found += items.size
            }
            show(false)
        }
        addCollections(collections.await())
        val who = people.await()
        val rows = who?.rows.orEmpty()
        // a person's name with no title of that exact name: their work comes first and the add-ons'
        // word matches ("Where Is Vidya Balan?") go in one row under it; else people rows follow as before
        val titled = fresh.filter { it.kind != "collections" }
        val exact = titled.any { r -> r.items.any { norm(it.name) == norm(q) } }
        android.util.Log.i("Marquee", "search \"$q\": rows=${fresh.map { "${it.title}:${it.items.size}" }} people=${who?.rows?.size} strong=${who?.strong} exact=$exact held=$held")
        if (who != null && who.strong && !exact && rows.isNotEmpty()) {
            val matches = titled.flatMap { it.items }.distinctBy { it.id }
            // the person's rows, then the word matches, then any collections
            val others = fresh.filter { it.kind == "collections" }
            fresh.clear()
            fresh.addAll(rows)
            if (matches.isNotEmpty()) fresh.add(Row("Titles matching “$q”", matches))
            fresh.addAll(others)
            found = fresh.sumOf { it.items.size }
        } else if (!exact || who?.strong == true) {
            // a loose name match ("300" finds André 3000) only when no title is called what you typed; a strong match
            // (the typed words are nearly the person's whole name) always shows, a same-named title only leads it
            personAhead = exact
            for (r in rows) { fresh.add(r); found += r.items.size }
        }
        show(true)
        android.util.Log.i("Marquee", "search \"$q\": shown=${this.rows.rows.map { "${it.title}:${it.items.size}" }} found=$found")
        count.text = if (found == 0) "Nothing found for “$q”" else "$found ${if (found == 1) "result" else "results"}"
        if (!pick) { last = Kept(q, fresh.toList(), count.text.toString()); prefs.edit().putString("last_search", q).apply() }
    }

    /**
     * Row order: the row holding the title you typed exactly first (the film "300"), then Movies,
     * Shows and other titles, then Collections, then a person's rows. Collections never lead.
     */
    private fun ranked(rows: List<Row>, q: String, personAhead: Boolean = false): List<Row> {
        val n = norm(q)
        fun exact(r: Row) = r.kind != "collections" && r.items.any { norm(it.name) == n || norm("${it.name} ${it.year}") == n }
        val person = rows.filter { it.title.contains(" · ") }
        if (person.isNotEmpty() && rows.indexOf(person.first()) == 0) return rows // strong person search: their work leads, as built
        return rows.sortedBy { r ->
            when {
                exact(r) -> 0
                r.kind == "collections" -> 3
                r in person -> if (personAhead) 2 else 4
                r.title == "Movies" -> 1
                else -> 2
            }
        }
    }

    /** The title you typed exactly ("venom the last dance" = "Venom: The Last Dance") comes first; the rest keep the add-on's order */
    private fun norm(s: String) = s.lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

    private fun exactFirst(items: List<Item>, q: String): List<Item> {
        val n = norm(q)
        return items.sortedBy { when (norm(it.name)) { n -> 0; else -> if (norm("${it.name} ${it.year}") == n) 0 else 1 } }
    }

    /** Search answers often leave out the year and IMDb rating shown under each poster: read them from the title's details */
    private suspend fun fillCaptions(items: List<Item>): List<Item> {
        val scope = lifecycleScope
        return items.mapIndexed { i, it ->
            if ((it.year.isNotEmpty() && it.rating.isNotEmpty()) || i >= 30) scope.async { it }
            else scope.async {
                val m = withTimeoutOrNull(5_000) { Session.meta(it.type, it.id) } ?: return@async it
                val full = Item.from(m)
                it.copy(year = it.year.ifEmpty { full.year }, rating = it.rating.ifEmpty { full.rating })
            }
        }.map { it.await() }
    }

    /**
     * The keyboard's Search key, or a recent search: the keyboard closes (the standard IME call)
     * and the remote goes to the first result through the frame's results zone.
     */
    private fun goToResults() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(box.windowToken, 0)
        if (rows.rows.isNotEmpty()) list.post { focus(results) }
    }

    override fun onDestroy() {
        job?.cancel()
        super.onDestroy()
    }

    companion object {
        /** Discover's + Add a title: OK on a poster returns it */
        const val PICK = "pick"
        const val PICKED_ID = "picked_id"
        const val PICKED_TYPE = "picked_type"
        const val PICKED_NAME = "picked_name"
        private const val RECENT_SHOWN = 3

        /** The last search and its rows, while the app runs: Search opens showing them */
        private class Kept(val query: String, val rows: List<Row>, val count: String)
        private var last: Kept? = null
    }
}
