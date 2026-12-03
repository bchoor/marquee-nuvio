package com.notdxbi.dxbi.tv.marquee

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri

/**
 * Nuvio-based build: Nuvio owns the Application, so Marquee's parts (Sources, player, scrub pictures) are set up here
 * at start, as MarqueeApp does in Marquee. Posters stay with Nuvio's image loader.
 */
class MarqueeInit : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = context?.applicationContext as? Application ?: return false
        Api.init(app)
        Play.init(app)
        Prefs.init(app)
        Omdb.init(app)
        Tmdb.init(app)
        DoneWatch.init(app)
        WatchNext.init(app)
        NuvioStreams.init(app)
        com.notdxbi.dxbi.tv.PlaybackBus.listener = Play
        com.nuvio.tv.ui.navigation.MarqueeHandoff.opener = SourcesPickerActivity::open
        return true
    }
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
}
