package com.notdxbi.dxbi.tv.marquee

import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The details band over Discover and Search: the poster the remote rests on, with its year, runtime,
 * rating, genres, a 3-line plot and the top 4 cast. What the card already knows shows at once; the rest
 * (runtime, genres, cast) loads only after the remote has rested on it for 250 ms, so scrolling past
 * posters costs nothing. Details come from Session.meta, which keeps the last 150 titles.
 */
class DetailsBand(private val act: AppCompatActivity, hint: String) {
    private val title = act.label(hint, 22f, Ui.MUTED, bold = true, reserve = true)
    private val facts = act.label("", 12f, Ui.MUTED, reserve = true)
    private val plot = act.label("", 14f, lines = 3, reserve = true).apply { setLineSpacing(0f, 1.15f) }
    private val cast = act.label("", 12f, Ui.MUTED, reserve = true)
    private var job: Job? = null
    private var shown: String? = null

    val view = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(act.dp(4), act.dp(6), act.dp(40), act.dp(6))
        minimumHeight = act.dp(118)
        addView(title)
        addView(facts, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = act.dp(4) })
        addView(plot, LinearLayout.LayoutParams((act.resources.displayMetrics.widthPixels * 0.62f).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = act.dp(6) })
        addView(cast, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = act.dp(4) })
        // the same three keys as on Home, said the same way
        addView(act.keyHints("OK" to "Details", "PLAY" to "Play now", "Hold OK" to "Trailer & more"),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = act.dp(8); bottomMargin = act.dp(6) })
    }

    fun show(item: Item) {
        if (shown == item.id) return
        shown = item.id
        job?.cancel()
        title.setTextColor(Ui.TEXT)
        title.text = item.name
        facts.text = line(item.year, "", item.rating, emptyList(), Omdb.labels(item.id))
        plot.text = item.description
        cast.text = ""
        job = act.lifecycleScope.launch {
            delay(250)
            val m = Session.meta(item.type, item.id) ?: return@launch
            if (shown != item.id) return@launch
            fun paint() {
                facts.text = line(
                    m.optString("releaseInfo", m.optString("year")).takeIf { it != "null" }.orEmpty().ifEmpty { item.year },
                    m.optString("runtime").takeIf { it != "null" }.orEmpty(),
                    m.optString("imdbRating").takeIf { it.isNotEmpty() && it != "null" } ?: item.rating,
                    m.optJSONArray("genres").strings().take(3),
                    Omdb.labels(item.id),
                )
            }
            paint()
            Omdb.fetch(item.id) { if (shown == item.id) paint() }
            m.optString("description").takeIf { it.isNotEmpty() && it != "null" }?.let { plot.text = it }
            val names = m.optJSONArray("cast").strings().take(4).joinToString(", ")
            cast.text = if (names.isEmpty()) "" else "Cast  ·  $names"
        }
    }

    private fun line(year: String, runtime: String, rating: String, genres: List<String>, scores: List<String>) =
        (listOf(year, runtime, rating.takeIf { it.isNotEmpty() && Prefs.showImdb }?.let { "★ $it" }.orEmpty()) + scores + genres)
            .filter { it.isNotEmpty() }.joinToString("  ·  ")
}
