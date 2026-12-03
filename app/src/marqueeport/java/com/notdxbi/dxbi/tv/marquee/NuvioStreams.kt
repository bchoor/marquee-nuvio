package com.notdxbi.dxbi.tv.marquee

import android.content.Context
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.repository.StreamRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull
import org.json.JSONObject

/**
 * Nuvio-based build: the Sources panel lists what Nuvio finds for a title (its installed add-ons and its own
 * TorBox, Premiumize and Jellyfin connections), each stream turned into Marquee's [Source] (the add-on's
 * Stremio stream object), so ranking, filters and DOWN chips work as in Marquee.
 */
object NuvioStreams {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Deps { fun streams(): StreamRepository }

    private var context: Context? = null
    fun init(context: Context) { this.context = context.applicationContext }

    /** Every answer so far, as it grows; null when Nuvio's streams can't be reached (then Marquee asks its own add-ons) */
    fun feed(type: String, videoId: String): Flow<List<Source>>? {
        val ctx = context ?: return null
        val repo = try { EntryPointAccessors.fromApplication(ctx, Deps::class.java).streams() } catch (_: Exception) { return null }
        val parts = videoId.split(':')
        val season = parts.getOrNull(1)?.toIntOrNull()
        val episode = parts.getOrNull(2)?.toIntOrNull()
        return repo.getStreamsFromAllAddons(type, videoId, season, episode, contentId = parts[0]).mapNotNull { r ->
            (r as? NetworkResult.Success)?.data?.flatMap { group -> group.streams.mapNotNull { toSource(it) } }
        }
    }

    private val addons = HashMap<String, Addon>()

    private fun toSource(s: Stream): Source? {
        val url = s.getStreamUrl()?.takeIf { it.isNotBlank() } ?: return null
        val addon = addons.getOrPut(s.addonName) {
            Addon("nuvio://${s.addonName}/manifest.json", JSONObject().put("id", "nuvio." + s.addonName).put("name", s.addonName))
        }
        val json = JSONObject().put("url", url)
            .put("name", s.name.orEmpty()).put("title", s.title.orEmpty()).put("description", s.description.orEmpty())
        s.infoHash?.takeIf { it.isNotBlank() }?.let { json.put("infoHash", it).put("fileIdx", s.fileIdx ?: 0) }
        s.behaviorHints?.let { h ->
            val hints = JSONObject()
            h.filename?.let { hints.put("filename", it) }
            h.bingeGroup?.let { hints.put("bingeGroup", it) }
            h.videoSize?.let { hints.put("videoSize", it) }
            h.proxyHeaders?.request?.takeIf { it.isNotEmpty() }?.let { req ->
                hints.put("proxyHeaders", JSONObject().put("request", JSONObject(req)))
            }
            json.put("behaviorHints", hints)
        }
        return Source(addon, json)
    }
}
