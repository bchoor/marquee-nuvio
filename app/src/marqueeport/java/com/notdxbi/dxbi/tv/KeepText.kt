package com.notdxbi.dxbi.tv

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy

/**
 * Subtitles that switch without the picture stopping.
 *
 * A file's subtitle tracks are read all the time, whether one is showing or not. Media3 drops the
 * lines of a subtitle track nobody shows, so turning one on used to make the file seek to where it
 * was: every decoder started again, and the picture froze and jumped. Here every subtitle track stays
 * on inside the file, the ones not showing are skipped along as the video plays, and picking one only
 * hands its lines to the subtitle renderer: the picture and sound never notice.
 *
 * (Only for plain files such as MKV and MP4: HLS and DASH would download every subtitle language.)
 */
@OptIn(UnstableApi::class)
class KeepTextFactory(private val inner: MediaSource.Factory) : MediaSource.Factory {
    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider) = apply { inner.setDrmSessionManagerProvider(provider) }
    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy) = apply { inner.setLoadErrorHandlingPolicy(policy) }
    override fun getSupportedTypes(): IntArray = inner.supportedTypes
    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val source = inner.createMediaSource(mediaItem)
        val local = mediaItem.localConfiguration ?: return source
        val type = androidx.media3.common.util.Util.inferContentTypeForUriAndMimeType(local.uri, local.mimeType)
        return if (type == C.CONTENT_TYPE_OTHER) KeepTextSource(source) else source
    }
}

@OptIn(UnstableApi::class)
private class KeepTextSource(source: MediaSource) : WrappingMediaSource(source) {
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        KeepTextPeriod(mediaSource.createPeriod(id, allocator, startPositionUs))

    override fun releasePeriod(mediaPeriod: MediaPeriod) = mediaSource.releasePeriod((mediaPeriod as KeepTextPeriod).inner)
}

@OptIn(UnstableApi::class)
private class KeepTextPeriod(val inner: MediaPeriod) : MediaPeriod {
    /** The subtitle tracks kept on (one-track groups: what files and side-loaded subtitles have) */
    private var kept = emptyList<Int>()
    /** The file's own streams: one per renderer first, then one per kept subtitle track */
    private var innerStreams = arrayOfNulls<SampleStream>(0)
    /** Which kept subtitle tracks the player is reading now */
    private val inUse = mutableSetOf<Int>()
    private var renderers = 0

    override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
        inner.prepare(object : MediaPeriod.Callback {
            override fun onPrepared(mediaPeriod: MediaPeriod) = callback.onPrepared(this@KeepTextPeriod)
            override fun onContinueLoadingRequested(source: MediaPeriod) = callback.onContinueLoadingRequested(this@KeepTextPeriod)
        }, positionUs)
    }

    override fun maybeThrowPrepareError() = inner.maybeThrowPrepareError()
    override fun getTrackGroups(): TrackGroupArray = inner.trackGroups
    override fun getStreamKeys(trackSelections: List<ExoTrackSelection>): List<StreamKey> = inner.getStreamKeys(trackSelections)

    override fun selectTracks(
        selections: Array<out ExoTrackSelection?>,
        mayRetainStreamFlags: BooleanArray,
        streams: Array<SampleStream?>,
        streamResetFlags: BooleanArray,
        positionUs: Long,
    ): Long {
        val groups = inner.trackGroups
        if (innerStreams.isEmpty()) {
            renderers = selections.size
            kept = (0 until groups.length).filter { groups[it].type == C.TRACK_TYPE_TEXT && groups[it].length == 1 }
            innerStreams = arrayOfNulls(renderers + kept.size)
        }
        val total = renderers + kept.size
        val sel = arrayOfNulls<ExoTrackSelection>(total)
        val retain = BooleanArray(total)
        val ins = arrayOfNulls<SampleStream>(total)
        val reset = BooleanArray(total)
        // which kept track each renderer wants (-1: none of ours, passed on as it is)
        val wants = IntArray(renderers) { i -> selections[i]?.let { s -> kept.indexOf(groups.indexOf(s.trackGroup)) } ?: -1 }
        for (i in 0 until renderers) {
            // (a renderer moving onto a kept track lets go of what it had in the file's own slot)
            sel[i] = if (wants[i] >= 0) null else selections[i]
            retain[i] = wants[i] < 0 && mayRetainStreamFlags[i]
            ins[i] = innerStreams[i]
        }
        for (k in kept.indices) {
            val j = renderers + k
            sel[j] = FixedTrackSelection(groups[kept[k]], 0)
            retain[j] = innerStreams[j] != null
            ins[j] = innerStreams[j]
        }
        val at = inner.selectTracks(sel, retain, ins, reset, positionUs)
        for (j in 0 until total) innerStreams[j] = ins[j]
        inUse.clear()
        for (i in 0 until renderers) {
            val k = wants[i]
            if (k < 0) {
                streams[i] = ins[i]
                streamResetFlags[i] = reset[i]
            } else {
                val stream = ins[renderers + k]
                streamResetFlags[i] = reset[renderers + k] || streams[i] !== stream || !mayRetainStreamFlags[i]
                streams[i] = stream
                inUse += k
            }
        }
        return at
    }

    override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
        // the subtitle tracks not showing are moved along with the video (10 s behind, so a line
        // already on screen, or one held back by the subtitle timing, still shows when picked)
        val behind = (positionUs - 10_000_000L).coerceAtLeast(0L)
        for (k in kept.indices) if (k !in inUse) innerStreams.getOrNull(renderers + k)?.skipData(behind)
        inner.discardBuffer(positionUs, toKeyframe)
    }

    override fun readDiscontinuity() = inner.readDiscontinuity()
    override fun seekToUs(positionUs: Long) = inner.seekToUs(positionUs)
    override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters) = inner.getAdjustedSeekPositionUs(positionUs, seekParameters)
    override fun getBufferedPositionUs() = inner.bufferedPositionUs
    override fun getNextLoadPositionUs() = inner.nextLoadPositionUs
    override fun continueLoading(loadingInfo: LoadingInfo) = inner.continueLoading(loadingInfo)
    override fun isLoading() = inner.isLoading
    override fun reevaluateBuffer(positionUs: Long) = inner.reevaluateBuffer(positionUs)
}
