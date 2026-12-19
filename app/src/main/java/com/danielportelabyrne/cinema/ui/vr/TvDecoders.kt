package com.danielportelabyrne.cinema.ui.vr

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import com.danielportelabyrne.cinema.data.vr.DecoderCaps

/**
 * The video decoders this TV really has, read from Android's MediaCodecList, not from a spec sheet. Jellyfin's
 * device profile and the "plays here" checks are built from these.
 */
object TvDecoders {
    private val MIMES = mapOf(
        MediaFormat.MIMETYPE_VIDEO_HEVC to "hevc",
        MediaFormat.MIMETYPE_VIDEO_AVC to "h264",
        MediaFormat.MIMETYPE_VIDEO_VP9 to "vp9",
        MediaFormat.MIMETYPE_VIDEO_AV1 to "av1",
    )

    val video: List<DecoderCaps> by lazy {
        val out = ArrayList<DecoderCaps>()
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (info.isEncoder) continue
            for (type in info.supportedTypes) {
                val codec = MIMES[type.lowercase()] ?: continue
                val caps = try { info.getCapabilitiesForType(type) } catch (_: Exception) { continue }
                val v = caps.videoCapabilities ?: continue
                val w = v.supportedWidths.upper; val h = v.supportedHeights.upper
                // Width and height limits are separate, and the area is limited too: take the largest frame it accepts,
                // trying 2:1 (a 360 or stereo 180 frame) when the full square is too big.
                val (maxW, maxH) = listOf(w to h, w to w / 2, h * 2 to h, w to w * 9 / 16).firstOrNull { (a, b) -> v.isSizeSupported(a, b) } ?: (w to h)
                val fps = try { v.getSupportedFrameRatesFor(maxW, maxH).upper } catch (_: Exception) { null }
                val tenBit = caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 && codec == "hevc" ||
                    it.profile == MediaCodecInfo.CodecProfileLevel.VP9Profile2 && codec == "vp9" }
                out += DecoderCaps(codec, isHardware(info), maxW, maxH, fps, caps.profileLevels.map { it.profile.toString() }.distinct(), tenBit)
            }
        }
        out
    }

    /**
     * Whether a decoder is a hardware one. MediaCodecInfo says so itself from API 29; before that (Fire OS 6 is API 25)
     * Android's own software decoders are the ones named OMX.google.* or c2.android.*, and the rest are the chip's.
     */
    private fun isHardware(info: MediaCodecInfo): Boolean =
        if (android.os.Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
        else !info.name.startsWith("OMX.google.", ignoreCase = true) && !info.name.startsWith("c2.android.", ignoreCase = true)

    val audio: List<String> by lazy {
        val map = mapOf("audio/mp4a-latm" to "aac", "audio/mpeg" to "mp3", "audio/opus" to "opus", "audio/flac" to "flac",
            "audio/vorbis" to "vorbis", "audio/ac3" to "ac3", "audio/eac3" to "eac3")
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }.flatMap { it.supportedTypes.toList() }
            .mapNotNull { map[it.lowercase()] }.distinct()
            // The software decoder bundled with the app covers what the system lacks.
            .plus(listOf("ac3", "eac3", "dts", "truehd")).distinct()
    }

    /** A line for the diagnostics page, like "HEVC 8192×4096 @60 10-bit (hw)". */
    fun summary(): List<String> = video.filter { it.hardware }.sortedBy { it.codec }.map { d ->
        "${d.codec.uppercase()} ${d.maxWidth}×${d.maxHeight}" + (d.maxFpsAtMax?.let { " @${it.toInt()}" } ?: "") + (if (d.tenBit) " 10-bit" else "")
    }
}
