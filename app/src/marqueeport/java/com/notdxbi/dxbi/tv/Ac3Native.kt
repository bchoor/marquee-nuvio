package com.notdxbi.dxbi.tv

import java.nio.ByteBuffer

/** FFmpeg's Dolby Digital (AC-3) encoder, in the same small FFmpeg as the DTS and TrueHD decoders (native/ffmpeg); missing in builds made without the NDK */
object Ac3Native {
    // In the Nuvio-based build the FFmpeg library is Nuvio's, which has no such encoder entry points: Nuvio's
    // FfmpegAudioRenderer re-encodes DTS and TrueHD to Dolby Digital itself (see PlayerActivity.Renderers)
    val loaded: Boolean = false

    @JvmStatic external fun open(sampleRate: Int, channels: Int, bitrate: Int): Long
    @JvmStatic external fun frameSize(handle: Long): Int
    /** [pcm]: one frame of interleaved 16-bit samples; the AC-3 frame goes in [out], its size returned */
    @JvmStatic external fun encode(handle: Long, pcm: ByteBuffer, out: ByteBuffer): Int
    @JvmStatic external fun close(handle: Long)
}
