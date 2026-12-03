package com.notdxbi.dxbi.tv.marquee

/**
 * Marquee's pages opened from Live TV's side menu. The same pages as Home, drawn see-through over
 * the channel, which keeps playing behind them (the Live TV player stays open underneath). Live TV
 * or Back closes this and the channel is full screen again; opening a film pauses the channel.
 */
class LiveHomeActivity : HomeActivity() {
    override val overLive = true
}
