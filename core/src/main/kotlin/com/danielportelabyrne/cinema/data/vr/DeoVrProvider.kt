package com.danielportelabyrne.cinema.data.vr

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * A website's catalogue published in the DeoVR JSON format (deovr.com/documentation): a scene list ("scenes", each a
 * named tab with a "list" of videos) and, for each video, a JSON file with its encodings, projection and stereo mode.
 *
 * This is a format sites publish about their own videos. It is not a door into DeoVR's hosted catalogue, and Cinema
 * does not treat it as one: the owner adds the address of a site they use. Sign-in follows the spec: the scene list or
 * video JSON is requested with POST and the fields "login" and "password". Media addresses are fetched again when
 * playing or downloading, so none is kept in the catalogue.
 *
 * Downloads are offered only when the owner said this site allows keeping copies ([downloadsAllowed]); DeoVR's format
 * has no field that grants it.
 */
class DeoVrProvider(
    val source: DeoVrSource,
    private val http: VrHttp = VrHttp.DEFAULT,
    private val password: () -> String? = { null },
    private val clock: () -> Long = System::currentTimeMillis
) : VrProvider {
    override val id: String = "deovr-" + shortHash(source.catalogUrl)
    override val name: String = source.name
    override val capabilities: Set<Capability> = buildSet {
        addAll(listOf(Capability.BROWSE, Capability.CATEGORIES, Capability.SEARCH, Capability.METADATA, Capability.STREAM, Capability.PREVIEW, Capability.DIAGNOSTICS))
        if (source.login != null) { add(Capability.AUTHENTICATION); add(Capability.ENTITLEMENT) }
        if (source.downloadsAllowed) add(Capability.DOWNLOAD)
    }
    override val limitations: String get() =
        "DeoVR-format catalogue from ${host(source.catalogUrl)}. No popularity data, so it adds nothing to Trending." +
            if (source.downloadsAllowed) " Downloads on: you said this site lets you keep copies." else " Streaming only; switch downloads on only if the site allows it."

    private class Listed(val experience: Experience, val videoUrl: String)

    @Volatile private var listing: List<Listed>? = null
    @Volatile private var listedAt = 0L
    @Volatile private var authorized: String? = null
    private val detailCache = ConcurrentHashMap<String, Pair<Long, JSONObject>>()

    private fun fetch(url: String): HttpReply {
        val login = source.login
        val pass = password()
        return if (login != null && pass != null) {
            val form = "login=" + URLEncoder.encode(login, "UTF-8") + "&password=" + URLEncoder.encode(pass, "UTF-8")
            http.request("POST", url, mapOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json"), form)
        } else http.get(url, mapOf("Accept" to "application/json"))
    }

    private fun load(force: Boolean = false): List<Listed> {
        listing?.takeIf { !force && clock() - listedAt < CACHE_MS }?.let { return it }
        val reply = fetch(source.catalogUrl)
        if (!reply.ok) return listing.orEmpty()
        val parsed = parseSceneList(reply.body) ?: return listing.orEmpty()
        authorized = parsed.second
        val rank = HashMap<String, Int>()
        val out = ArrayList<Listed>()
        for ((section, entries) in parsed.first) for (e in entries) {
            val contentId = shortHash(e.videoUrl)
            if (out.any { it.experience.contentId == contentId }) continue   // the same video on two tabs
            val r = rank.merge(section, 1, Int::plus)!!
            out += Listed(Experience(
                providerId = id, contentId = contentId, title = e.title, artworkUrl = e.thumbnail,
                durationSec = e.lengthSec, tags = listOf(section), section = section, providerRank = r,
                sourcePage = null, access = AccessRequirement.UNKNOWN
            ), e.videoUrl)
        }
        listing = out; listedAt = clock()
        return out
    }

    override fun sections(): List<String> = load().mapNotNull { it.experience.section }.distinct()

    override fun browse(section: String?, cursor: String?): CatalogPage =
        CatalogPage(load().map { it.experience }.filter { section == null || it.section == section })

    override fun search(query: String, cursor: String?): CatalogPage {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return CatalogPage(emptyList())
        return CatalogPage(load().map { it.experience }.filter { e -> e.title.lowercase().contains(q) || e.tags.any { it.lowercase().contains(q) } })
    }

    private fun videoJson(contentId: String): Pair<Listed, JSONObject>? {
        val listed = load().firstOrNull { it.experience.contentId == contentId } ?: return null
        detailCache[contentId]?.takeIf { clock() - it.first < CACHE_MS }?.let { return listed to it.second }
        val reply = fetch(listed.videoUrl)
        if (!reply.ok) return null
        val o = try { JSONObject(reply.body) } catch (_: Exception) { return null }
        detailCache[contentId] = clock() to o
        return listed to o
    }

    override fun details(contentId: String): Experience? {
        val (listed, o) = videoJson(contentId) ?: return null
        return parseVideo(o, listed.experience, source.downloadsAllowed)
    }

    override fun resolve(experience: Experience, kind: ResolveKind, variant: QualityVariant?): ResolvedMedia? {
        if (kind == ResolveKind.DOWNLOAD && !source.downloadsAllowed) return null
        val (_, o) = videoJson(experience.contentId) ?: return null
        if (kind == ResolveKind.PREVIEW) {
            val preview = o.optString("videoPreview").takeIf { it.startsWith("http") } ?: return null
            return ResolvedMedia(preview, format = experience.format)
        }
        if (o.has("fullAccess") && !o.optBoolean("fullAccess", true)) return null
        val sources = mediaSources(o)
        val pick = (variant?.let { v -> sources.firstOrNull { it.first.ref == v.ref } } ?: sources.maxByOrNull { (it.first.height ?: 0) }) ?: return null
        return ResolvedMedia(pick.second, emptyMap(), pick.first, experience.format)
    }

    override fun health(): ProviderHealth {
        val start = clock()
        val reply = fetch(source.catalogUrl)
        val took = clock() - start
        if (reply.code == 0) return ProviderHealth(false, "Couldn't reach ${host(source.catalogUrl)}")
        if (!reply.ok) return ProviderHealth(false, "${host(source.catalogUrl)} answered ${reply.code}", took)
        val parsed = parseSceneList(reply.body) ?: return ProviderHealth(false, "Not a DeoVR catalogue (no \"scenes\")", took)
        val count = parsed.first.sumOf { it.second.size }
        val auth = when (parsed.second) { "1" -> " · signed in"; "-1" -> " · sign-in failed"; "0" -> if (source.login != null) " · not signed in" else ""; else -> "" }
        return ProviderHealth(parsed.second != "-1", "$count videos in ${parsed.first.size} sections$auth", took)
    }

    data class ListEntry(val title: String, val lengthSec: Int?, val thumbnail: String?, val videoUrl: String)

    companion object {
        private const val CACHE_MS = 30 * 60_000L

        fun shortHash(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

        fun host(url: String) = url.substringAfter("://").substringBefore('/').substringBefore('?')

        /** The tabs and their videos, and the "authorized" flag ("1", "0", "-1", or null). Null if it is not a scene list. */
        fun parseSceneList(json: String): Pair<List<Pair<String, List<ListEntry>>>, String?>? {
            val o = try { JSONObject(json) } catch (_: Exception) { return null }
            val scenes = o.optJSONArray("scenes") ?: return null
            val tabs = (0 until scenes.length()).mapNotNull { scenes.optJSONObject(it) }.map { s ->
                val list = s.optJSONArray("list") ?: JSONArray()
                s.optString("name").ifBlank { "Videos" } to (0 until list.length()).mapNotNull { list.optJSONObject(it) }.mapNotNull { v ->
                    val url = v.optString("video_url").takeIf { it.startsWith("http") } ?: return@mapNotNull null
                    val title = v.optString("title").trim().ifBlank { return@mapNotNull null }
                    ListEntry(title, v.optInt("videoLength", 0).takeIf { it > 0 }, v.optString("thumbnailUrl").takeIf { it.startsWith("http") }, url)
                }
            }
            val auth = if (o.has("authorized")) o.opt("authorized")?.toString() else null
            return tabs to auth
        }

        /** Each playable source: a variant (no address in it) and the address itself. */
        fun mediaSources(o: JSONObject): List<Pair<QualityVariant, String>> {
            val out = ArrayList<Pair<QualityVariant, String>>()
            val encodings = o.optJSONArray("encodings") ?: JSONArray()
            for (i in 0 until encodings.length()) {
                val enc = encodings.optJSONObject(i) ?: continue
                val codec = enc.optString("name").ifBlank { null }
                val sources = enc.optJSONArray("videoSources") ?: continue
                for (j in 0 until sources.length()) {
                    val s = sources.optJSONObject(j) ?: continue
                    val url = s.optString("url").takeIf { it.startsWith("http") } ?: continue
                    val res = s.optInt("resolution", 0).takeIf { it > 0 }
                    val h = s.optInt("height", 0).takeIf { it > 0 } ?: res
                    val w = s.optInt("width", 0).takeIf { it > 0 }
                    val label = listOfNotNull(QualityVariant.resolutionLabel(w, h) ?: res?.let { "${it}p" }, codec?.uppercase()).joinToString(" ")
                    out += QualityVariant(label = label, width = w, height = h, codec = codec, container = url.substringBefore('?').substringAfterLast('.', "").lowercase().ifBlank { null },
                        sizeBytes = s.optLong("size", 0).takeIf { it > 0 }, fps = s.optDouble("fps").takeIf { !it.isNaN() && it > 0 },
                        streamable = true, downloadable = true, ref = "$codec|$res|$w") to url
                }
            }
            o.optString("path").takeIf { it.startsWith("http") }?.let { p ->
                out += QualityVariant(label = if (p.contains(".m3u8")) "Adaptive (HLS)" else "Stream", container = if (p.contains(".m3u8")) "hls" else null,
                    streamable = true, downloadable = false, ref = "path") to p
            }
            return out
        }

        /** A video's JSON on top of what its list entry already said. Addresses stay out; only their shape is kept. */
        fun parseVideo(o: JSONObject, listed: Experience, downloadsAllowed: Boolean): Experience {
            val format = FormatResolver.fromDeoVr(o.optString("screenType").ifBlank { null }, o.optString("stereoMode").ifBlank { null },
                if (o.has("is3d")) o.optBoolean("is3d") else null)
            val fullAccess = !o.has("fullAccess") || o.optBoolean("fullAccess", true)
            val variants = mediaSources(o).map { (v, _) -> v.copy(streamable = fullAccess, downloadable = fullAccess && downloadsAllowed && v.downloadable) }
            val tags = LinkedHashSet(listed.tags).apply { addAll(tagsOf(o)) }.toList()
            return listed.copy(
                title = o.optString("title").trim().ifBlank { listed.title },
                description = o.optString("description").trim().ifBlank { null } ?: listed.description,
                creator = o.optString("studio").ifBlank { null } ?: o.optJSONObject("paysite")?.optString("name")?.ifBlank { null },
                artworkUrl = o.optString("thumbnailUrl").takeIf { it.startsWith("http") } ?: listed.artworkUrl,
                durationSec = o.optInt("videoLength", 0).takeIf { it > 0 } ?: listed.durationSec,
                published = o.optString("date").takeIf { Regex("""^\d{4}-\d{2}-\d{2}""").containsMatchIn(it) }?.take(10)
                    ?: o.optLong("date", 0).takeIf { it > 100_000_000L }?.let { java.time.Instant.ofEpochSecond(it).toString().take(10) },
                format = format,
                variants = variants,
                tags = tags,
                categories = ExperienceCategory.fromTags(tags),
                hasPreview = o.optString("videoPreview").startsWith("http"),
                access = if (!fullAccess) AccessRequirement.PURCHASE else listed.access,
                acquisitionAllowed = downloadsAllowed && fullAccess
            )
        }

        /** Tags from the fields sites commonly add: "categories" as strings or {"tag":{"name"}} / {"name"}, and "tags". */
        private fun tagsOf(o: JSONObject): List<String> {
            val out = ArrayList<String>()
            for (field in listOf("categories", "tags")) {
                val a = o.optJSONArray(field) ?: continue
                for (i in 0 until a.length()) when (val v = a.opt(i)) {
                    is String -> out += v
                    is JSONObject -> (v.optJSONObject("tag")?.optString("name") ?: v.optString("name")).takeIf { !it.isNullOrBlank() }?.let { out += it }
                }
            }
            return out.map { it.trim() }.filter { it.isNotEmpty() }
        }
    }
}

/** A DeoVR-format catalogue the owner added: a name, the scene-list address, an optional login (its password is a secret). */
data class DeoVrSource(val name: String, val catalogUrl: String, val login: String? = null, val downloadsAllowed: Boolean = false) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("url", catalogUrl).put("login", login ?: JSONObject.NULL).put("downloads", downloadsAllowed)

    companion object {
        fun fromJson(o: JSONObject): DeoVrSource? {
            val url = o.optString("url").takeIf { it.startsWith("http") } ?: return null
            return DeoVrSource(o.optString("name").ifBlank { DeoVrProvider.host(url) }, url, o.optString("login").takeIf { it.isNotBlank() && it != "null" }, o.optBoolean("downloads"))
        }
    }
}
