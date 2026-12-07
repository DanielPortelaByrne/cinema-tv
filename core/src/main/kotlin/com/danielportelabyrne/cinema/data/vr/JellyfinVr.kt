package com.danielportelabyrne.cinema.data.vr

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** What the VR code needs from a signed-in Jellyfin (JellyfinClient implements it). */
interface JellyfinGateway {
    /** The server's address, without a trailing slash. */
    val base: String
    val userId: String?
    /** The Authorization header for playback and API calls, or null when signed out. */
    fun authorization(): String?
    /** A signed-in call; the body, or null on any failure. */
    fun call(method: String, pathAndQuery: String, json: String? = null): String?
}

/** One decoder the device has for a codec, as Android's MediaCodecInfo reports it. */
data class DecoderCaps(
    val codec: String,
    val hardware: Boolean,
    val maxWidth: Int,
    val maxHeight: Int,
    /** Highest frame rate the decoder claims at its largest size; null when it does not say. */
    val maxFpsAtMax: Double?,
    val profiles: List<String> = emptyList(),
    /** Whether 10-bit (Main10) is listed. */
    val tenBit: Boolean = false
)

/**
 * The Jellyfin device profile for a headset, built from the decoders it really has, not from a spec sheet. Video Jellyfin
 * can send untouched is played untouched; anything else is remuxed (container or audio only) where possible.
 * AV1 is only listed when a hardware AV1 decoder exists (Quest 2 has none).
 */
object QuestDeviceProfile {
    private val VIDEO_ORDER = listOf("hevc", "h264", "vp9", "av1")

    fun usableVideoCodecs(decoders: List<DecoderCaps>): List<String> =
        VIDEO_ORDER.filter { c -> decoders.any { it.codec == c && (it.hardware || c == "h264") } }

    fun build(decoders: List<DecoderCaps>, audioCodecs: List<String>, maxBitrate: Int = 200_000_000, name: String = "Cinema VR"): JSONObject {
        val video = usableVideoCodecs(decoders)
        val audio = audioCodecs.ifEmpty { listOf("aac", "mp3", "opus", "flac", "vorbis") }
        val direct = JSONArray()
            .put(JSONObject().put("Type", "Video").put("Container", "mp4,m4v,mov").put("VideoCodec", video.filter { it != "vp9" }.joinToString(",")).put("AudioCodec", audio.joinToString(",")))
            .put(JSONObject().put("Type", "Video").put("Container", "mkv,webm").put("VideoCodec", video.joinToString(",")).put("AudioCodec", audio.joinToString(",")))
        val transcoding = JSONArray()
            // Remux into HLS without touching the video: Direct Stream.
            .put(JSONObject().put("Type", "Video").put("Container", "mp4").put("Protocol", "hls").put("Context", "Streaming")
                .put("VideoCodec", video.filter { it == "hevc" || it == "h264" }.joinToString(",")).put("AudioCodec", "aac")
                .put("BreakOnNonKeyFrames", true).put("MaxAudioChannels", "6").put("CopyTimestamps", false))
        val codecProfiles = JSONArray()
        for (c in video) {
            val best = decoders.filter { it.codec == c }.maxByOrNull { it.maxWidth.toLong() * it.maxHeight } ?: continue
            val conditions = JSONArray()
                .put(cond("LessThanEqual", "Width", best.maxWidth))
                .put(cond("LessThanEqual", "Height", best.maxHeight))
            if (c == "hevc" && !best.tenBit) conditions.put(cond("LessThanEqual", "VideoBitDepth", 8))
            codecProfiles.put(JSONObject().put("Type", "Video").put("Codec", c).put("Conditions", conditions))
        }
        return JSONObject()
            .put("Name", name)
            .put("MaxStreamingBitrate", maxBitrate).put("MaxStaticBitrate", maxBitrate).put("MusicStreamingTranscodingBitrate", 192_000)
            .put("DirectPlayProfiles", direct).put("TranscodingProfiles", transcoding).put("CodecProfiles", codecProfiles)
            .put("SubtitleProfiles", JSONArray().put(JSONObject().put("Format", "srt").put("Method", "External")))
    }

    private fun cond(op: String, prop: String, value: Int) =
        JSONObject().put("Condition", op).put("Property", prop).put("Value", value.toString()).put("IsRequired", true)

    /** Whether a decoder can play [width]x[height] at [fps] of [codec]: the size must fit, and the pixel rate too when known. */
    fun canDecode(decoders: List<DecoderCaps>, codec: String, width: Int, height: Int, fps: Double?): Boolean {
        val c = when (codec.lowercase()) { "h265", "hevc", "hvc1", "hev1" -> "hevc"; "avc", "avc1", "h264" -> "h264"; else -> codec.lowercase() }
        return decoders.any { d ->
            d.codec == c && d.hardware && width <= d.maxWidth && height <= d.maxHeight &&
                (fps == null || d.maxFpsAtMax == null || width.toDouble() * height * fps <= d.maxWidth.toDouble() * d.maxHeight * d.maxFpsAtMax * 1.02)
        }
    }
}

/** How Jellyfin will send a video. */
enum class PlayMethod(val label: String) { DIRECT_PLAY("Direct Play"), DIRECT_STREAM("Direct Stream"), TRANSCODE("Transcoding") }

/** A playable Jellyfin stream for the headset. The token travels in [headers], never in [url]. */
data class JellyfinStream(
    val url: String, val headers: Map<String, String>, val method: PlayMethod, val itemId: String, val mediaSourceId: String,
    val playSessionId: String?, val container: String?, val videoCodec: String?, val width: Int?, val height: Int?, val fps: Double?,
    val bitrateKbps: Int?, val transcodeReasons: List<String>
) { override fun toString() = "JellyfinStream(${method.label}, $videoCodec ${width}x$height)" }

/** What [JellyfinVrPlayback.choose] decided: a stream to play, or why not. */
sealed class PlaybackChoice {
    data class Play(val stream: JellyfinStream) : PlaybackChoice()
    data class Refused(val reason: String) : PlaybackChoice()
}

/**
 * Asks Jellyfin how it would send an item to this headset (PlaybackInfo with [QuestDeviceProfile]) and picks Direct Play,
 * then Direct Stream (a remux), and only then a transcode. Re-encoding the video of an 8K-class file on the server is
 * refused unless [allowVideoTranscode]: it would bring a Steam Deck to its knees and still stutter.
 */
object JellyfinVrPlayback {
    fun playbackInfoBody(profile: JSONObject, startMs: Long, allowTranscode: Boolean): String = JSONObject()
        .put("DeviceProfile", profile).put("StartTimeTicks", startMs * 10_000L)
        .put("EnableDirectPlay", true).put("EnableDirectStream", true).put("EnableTranscoding", allowTranscode)
        .put("AllowVideoStreamCopy", true).put("AllowAudioStreamCopy", true).put("AutoOpenLiveStream", true).toString()

    fun choose(base: String, itemId: String, json: String, auth: String, allowVideoTranscode: Boolean): PlaybackChoice {
        val o = try { JSONObject(json) } catch (_: Exception) { return PlaybackChoice.Refused("Jellyfin gave an unexpected answer") }
        o.optString("ErrorCode").takeIf { it.isNotBlank() }?.let { return PlaybackChoice.Refused("Jellyfin can't play it: $it") }
        val source = o.optJSONArray("MediaSources")?.optJSONObject(0) ?: return PlaybackChoice.Refused("Jellyfin has no playable copy")
        val session = o.optString("PlaySessionId").ifBlank { null }
        val sourceId = source.optString("Id")
        val video = source.optJSONArray("MediaStreams")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.firstOrNull { it.optString("Type") == "Video" } }
        val width = video?.optInt("Width", 0)?.takeIf { it > 0 }
        val height = video?.optInt("Height", 0)?.takeIf { it > 0 }
        val fps = video?.optDouble("RealFrameRate")?.takeIf { !it.isNaN() && it > 0 } ?: video?.optDouble("AverageFrameRate")?.takeIf { !it.isNaN() && it > 0 }
        val codec = video?.optString("Codec")?.ifBlank { null }
        val bitrate = (source.optLong("Bitrate", 0) / 1000).toInt().takeIf { it > 0 }
        val headers = mapOf("Authorization" to auth)
        val enc = { s: String -> URLEncoder.encode(s, "UTF-8") }
        val container = source.optString("Container").ifBlank { null }
        if (source.optBoolean("SupportsDirectPlay")) {
            val url = "$base/Videos/${enc(itemId)}/stream?static=true&mediaSourceId=${enc(sourceId)}" + (session?.let { "&PlaySessionId=${enc(it)}" } ?: "")
            return PlaybackChoice.Play(JellyfinStream(url, headers, PlayMethod.DIRECT_PLAY, itemId, sourceId, session, container, codec, width, height, fps, bitrate, emptyList()))
        }
        val transcodeUrl = source.optString("TranscodingUrl").ifBlank { null }
            ?: return PlaybackChoice.Refused("Jellyfin would have to convert this video, and conversion is off")
        val reasons = Regex("""TranscodeReasons=([^&]+)""").find(transcodeUrl)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val copiesVideo = Regex("""[?&]VideoCodec=copy""", RegexOption.IGNORE_CASE).containsMatchIn(transcodeUrl) ||
            reasons.isNotEmpty() && reasons.all { it.startsWith("Container") || it.startsWith("Audio") || it == "DirectPlayError" }
        val method = if (copiesVideo || source.optBoolean("SupportsDirectStream")) PlayMethod.DIRECT_STREAM else PlayMethod.TRANSCODE
        if (method == PlayMethod.TRANSCODE && !allowVideoTranscode && (width ?: 0) >= 3800)
            return PlaybackChoice.Refused("This ${QualityVariant.resolutionLabel(width, height) ?: "high-resolution"} video would need converting on the server in real time. " +
                "Pick a smaller version, or make a Quest-compatible copy from the Downloads page.")
        val url = if (transcodeUrl.startsWith("http")) transcodeUrl else base + transcodeUrl
        return PlaybackChoice.Play(JellyfinStream(url, headers, method, itemId, sourceId, session, container, codec, width, height, fps, bitrate, reasons))
    }

    /** A playback report body; [method] is how it is really playing, so Jellyfin's dashboard is honest. */
    fun report(stream: JellyfinStream, positionMs: Long, paused: Boolean): String = JSONObject()
        .put("ItemId", stream.itemId).put("MediaSourceId", stream.mediaSourceId).put("PlaySessionId", stream.playSessionId ?: JSONObject.NULL)
        .put("PositionTicks", positionMs.coerceAtLeast(0) * 10_000L).put("IsPaused", paused).put("CanSeek", true)
        .put("PlayMethod", when (stream.method) { PlayMethod.DIRECT_PLAY -> "DirectPlay"; PlayMethod.DIRECT_STREAM -> "DirectStream"; PlayMethod.TRANSCODE -> "Transcode" })
        .toString()
}

/**
 * The Jellyfin library set aside for VR videos, as a provider: what has been downloaded, playable from the server.
 * Jellyfin has no field for 180/360, so the format comes from the download service's record (provider metadata and what
 * was found in the file), then from the file name, then from the viewer.
 */
class JellyfinVrProvider(
    private val jellyfin: JellyfinGateway,
    private val libraryName: () -> String,
    private val formatOf: (itemId: String) -> VideoFormat? = { null }
) : VrProvider {
    override val id = "jellyfin"
    override val name = "My VR library"
    override val capabilities = setOf(Capability.BROWSE, Capability.SEARCH, Capability.METADATA, Capability.STREAM, Capability.DIAGNOSTICS)
    override val limitations = "Videos already on your server, in the Jellyfin library named \"${libraryName()}\"."

    @Volatile private var libraryId: String? = null

    /** The id of the VR library, or null when this user cannot see a library with that name. */
    fun libraryId(force: Boolean = false): String? {
        if (!force) libraryId?.let { return it }
        val uid = jellyfin.userId ?: return null
        val json = jellyfin.call("GET", "/Users/${enc(uid)}/Views") ?: return null
        val items = try { JSONObject(json).optJSONArray("Items") } catch (_: Exception) { null } ?: return null
        val want = libraryName().trim()
        return (0 until items.length()).mapNotNull { items.optJSONObject(it) }.firstOrNull { it.optString("Name").equals(want, ignoreCase = true) }
            ?.optString("Id")?.also { libraryId = it }
    }

    private fun items(extra: String): List<Experience> {
        val uid = jellyfin.userId ?: return emptyList()
        val lib = libraryId() ?: return emptyList()
        val json = jellyfin.call("GET", "/Users/${enc(uid)}/Items?ParentId=${enc(lib)}&Recursive=true&IncludeItemTypes=Video,Movie" +
            "&Fields=Path,Overview,MediaSources,DateCreated,Tags,Genres,ProviderIds,Studios,PremiereDate&EnableUserData=true$extra") ?: return emptyList()
        return parseItems(json, jellyfin.base, formatOf)
    }

    override fun browse(section: String?, cursor: String?): CatalogPage {
        val start = cursor?.toIntOrNull() ?: 0
        val page = items("&SortBy=DateCreated&SortOrder=Descending&StartIndex=$start&Limit=$PAGE")
        return CatalogPage(page, if (page.size == PAGE) (start + PAGE).toString() else null)
    }

    override fun search(query: String, cursor: String?) =
        CatalogPage(if (query.isBlank()) emptyList() else items("&SearchTerm=${enc(query.trim())}&Limit=60"))

    /** What this user played lately in the VR library, most recent first. */
    fun recentlyWatched(): List<Experience> = items("&SortBy=DatePlayed&SortOrder=Descending&Filters=IsPlayed&Limit=30")

    fun inProgress(): List<Experience> = items("&Filters=IsResumable&SortBy=DatePlayed&SortOrder=Descending&Limit=30")

    override fun details(contentId: String): Experience? {
        val uid = jellyfin.userId ?: return null
        val json = jellyfin.call("GET", "/Users/${enc(uid)}/Items/${enc(contentId)}") ?: return null
        return try { parseItem(JSONObject(json), jellyfin.base, formatOf) } catch (_: Exception) { null }
    }

    override fun health(): ProviderHealth {
        if (jellyfin.userId == null) return ProviderHealth(false, "Sign in to Jellyfin first")
        return if (libraryId(force = true) != null) ProviderHealth(true, "Library \"${libraryName()}\" found")
        else ProviderHealth(false, "No library called \"${libraryName()}\" for this user")
    }

    companion object {
        private const val PAGE = 60
        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

        fun parseItems(json: String, base: String, formatOf: (String) -> VideoFormat? = { null }): List<Experience> = try {
            val a = JSONObject(json).optJSONArray("Items") ?: JSONArray()
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull { parseItem(it, base, formatOf) }
        } catch (_: Exception) { emptyList() }

        fun parseItem(o: JSONObject, base: String, formatOf: (String) -> VideoFormat? = { null }): Experience? {
            val id = o.optString("Id").ifBlank { return null }
            val source = o.optJSONArray("MediaSources")?.optJSONObject(0)
            val video = source?.optJSONArray("MediaStreams")?.let { s -> (0 until s.length()).mapNotNull { s.optJSONObject(it) }.firstOrNull { it.optString("Type") == "Video" } }
            val audio = source?.optJSONArray("MediaStreams")?.let { s -> (0 until s.length()).mapNotNull { s.optJSONObject(it) }.firstOrNull { it.optString("Type") == "Audio" } }
            val path = o.optString("Path").ifBlank { null } ?: source?.optString("Path")?.ifBlank { null }
            val stereo3d = FormatResolver.fromJellyfin3d(o.optString("Video3DFormat").ifBlank { null })
            val format = FormatResolver.resolve(sidecar = formatOf(id), fileName = path)
                ?: stereo3d?.let { VideoFormat(Projection.FLAT, it, source = FormatSource.EMBEDDED) }
            val width = video?.optInt("Width", 0)?.takeIf { it > 0 }
            val height = video?.optInt("Height", 0)?.takeIf { it > 0 }
            val variant = QualityVariant(
                label = listOfNotNull(QualityVariant.resolutionLabel(width, height), video?.optString("Codec")?.uppercase()?.ifBlank { null }).joinToString(" ").ifBlank { "Library copy" },
                width = width, height = height,
                fps = video?.optDouble("RealFrameRate")?.takeIf { !it.isNaN() && it > 0 },
                codec = video?.optString("Codec")?.ifBlank { null },
                bitrateKbps = (source?.optLong("Bitrate", 0) ?: 0L).div(1000).toInt().takeIf { it > 0 },
                sizeBytes = source?.optLong("Size", 0)?.takeIf { it > 0 },
                container = source?.optString("Container")?.ifBlank { null },
                streamable = true, downloadable = false, ref = "jellyfin"
            )
            val tags = (jsonStrings(o.optJSONArray("Tags")) + jsonStrings(o.optJSONArray("Genres"))).distinct()
            val ticks = o.optLong("RunTimeTicks", 0)
            return Experience(
                providerId = "jellyfin", contentId = id, title = o.optString("Name"),
                description = o.optString("Overview").ifBlank { null },
                creator = o.optJSONArray("Studios")?.optJSONObject(0)?.optString("Name")?.ifBlank { null },
                artworkUrl = if (o.optJSONObject("ImageTags")?.has("Primary") == true) "$base/Items/${enc(id)}/Images/Primary?maxHeight=480&quality=90" else null,
                backdropUrl = if ((o.optJSONArray("BackdropImageTags")?.length() ?: 0) > 0) "$base/Items/${enc(id)}/Images/Backdrop?maxWidth=1920&quality=85" else null,
                tags = tags, durationSec = (ticks / 10_000_000L).toInt().takeIf { it > 0 },
                published = o.optString("PremiereDate").take(10).ifBlank { null },
                format = format, variants = listOf(variant),
                audio = audio?.let { listOfNotNull(it.optString("Codec").uppercase().ifBlank { null }, it.optInt("Channels", 0).takeIf { c -> c > 0 }?.let { c -> "${c}ch" }).joinToString(" ") },
                access = AccessRequirement.FREE, acquisitionAllowed = false,
                jellyfinItemId = id, acquisition = AcquisitionStatus.AVAILABLE,
                section = "My VR library"
            )
        }

        private fun jsonStrings(a: JSONArray?) = a?.let { (0 until it.length()).mapNotNull { i -> it.optString(i).ifBlank { null } } }.orEmpty()
    }
}
