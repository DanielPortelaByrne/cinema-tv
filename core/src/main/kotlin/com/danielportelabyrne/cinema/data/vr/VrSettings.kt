package com.danielportelabyrne.cinema.data.vr

import com.danielportelabyrne.cinema.data.settings.CinemaSettings
import com.danielportelabyrne.cinema.data.settings.Integration
import com.danielportelabyrne.cinema.platform.Platform
import org.json.JSONArray
import org.json.JSONObject

/** The largest picture to pick when a provider offers several. */
enum class QualityPreference(val label: String, val maxHeight: Int?) {
    BEST_COMPATIBLE("Highest that plays here", null),
    UP_TO_6K("Up to 6K", 3072),
    UP_TO_4K("Up to 4K", 2160),
    SMALLEST("Smallest", 0);

    companion object { fun of(s: String?) = entries.firstOrNull { it.name == s } ?: BEST_COMPATIBLE }
}

/** Which releases the headset app offers: published builds only, or also test builds. */
enum class ReleaseChannel(val label: String) { STABLE("Stable"), EXPERIMENTAL("Experimental") }

/**
 * VR Experiences' own settings: which providers, where the download service is, what quality, which Jellyfin library.
 * Tokens and passwords go to the SecretStore. Whether the whole feature is on is [Integration.VR_EXPERIENCES]; while it
 * is off nothing here is read and no provider is asked anything.
 */
class VrSettings(private val platform: Platform) {
    private val prefs = platform.preferences("vr_settings")
    private val secrets = platform.secretStore()

    var enabled: Boolean
        get() = CinemaSettings(platform).isOn(Integration.VR_EXPERIENCES)
        set(v) = CinemaSettings(platform).setOn(Integration.VR_EXPERIENCES, v)

    /** The VR download service, for example http://192.168.1.20:5058. Null until set. */
    var acquisitionUrl: String?
        get() = prefs.getString("acquisition_url", null)?.takeIf { it.isNotBlank() }
        set(v) { prefs.edit().putString("acquisition_url", CinemaSettings.cleanUrl(v)).apply() }

    var acquisitionToken: String?
        get() = secrets.get("vr_acquisition_token")?.takeIf { it.isNotBlank() }
        set(v) = secrets.put("vr_acquisition_token", v)

    /** The Jellyfin library downloads land in. */
    var libraryName: String
        get() = prefs.getString("library_name", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_LIBRARY
        set(v) { prefs.edit().putString("library_name", v.trim().ifBlank { DEFAULT_LIBRARY }).apply() }

    var quality: QualityPreference
        get() = QualityPreference.of(prefs.getString("quality", null))
        set(v) { prefs.edit().putString("quality", v.name).apply() }

    /** Space the server must keep free after a download, in GB. The service refuses a download that would go below it. */
    var reserveGb: Int
        get() = prefs.getInt("reserve_gb", 50)
        set(v) { prefs.edit().putInt("reserve_gb", v.coerceIn(0, 2000)).apply() }

    /** Whether the headset may ask Jellyfin to re-encode video (slow on a Steam Deck). Off by default. */
    var allowServerTranscode: Boolean
        get() = prefs.getBoolean("allow_transcode", false)
        set(v) { prefs.edit().putBoolean("allow_transcode", v).apply() }

    /** Providers switched off, by id. */
    var disabledProviders: Set<String>
        get() = prefs.getString("disabled_providers", null)?.split(',')?.filter { it.isNotBlank() }?.toSet().orEmpty()
        set(v) { prefs.edit().putString("disabled_providers", v.joinToString(",")).apply() }

    fun providerOn(id: String) = id !in disabledProviders
    fun setProviderOn(id: String, on: Boolean) { disabledProviders = if (on) disabledProviders - id else disabledProviders + id }

    var deoVrSources: List<DeoVrSource>
        get() = try {
            val a = JSONArray(prefs.getString("deovr_sources", null) ?: "[]")
            (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let { o -> DeoVrSource.fromJson(o) } }
        } catch (_: Exception) { emptyList() }
        set(v) { prefs.edit().putString("deovr_sources", JSONArray().apply { v.forEach { put(it.toJson()) } }.toString()).apply() }

    fun addDeoVrSource(source: DeoVrSource, password: String?) {
        deoVrSources = deoVrSources.filterNot { it.catalogUrl == source.catalogUrl } + source
        secrets.put(passwordKey(source), password?.takeIf { it.isNotEmpty() })
    }

    fun removeDeoVrSource(source: DeoVrSource) {
        deoVrSources = deoVrSources.filterNot { it.catalogUrl == source.catalogUrl }
        secrets.put(passwordKey(source), null)
    }

    fun deoVrPassword(source: DeoVrSource): String? = secrets.get(passwordKey(source))
    private fun passwordKey(s: DeoVrSource) = "vr_deovr_pw_" + DeoVrProvider.shortHash(s.catalogUrl)

    var autoUpdateCheck: Boolean
        get() = prefs.getBoolean("auto_update", true)
        set(v) { prefs.edit().putBoolean("auto_update", v).apply() }

    var releaseChannel: ReleaseChannel
        get() = ReleaseChannel.entries.firstOrNull { it.name == prefs.getString("channel", null) } ?: ReleaseChannel.STABLE
        set(v) { prefs.edit().putString("channel", v.name).apply() }

    fun acquisitionClient(http: VrHttp = VrHttp.DEFAULT): VrAcquisitionClient? = acquisitionUrl?.let { VrAcquisitionClient(it, acquisitionToken, http) }

    /** Every provider set up, switched on or not. */
    fun providers(jellyfin: JellyfinGateway?, http: VrHttp = VrHttp.DEFAULT, formatOf: (String) -> VideoFormat? = { null }): List<VrProvider> = buildList {
        if (jellyfin != null) add(JellyfinVrProvider(jellyfin, { libraryName }, formatOf))
        deoVrSources.forEach { s -> add(DeoVrProvider(s, http, { deoVrPassword(s) })) }
        add(CustomLinksProvider(secrets))
    }

    companion object {
        const val DEFAULT_LIBRARY = "VR Experiences"
    }
}

/**
 * What one viewer did with VR experiences on this device: favourites, what they watched and where they left off, and
 * the playback formats they picked by hand. Per person, like the rest of Cinema's personal lists.
 */
class VrLocalState(platform: Platform, private val scope: String, private val clock: () -> Long = System::currentTimeMillis) {
    private val prefs = platform.preferences("vr_personal")
    private fun key(name: String) = "$scope|$name"

    private fun readList(name: String): JSONArray = try { JSONArray(prefs.getString(key(name), null) ?: "[]") } catch (_: Exception) { JSONArray() }
    private fun writeList(name: String, a: JSONArray) { prefs.edit().putString(key(name), a.toString()).apply() }

    /** A light copy of an experience, so Favourites and Recently watched show even when its provider is unreachable. */
    private fun snapshot(e: Experience) = JSONObject().put("id", e.id).put("provider", e.providerId).put("content", e.contentId)
        .put("title", e.title).put("art", e.artworkUrl ?: JSONObject.NULL).put("duration", e.durationSec ?: JSONObject.NULL)
        .put("format", e.format?.let { CustomLinksProvider.formatToJson(it) } ?: JSONObject.NULL)
        .put("tags", JSONArray(e.tags)).put("jellyfin", e.jellyfinItemId ?: JSONObject.NULL)

    private fun fromSnapshot(o: JSONObject) = Experience(
        providerId = o.optString("provider"), contentId = o.optString("content"), title = o.optString("title"),
        artworkUrl = o.optString("art").takeIf { it.startsWith("http") }, durationSec = o.optInt("duration", 0).takeIf { it > 0 },
        format = CustomLinksProvider.formatFromJson(o.optJSONObject("format")),
        tags = o.optJSONArray("tags")?.let { t -> (0 until t.length()).map { t.getString(it) } }.orEmpty(),
        jellyfinItemId = o.optString("jellyfin").takeIf { it.isNotBlank() && it != "null" })

    fun favourites(): List<Experience> = readList("favourites").let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { fromSnapshot(it) } }
    fun isFavourite(id: String) = favourites().any { it.id == id }

    /** Adds or removes; returns whether it is a favourite now. */
    fun toggleFavourite(e: Experience): Boolean {
        val now = favourites().filterNot { it.id == e.id }
        val add = now.size == favourites().size
        val a = JSONArray()
        if (add) a.put(snapshot(e))
        now.forEach { a.put(snapshot(it)) }
        writeList("favourites", a)
        return add
    }

    /** Notes that [e] was played up to [positionMs] of [durationMs]. Most recent first, at most 50. */
    fun recordWatch(e: Experience, positionMs: Long, durationMs: Long?) {
        val a = JSONArray().put(snapshot(e).put("pos", positionMs).put("len", durationMs ?: JSONObject.NULL).put("at", clock()))
        val old = readList("watched")
        for (i in 0 until old.length()) { val o = old.optJSONObject(i) ?: continue; if (o.optString("id") != e.id && a.length() < 50) a.put(o) }
        writeList("watched", a)
    }

    fun recentlyWatched(): List<Experience> = readList("watched").let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { fromSnapshot(it) } }

    /** Where to resume [id]: null near the start or the end. */
    fun resumeMs(id: String): Long? {
        val a = readList("watched")
        val o = (0 until a.length()).mapNotNull { a.optJSONObject(it) }.firstOrNull { it.optString("id") == id } ?: return null
        val pos = o.optLong("pos"); val len = o.optLong("len", 0)
        return pos.takeIf { it > 30_000 && (len <= 0 || pos < len - 60_000) }
    }

    fun override(id: String): FormatOverride? {
        val o = try { JSONObject(prefs.getString(key("override|$id"), null) ?: return null) } catch (_: Exception) { return null }
        return FormatOverride(
            Projection.entries.firstOrNull { it.name == o.optString("projection") },
            StereoLayout.entries.firstOrNull { it.name == o.optString("stereo") },
            o.optInt("fov", 0).takeIf { it > 0 }, if (o.has("swap")) o.optBoolean("swap") else null,
            o.optDouble("zoom").takeIf { !it.isNaN() }?.toFloat())
    }

    fun setOverride(id: String, o: FormatOverride?) {
        val k = key("override|$id")
        if (o == null) { prefs.edit().remove(k).apply(); return }
        val j = JSONObject()
        o.projection?.let { j.put("projection", it.name) }; o.stereo?.let { j.put("stereo", it.name) }
        o.fovDegrees?.let { j.put("fov", it) }; o.swapEyes?.let { j.put("swap", it) }; o.zoom?.let { j.put("zoom", it.toDouble()) }
        prefs.edit().putString(k, j.toString()).apply()
    }
}
