package com.danielportelabyrne.cinema.data.vr

import com.danielportelabyrne.cinema.platform.SecretStore
import org.json.JSONArray
import org.json.JSONObject

/** What kind of address the owner pasted. */
enum class LinkKind(val label: String, val streamable: Boolean, val downloadable: Boolean) {
    FILE("Video file", true, true),
    HLS("HLS stream", true, false),
    DASH("DASH stream", true, false),
    TORRENT("Torrent", false, true),
    SERVER_PATH("File on the server", false, true),
    /** YouTube: opened on YouTube only. Its terms forbid taking the stream out of its own player. */
    YOUTUBE("YouTube", false, false),
    UNSUPPORTED("Unsupported", false, false);

    companion object {
        fun of(address: String): LinkKind {
            val a = address.trim()
            val lower = a.lowercase()
            val path = lower.substringBefore('?').substringBefore('#')
            return when {
                lower.startsWith("magnet:?") -> TORRENT
                lower.startsWith("/") -> SERVER_PATH
                !(lower.startsWith("http://") || lower.startsWith("https://")) -> UNSUPPORTED
                Regex("""^https?://([a-z0-9-]+\.)*(youtube\.com|youtu\.be)(/|$)""").containsMatchIn(lower) -> YOUTUBE
                path.endsWith(".torrent") -> TORRENT
                path.endsWith(".m3u8") -> HLS
                path.endsWith(".mpd") -> DASH
                else -> FILE
            }
        }
    }
}

/**
 * A studio that sells or gives away VR videos without a catalogue Cinema may read. Cinema links to its site and accepts
 * the private download links it sends after a purchase or a free promotion; it never scrapes the site or buys anything.
 */
data class Studio(
    val id: String,
    val name: String,
    val homepage: String,
    val hosts: List<String>,
    val tags: List<String>,
    /** What the studio allows, in plain words, for Settings and the import sheet. */
    val policy: String,
    /** A page explaining its free sample, when there is one. */
    val freeSample: String? = null
)

object Studios {
    val XRAVE = Studio(
        "xrave", "X RAVE", "https://xrave180.com/", listOf("xrave180.com"),
        listOf("nightlife", "club", "party", "festival", "VR180"),
        "8K VR180 nightlife, party and festival videos, 18+. 15-second previews play on its own site; full files are bought " +
            "there and sent as private links (start within 7 days, finish within 24 hours). Paste a link here to keep it on " +
            "your server. Its terms forbid re-hosting previews or scraping, so Cinema only links to the site.",
        freeSample = "https://xrave180.com/guide/8k-vr180-sample"
    )
    val SLICE_OF_LIFE = Studio(
        "sliceoflife", "Slice of Life VR", "https://sliceoflifevr.com/", listOf("sliceoflifevr.com"),
        listOf("travel", "city walk", "VR180"),
        "8K VR180 travel and city films for members. Download a file you are entitled to on its site, then paste the link " +
            "or put the file on the server. No public catalogue or feed, so Cinema only links to the site."
    )
    val ALL = listOf(XRAVE, SLICE_OF_LIFE)

    fun forHost(address: String): Studio? {
        val host = address.lowercase().substringAfter("://").substringBefore('/').substringBefore('?')
        return ALL.firstOrNull { s -> s.hosts.any { host == it || host.endsWith(".$it") } }
    }
}

/** One link the owner added to their own collection. Its address is a secret: it can carry a private token. */
data class SavedLink(
    val id: String,
    val title: String,
    val address: String,
    val format: VideoFormat?,
    val studioId: String? = null,
    val tags: List<String> = emptyList(),
    val addedMs: Long = 0L
) {
    val kind: LinkKind get() = LinkKind.of(address)
    override fun toString() = "SavedLink(id=$id, title=$title, kind=$kind)"
}

/**
 * The owner's own links: user-owned or openly licensed files, HLS/DASH streams, authorised torrents and files already
 * on the server. Kept in the [SecretStore] (an address can hold a private token), never in the catalogue: the
 * catalogue entry only says what kind of link it is.
 */
class CustomLinksProvider(private val secrets: SecretStore, private val clock: () -> Long = System::currentTimeMillis) : VrProvider {
    override val id = "links"
    override val name = "My links"
    override val capabilities = setOf(Capability.BROWSE, Capability.SEARCH, Capability.METADATA, Capability.STREAM,
        Capability.DOWNLOAD, Capability.TORRENT, Capability.LINK_IMPORT)
    override val limitations = "Your own links. Files and HLS/DASH streams play directly; files, torrents and server files can be kept " +
        "on the server. YouTube links open on YouTube."

    fun all(): List<SavedLink> = try {
        val a = JSONArray(secrets.get(KEY) ?: "[]")
        (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull { o ->
            SavedLink(o.optString("id"), o.optString("title"), o.optString("address").ifBlank { return@mapNotNull null },
                formatFromJson(o.optJSONObject("format")), o.optString("studio").ifBlank { null },
                o.optJSONArray("tags")?.let { t -> (0 until t.length()).map { t.getString(it) } }.orEmpty(), o.optLong("added"))
        }
    } catch (_: Exception) { emptyList() }

    /** Adds a link, or returns why it cannot be added. The title defaults to the file name. */
    fun add(address: String, title: String?, format: VideoFormat?, tags: List<String> = emptyList()): Result<SavedLink> {
        val a = address.trim()
        val kind = LinkKind.of(a)
        if (kind == LinkKind.UNSUPPORTED) return Result.failure(IllegalArgumentException("Paste an http(s) address, a magnet link or a path on the server"))
        if (all().any { it.address == a }) return Result.failure(IllegalArgumentException("That link is already saved"))
        val name = title?.trim()?.ifBlank { null } ?: a.substringBefore('?').trimEnd('/').substringAfterLast('/').substringBeforeLast('.')
            .replace(Regex("[._]+"), " ").trim().ifBlank { "Untitled" }
        val studio = Studios.forHost(a)
        val link = SavedLink(DeoVrProvider.shortHash(a), name, a, format ?: FormatResolver.fromFileName(a),
            studio?.id, (tags + studio?.tags.orEmpty()).distinct(), clock())
        save(all() + link)
        return Result.success(link)
    }

    fun remove(id: String) = save(all().filterNot { it.id == id })

    fun setFormat(id: String, format: VideoFormat?) = save(all().map { if (it.id == id) it.copy(format = format) else it })

    private fun save(links: List<SavedLink>) {
        val a = JSONArray()
        links.forEach { l ->
            a.put(JSONObject().put("id", l.id).put("title", l.title).put("address", l.address).put("studio", l.studioId ?: "")
                .put("format", l.format?.let { formatToJson(it) } ?: JSONObject.NULL).put("tags", JSONArray(l.tags)).put("added", l.addedMs))
        }
        secrets.put(KEY, if (links.isEmpty()) null else a.toString())
    }

    fun experienceOf(l: SavedLink): Experience {
        val kind = l.kind
        val studio = l.studioId?.let { s -> Studios.ALL.firstOrNull { it.id == s } }
        return Experience(
            providerId = id, contentId = l.id, title = l.title,
            creator = studio?.name,
            sourcePage = when { kind == LinkKind.YOUTUBE -> l.address; studio != null -> studio.homepage; else -> null },
            tags = l.tags, format = l.format,
            variants = listOf(QualityVariant(kind.label, streamable = kind.streamable, downloadable = kind.downloadable, ref = kind.name)),
            access = AccessRequirement.UNKNOWN,
            acquisitionAllowed = kind.downloadable,
            published = null, section = "My links", providerRank = null
        )
    }

    override fun browse(section: String?, cursor: String?) = CatalogPage(all().sortedByDescending { it.addedMs }.map { experienceOf(it) })

    override fun search(query: String, cursor: String?): CatalogPage {
        val q = query.trim().lowercase()
        return CatalogPage(all().filter { q.isNotEmpty() && (it.title.lowercase().contains(q) || it.tags.any { t -> t.lowercase().contains(q) }) }.map { experienceOf(it) })
    }

    override fun details(contentId: String) = all().firstOrNull { it.id == contentId }?.let { experienceOf(it) }

    override fun resolve(experience: Experience, kind: ResolveKind, variant: QualityVariant?): ResolvedMedia? {
        val link = all().firstOrNull { it.id == experience.contentId } ?: return null
        val k = link.kind
        return when (kind) {
            ResolveKind.STREAM, ResolveKind.PREVIEW -> if (k.streamable) ResolvedMedia(link.address, format = link.format) else null
            ResolveKind.DOWNLOAD -> if (k.downloadable) ResolvedMedia(link.address, format = link.format, kind = if (k == LinkKind.TORRENT) "torrent" else if (k == LinkKind.SERVER_PATH) "path" else "http") else null
        }
    }

    companion object {
        private const val KEY = "vr_links"

        fun formatToJson(f: VideoFormat): JSONObject = JSONObject().put("projection", f.projection.name).put("stereo", f.stereo.name)
            .put("fov", f.fovDegrees ?: JSONObject.NULL).put("swap", f.swapEyes).put("source", f.source.name)

        fun formatFromJson(o: JSONObject?): VideoFormat? {
            o ?: return null
            val p = Projection.entries.firstOrNull { it.name == o.optString("projection") } ?: return null
            val s = StereoLayout.entries.firstOrNull { it.name == o.optString("stereo") } ?: StereoLayout.MONO
            return VideoFormat(p, s, o.optInt("fov", 0).takeIf { it > 0 }, o.optBoolean("swap"),
                FormatSource.entries.firstOrNull { it.name == o.optString("source") } ?: FormatSource.UNKNOWN)
        }
    }
}
