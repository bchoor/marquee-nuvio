package com.notdxbi.dxbi.tv.marquee

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Content plugins on the Marquee server (marquee-server docs/plugins.md). Each one the TV turns on in
 * Settings → Plugins becomes an add-on (the server's Stremio view of it), so its rows, title pages and
 * sources use the app's own screens, and gets its own page in the side menu. Its rows stay off Home.
 * Off unless turned on: with none on, nothing here is asked for.
 */
object Plugins {
    /** Add-on ids of plugins: "marquee.plugin.<plugin id>" */
    private const val PREFIX = "marquee.plugin."
    /** Side menu keys of plugin pages: "plugin:<plugin id>" */
    const val PAGE = "plugin:"

    class Info(val id: String, val name: String, val up: Boolean, val signIn: Boolean)

    private val JSON = "application/json".toMediaType()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val base get() = MarqueeServer.normal(MarqueeServer.address)

    /** The plugins this TV turned on, as "id=Name" lines (kept with the name, so the side menu needs no call) */
    val on: List<Pair<String, String>>
        get() = if (!MarqueeServer.connected) emptyList() else Prefs.set("plugins_on").mapNotNull { l ->
            l.split('=', limit = 2).takeIf { it.size == 2 && it[0].isNotEmpty() }?.let { it[0] to it[1] }
        }.sortedBy { it.second }

    fun setOn(id: String, name: String, yes: Boolean) =
        Prefs.setSet("plugins_on", Prefs.set("plugins_on").filterNot { it.startsWith("$id=") }.toSet().let { if (yes) it + "$id=$name" else it })

    fun isOn(id: String) = on.any { it.first == id }

    /** Whether an add-on is a plugin's (its rows go on the plugin's page, not Home) */
    fun owns(a: Addon) = a.id.startsWith(PREFIX)
    fun pluginOf(a: Addon) = a.id.removePrefix(PREFIX)

    /** A plugin's title or episode id ("<plugin>:…") */
    fun ownsId(id: String) = on.any { id.startsWith(it.first + ":") }

    /** The server's plugins (GET /plugins); empty without a server or on any error */
    suspend fun list(): List<Info> = if (!MarqueeServer.connected) emptyList() else withContext(Dispatchers.IO) {
        try {
            MarqueeServer.http.newCall(Request.Builder().url("$base/plugins").cacheControl(CacheControl.FORCE_NETWORK).build()).execute().use { r ->
                if (!r.isSuccessful) return@use emptyList()
                JSONObject(r.body?.string().orEmpty()).optJSONArray("plugins").objects().map { p ->
                    val m = p.optJSONObject("manifest")
                    Info(p.optString("id"), m?.optString("name")?.ifEmpty { null } ?: p.optString("id"), p.optBoolean("up"),
                        m?.optJSONArray("capabilities").strings().contains("signin"))
                }.filter { it.id.isNotEmpty() }
            }
        } catch (_: Exception) { emptyList() }
    }

    /** The turned-on plugins as add-ons, after the account's own; a plugin that is down is left out */
    suspend fun addons(): List<Addon> = on.mapNotNull { (id, _) ->
        val url = "$base/plugins/$id/stremio/manifest.json"
        try { Api.read(url, 10_000) { Addon(url, it) } } catch (_: Exception) { null }
    }

    // ---- Sign-in (device code) ----
    class Code(val code: String, val url: String, val intervalS: Int)

    /** Whether the plugin is signed in, and as whom ("" when it doesn't say) */
    suspend fun signedIn(id: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            MarqueeServer.http.newCall(Request.Builder().url("$base/plugins/$id/signin").cacheControl(CacheControl.FORCE_NETWORK).build()).execute().use { r ->
                if (!r.isSuccessful) return@use false to ""
                JSONObject(r.body?.string().orEmpty()).let { it.optBoolean("signed_in") to it.optString("account") }
            }
        } catch (_: Exception) { false to "" }
    }

    suspend fun signInStart(id: String): Code? = withContext(Dispatchers.IO) {
        try { post("$base/plugins/$id/signin/start", JSONObject())?.let { Code(it.optString("code"), it.optString("url"), it.optInt("interval_s", 5).coerceIn(2, 30)) } }
        catch (_: Exception) { null }
    }

    /** "pending", "done", "expired" or "error" */
    suspend fun signInPoll(id: String): String = withContext(Dispatchers.IO) {
        try { post("$base/plugins/$id/signin/poll", JSONObject())?.optString("state")?.ifEmpty { null } ?: "error" } catch (_: Exception) { "error" }
    }

    // ---- Progress ----
    /**
     * Where a plugin episode was left ("<plugin>:<series>:<season>:<episode>"), for the plugin's own Up next
     * (POST /plugins/{id}/stream/progress). Sent when the player closes or the episode finishes.
     */
    fun progress(videoId: String, ms: Long, durationMs: Long) {
        val id = on.firstOrNull { videoId.startsWith(it.first + ":") }?.first ?: return
        val f = videoId.removePrefix("$id:").split(':')
        if (f.size < 3 || durationMs <= 0) return
        val season = f[f.size - 2].toIntOrNull() ?: return
        val episode = f[f.size - 1].toIntOrNull() ?: return
        val body = JSONObject().put("series", f.dropLast(2).joinToString(":")).put("season", season).put("episode", episode)
            .put("ms", ms).put("duration_ms", durationMs)
        scope.launch { try { post("$base/plugins/$id/stream/progress", body) } catch (_: Exception) { } }
    }

    private fun post(url: String, body: JSONObject): JSONObject? =
        MarqueeServer.http.newCall(Request.Builder().url(url).post(body.toString().toRequestBody(JSON)).build()).execute().use { r ->
            if (!r.isSuccessful) null else JSONObject(r.body?.string().orEmpty().ifEmpty { "{}" })
        }

    // ---- Profile ----
    /**
     * This TV's app profile (Settings → Profile): "" is the main one. Calls to the server carry it
     * (X-Marquee-Profile), so Trakt and plugins answer for that profile.
     */
    val profile: String get() = Prefs.text("profile")

    /** The other profiles used on this TV (Main is always there): the launch picker lists them */
    val profiles: List<String> get() = Prefs.set("profiles").filter { it.isNotEmpty() }.sorted()

    /** Sets this TV's profile; a named one is remembered for the launch picker */
    fun useProfile(name: String) {
        Prefs.setText("profile", name)
        if (name.isNotEmpty() && name !in Prefs.set("profiles")) { Prefs.setSet("profiles", Prefs.set("profiles") + name); Household.changed() }
    }

    /** How a profile name reads on screen: "living-room" is "Living room" */
    fun profileLabel(name: String) = if (name.isEmpty()) mainName.ifEmpty { "Main" } else Prefs.text("profile_label:$name").ifEmpty { null } ?: name.replace('-', ' ').replaceFirstChar { it.uppercase() }

    /** The main profile's name on screen (Settings → Profile); "" shows "Main" */
    var mainName: String
        get() = Prefs.text("profile_main_name").trim()
        set(v) { val n = v.trim().take(32); if (n != mainName) { Prefs.setText("profile_main_name", n); Household.changed() } }

    /** A name the server takes: lower case letters, digits and dashes, up to 32 */
    fun profileName(typed: String): String =
        typed.trim().lowercase().replace(Regex("[^a-z0-9-]+"), "-").trim('-').take(32).let { if (it == "main") "" else it }
}
