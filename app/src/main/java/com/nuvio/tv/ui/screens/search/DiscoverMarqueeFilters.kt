package com.nuvio.tv.ui.screens.search

import com.nuvio.tv.domain.model.MetaPreview
import java.time.LocalDate

/**
 * Marquee build (BuildConfig.MARQUEE_PLAYER): Discover's Years and Score filters, the same choices as Marquee's
 * Browse. Add-on catalogs take only a genre, so these are applied to the results the catalog returns.
 */
internal object DiscoverMarqueeFilters {
    private val thisYear = LocalDate.now().year
    /** label to year range (0 = open end) */
    val years: List<Pair<String, Pair<Int, Int>>> = listOf(
        "Any year" to (0 to 0), "This year" to (thisYear to 0), "Last 5 years" to (thisYear - 4 to 0),
        "2020s" to (2020 to 2029), "2010s" to (2010 to 2019), "2000s" to (2000 to 2009), "1990s" to (1990 to 1999),
        "1980s" to (1980 to 1989), "Before 1980" to (0 to 1979)
    )
    val scores: List<Pair<String, Float>> = listOf("Any score" to 0f, "6+" to 6f, "7+" to 7f, "7.5+" to 7.5f, "8+" to 8f)

    fun matches(item: MetaPreview, year: Int, score: Int): Boolean {
        val (from, to) = years[year].second
        if (from != 0 || to != 0) {
            val y = item.releaseInfo?.let { Regex("""\d{4}""").find(it)?.value?.toIntOrNull() } ?: return false
            if (from != 0 && y < from) return false
            if (to != 0 && y > to) return false
        }
        val min = scores[score].second
        if (min > 0f && (item.imdbRating ?: 0f) < min) return false
        return true
    }
}
