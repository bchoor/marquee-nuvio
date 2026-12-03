package com.notdxbi.dxbi.tv.marquee

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle

/**
 * Nuvio-based build: Marquee's Sources panel (cards, filter pill and sheet, ranking, DOWN chips, autoplay) over
 * Nuvio's title page. A pick starts Marquee's player, as on Marquee's own title page.
 */
class SourcesPickerActivity : TitleActivity() {
    override val asOverlay: Boolean get() = true
    override val startsPlayer: Boolean get() = true
    override val pageBackground: Int get() = Color.TRANSPARENT

    companion object {
        /** Nuvio's Stream or Player route arguments to Marquee's title extras; "player" plays the best source at once */
        fun open(context: Context, args: Bundle?, kind: String) {
            fun a(k: String) = args?.getString(k).orEmpty()
            val id = a("contentId").ifEmpty { a("videoId").substringBefore(':') }
            context.startActivity(Intent(context, SourcesPickerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("id", id).putExtra("type", a("contentType"))
                .putExtra("name", a("contentName").ifEmpty { a("title") })
                .putExtra("poster", a("poster")).putExtra("background", a("backdrop").ifEmpty { a("poster") })
                .putExtra("year", a("year")).putExtra("videoId", a("videoId").ifEmpty { id })
                .putExtra("autoplay", kind == "player"))
        }
    }
}
