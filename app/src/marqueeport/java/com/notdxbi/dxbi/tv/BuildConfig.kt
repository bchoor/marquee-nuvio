package com.notdxbi.dxbi.tv

/** Marquee's build switches inside the Nuvio-based build (the Nuvio app's own BuildConfig is com.nuvio.tv.BuildConfig) */
object BuildConfig {
    @JvmField val DEBUG: Boolean = com.nuvio.tv.BuildConfig.DEBUG
    const val PLAY: Boolean = false
    const val VERSION_NAME: String = com.nuvio.tv.BuildConfig.VERSION_NAME
    const val EMBY_DEFAULT: String = ""
    const val LIVE_PLAYLIST: String = ""
    const val LIVE_EPG: String = ""
}
