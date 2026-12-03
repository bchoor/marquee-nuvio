package com.nuvio.tv.ui.navigation

import android.content.Context
import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavController

/**
 * Marquee build only (BuildConfig.MARQUEE_PLAYER): the Stream and Player routes hand the title to Marquee's own
 * Sources panel and player, set in [opener] when the app starts. The other builds never reach this.
 */
object MarqueeHandoff {
    /** The sidebar's Movies and TV Shows: Discover on one type */
    const val MOVIES = "marquee_movies"
    const val SHOWS = "marquee_shows"

    /** Starts Marquee's Sources panel for the route's arguments; [kind] is "stream" or "player" (play at once) */
    @JvmStatic var opener: ((Context, Bundle?, String) -> Unit)? = null

    @Composable
    fun Open(navController: NavController, args: Bundle?, kind: String) {
        val context = LocalContext.current
        LaunchedEffect(Unit) {
            opener?.invoke(context, args, kind)
            navController.popBackStack()
        }
    }
}
