package com.danielportelabyrne.cinema.data.vr

import org.json.JSONObject
import java.net.URLEncoder

/** How the server gets a copy. */
enum class AcquisitionStrategy(val wire: String, val label: String) {
    HTTP("http", "Direct download"),
    TORRENT("torrent", "Torrent"),
    SERVER_PATH("path", "Import from the server"),
    LINK("link", "Imported link"),
    MANUAL("manual", "Needs you to get the file");

    companion object { fun of(s: String?) = entries.firstOrNull { it.wire == s } ?: MANUAL }
}

/**
 * One entry in the server's VR download queue, as the server reports it. It never carries the source address; only
 * the host it came from ([sourceHost]), so a list of downloads is safe to show and to log.
 */
data class Acquisition(
    val id: String,
    val experienceId: String,
    val title: String,
    val status: AcquisitionStatus,
    val strategy: AcquisitionStrategy,
    val progress: Double?,
    val bytesDone: Long,
    val bytesTotal: Long?,
    val speedBps: Long?,
    val etaSec: Long?,
    val error: String?,
    val quality: String?,
    val format: VideoFormat?,
    val jellyfinItemId: String?,
    val sourceHost: String?,
    val updatedMs: Long,
    val canPause: Boolean,
    val probe: MediaProbe? = null
) {
    companion object {
        fun fromJson(o: JSONObject): Acquisition = Acquisition(
            id = o.optString("id"),
            experienceId = o.optString("experience_id"),
            title = o.optString("title"),
            status = AcquisitionStatus.of(o.optString("status")),
            strategy = AcquisitionStrategy.of(o.optString("strategy")),
            progress = o.optDouble("progress").takeIf { !it.isNaN() },
            bytesDone = o.optLong("bytes_done"),
            bytesTotal = o.optLong("bytes_total", 0).takeIf { it > 0 },
            speedBps = o.optLong("speed_bps", -1).takeIf { it >= 0 },
            etaSec = o.optLong("eta_sec", -1).takeIf { it >= 0 },
            error = o.optString("error").ifBlank { null },
            quality = o.optString("quality").ifBlank { null },
            format = CustomLinksProvider.formatFromJson(o.optJSONObject("format")),
            jellyfinItemId = o.optString("jellyfin_item_id").ifBlank { null },
            sourceHost = o.optString("source_host").ifBlank { null },
            updatedMs = (o.optDouble("updated_at", 0.0) * 1000).toLong(),
            canPause = o.optBoolean("can_pause"),
            probe = o.optJSONObject("probe")?.let { MediaProbe.fromJson(it) }
        )
    }
}

/** How one playback went on a headset: measured, not guessed. */
data class CompatReport(val experienceId: String, val quality: String?, val decoder: String, val playedWell: Boolean,
                        val droppedFrames: Int, val renderedFrames: Int, val note: String? = null) {
    fun toJson(): String = JSONObject().put("experience_id", experienceId).put("quality", quality ?: JSONObject.NULL).put("decoder", decoder)
        .put("ok", playedWell).put("dropped_frames", droppedFrames)
        .put("note", listOfNotNull("$droppedFrames of $renderedFrames frames dropped", note).joinToString("; ")).toString()
}

/** What ffprobe found in a downloaded file. */
data class MediaProbe(val codec: String?, val profile: String?, val width: Int?, val height: Int?, val fps: Double?, val bitrateKbps: Int?,
                      val durationSec: Int?, val container: String?, val audio: String?, val sizeBytes: Long?) {
    companion object {
        fun fromJson(o: JSONObject) = MediaProbe(
            o.optString("codec").ifBlank { null }, o.optString("profile").ifBlank { null },
            o.optInt("width", 0).takeIf { it > 0 }, o.optInt("height", 0).takeIf { it > 0 },
            o.optDouble("fps").takeIf { !it.isNaN() && it > 0 }, o.optInt("bitrate_kbps", 0).takeIf { it > 0 },
            o.optInt("duration_sec", 0).takeIf { it > 0 }, o.optString("container").ifBlank { null },
            o.optString("audio").ifBlank { null }, o.optLong("size_bytes", 0).takeIf { it > 0 })
    }
}

/** The server's disk: free and total bytes where VR videos go, and how much the VR library holds. */
data class VrStorage(val freeBytes: Long, val totalBytes: Long, val libraryBytes: Long, val libraryCount: Int)

/** What the server reported about itself. */
data class AcquisitionHealth(val ok: Boolean, val message: String, val storage: VrStorage?, val torrentClient: String?, val jellyfinLibrary: Boolean)

/** A request to keep a copy. [source] is the address, magnet or server path; it goes to the server once and is not kept here. */
class AcquisitionRequest(
    val experience: Experience,
    val strategy: AcquisitionStrategy,
    val source: String?,
    val quality: String?,
    val expectedSizeBytes: Long? = null,
    val sha256: String? = null
) {
    fun toJson(): String = JSONObject()
        .put("experience_id", experience.id).put("provider_id", experience.providerId).put("content_id", experience.contentId)
        .put("title", experience.title).put("strategy", strategy.wire)
        .put("source", source ?: JSONObject.NULL).put("quality", quality ?: JSONObject.NULL)
        .put("expected_size", expectedSizeBytes ?: experience.estimatedSizeBytes ?: JSONObject.NULL)
        .put("sha256", sha256 ?: JSONObject.NULL)
        .put("format", experience.format?.let { CustomLinksProvider.formatToJson(it) } ?: JSONObject.NULL)
        .put("metadata", JSONObject()
            .put("description", experience.description ?: JSONObject.NULL).put("creator", experience.creator ?: JSONObject.NULL)
            .put("source_page", experience.sourcePage ?: JSONObject.NULL).put("artwork", experience.artworkUrl ?: JSONObject.NULL)
            .put("tags", org.json.JSONArray(experience.tags)).put("published", experience.published ?: JSONObject.NULL)
            .put("duration_sec", experience.durationSec ?: JSONObject.NULL).put("provider", experience.providerId))
        .toString()

    override fun toString() = "AcquisitionRequest(${experience.id}, ${strategy.wire})"
}

/**
 * Cinema's side of the VR acquisition service (server/vr-acquisition, running beside Jellyfin). Downloads happen there,
 * so they carry on with the TV or headset off, and both apps see the same queue. Every call blocks and none throw.
 * The service's token goes in a header, never in an address.
 */
class VrAcquisitionClient(baseUrl: String, private val token: String?, private val http: VrHttp = VrHttp.DEFAULT) {
    val base = baseUrl.trim().trimEnd('/').let { if (it.startsWith("http")) it else "http://$it" }
    private fun headers() = buildMap { put("Accept", "application/json"); token?.let { put("Authorization", "Bearer $it") } }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** The answer, or the reason in plain words. */
    sealed class Outcome<out T> {
        data class Ok<T>(val value: T) : Outcome<T>()
        data class Failed(val reason: String, val code: Int = 0) : Outcome<Nothing>()
    }

    private fun call(method: String, path: String, body: String? = null): Outcome<JSONObject> {
        val reply = http.request(method, base + path, headers() + (if (body != null) mapOf("Content-Type" to "application/json") else emptyMap()), body)
        if (reply.code == 0) return Outcome.Failed("Couldn't reach the VR download service")
        if (reply.code == 401 || reply.code == 403) return Outcome.Failed("The VR download service refused the token", reply.code)
        val o = try { JSONObject(reply.body.ifBlank { "{}" }) } catch (_: Exception) { return Outcome.Failed("The VR download service gave an unexpected answer", reply.code) }
        return if (reply.ok || reply.code == 409) Outcome.Ok(o) else Outcome.Failed(o.optString("error").ifBlank { "The VR download service answered ${reply.code}" }, reply.code)
    }

    fun health(): AcquisitionHealth {
        val reply = http.get("$base/health", headers())
        if (reply.code == 0) return AcquisitionHealth(false, "Couldn't reach ${redactUrl(base)}", null, null, false)
        val o = try { JSONObject(reply.body) } catch (_: Exception) { return AcquisitionHealth(false, "Not the VR download service", null, null, false) }
        val storage = o.optJSONObject("storage")?.let { VrStorage(it.optLong("free_bytes"), it.optLong("total_bytes"), it.optLong("library_bytes"), it.optInt("library_count")) }
        return AcquisitionHealth(o.optBoolean("ok"), o.optString("message").ifBlank { if (o.optBoolean("ok")) "Ready" else "Not ready" }, storage,
            o.optString("torrent_client").ifBlank { null }, o.optBoolean("jellyfin_library"))
    }

    fun list(): Outcome<List<Acquisition>> = when (val r = call("GET", "/v1/acquisitions")) {
        is Outcome.Ok -> Outcome.Ok(r.value.optJSONArray("items")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { Acquisition.fromJson(it) } }.orEmpty())
        is Outcome.Failed -> r
    }

    /** Queues a copy. A copy already queued or kept for the same experience is returned instead of a second one. */
    fun request(req: AcquisitionRequest): Outcome<Acquisition> = item(call("POST", "/v1/acquisitions", req.toJson()))

    fun pause(id: String) = item(call("POST", "/v1/acquisitions/${enc(id)}/pause", "{}"))
    fun resume(id: String) = item(call("POST", "/v1/acquisitions/${enc(id)}/resume", "{}"))
    fun cancel(id: String) = item(call("POST", "/v1/acquisitions/${enc(id)}/cancel", "{}"))

    /** Tries again; [freshSource] replaces a link that expired. */
    fun retry(id: String, freshSource: String? = null) =
        item(call("POST", "/v1/acquisitions/${enc(id)}/retry", JSONObject().put("source", freshSource ?: JSONObject.NULL).toString()))

    /**
     * Removes the entry; with [deleteFile] also the video from the server's disk and Jellyfin. The server only deletes a
     * file when [confirmTitle] matches the entry's title, so a stray call cannot delete anything.
     */
    fun remove(id: String, deleteFile: Boolean, confirmTitle: String?): Outcome<JSONObject> =
        call("DELETE", "/v1/acquisitions/${enc(id)}?delete_file=$deleteFile" + (confirmTitle?.let { "&confirm=" + enc(it) } ?: ""))

    /** Asks for a smaller HEVC copy beside the original ([maxHeight] 1440, 2048 or 2880), made once at low priority. */
    fun rendition(id: String, maxHeight: Int) = call("POST", "/v1/acquisitions/${enc(id)}/rendition", JSONObject().put("max_height", maxHeight).toString())

    /** Tells the server how playback went on this headset, so the TV can say "played well on the Quest". */
    fun reportCompat(report: CompatReport) = call("POST", "/v1/compat", report.toJson())

    private fun item(r: Outcome<JSONObject>): Outcome<Acquisition> = when (r) {
        is Outcome.Ok -> (r.value.optJSONObject("item") ?: r.value).let { if (it.has("id")) Outcome.Ok(Acquisition.fromJson(it)) else Outcome.Failed(r.value.optString("error").ifBlank { "No answer" }) }
        is Outcome.Failed -> r
    }
}
