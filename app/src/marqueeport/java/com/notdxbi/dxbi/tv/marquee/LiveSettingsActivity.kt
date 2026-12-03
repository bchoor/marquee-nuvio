package com.notdxbi.dxbi.tv.marquee

/**
 * Settings opened over a playing Live TV channel (from LiveHomeActivity). The same page, drawn
 * see-through, so the channel keeps playing behind it; Back returns to the channel's Home page.
 */
class LiveSettingsActivity : SettingsActivity() {
    override val overLive = true
}
