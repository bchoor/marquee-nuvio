package com.notdxbi.dxbi.tv

import androidx.media3.common.util.UnstableApi
import org.json.JSONObject

/** The player's extension points (PhoneHooks.kt). Marquee adds nothing through them */
object Phone {
    @UnstableApi
    fun player(host: PlayerHost, stream: JSONObject): PlayerHooks? = null
    fun offerOtherApp(activity: android.app.Activity, stream: JSONObject, reason: String, close: (openedElsewhere: Boolean) -> Unit) = false
}
