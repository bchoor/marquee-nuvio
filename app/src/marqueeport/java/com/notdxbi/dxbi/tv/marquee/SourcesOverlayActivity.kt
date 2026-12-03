package com.notdxbi.dxbi.tv.marquee

import android.graphics.Color

/**
 * The player's Sources button: the title page's own Sources panel (same cards, filter pill and sheet) over the
 * playing video, on a see-through page. Nothing is drawn again here: [TitleActivity] hides its left column and the
 * menu when [asOverlay] is on, and OK on a card hands the source to [Play.switchTo] and closes.
 */
class SourcesOverlayActivity : TitleActivity() {
    override val asOverlay: Boolean get() = true
    override val pageBackground: Int get() = Color.TRANSPARENT
}
