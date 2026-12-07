package com.danielportelabyrne.cinema.data.vr

import java.net.HttpURLConnection
import java.net.URL

/** What a provider can do. Each one says which it supports; nothing assumes a provider can do them all. */
enum class Capability {
    SEARCH, BROWSE, CATEGORIES, TRENDING, FEATURED, METADATA,
    PREVIEW, STREAM, DOWNLOAD, TORRENT,
    AUTHENTICATION, ENTITLEMENT, DIAGNOSTICS,
    /** Has no catalogue of its own: the viewer pastes a link they were given (a purchase email, a free promotion). */
    LINK_IMPORT
}

/** One page of a provider's catalogue. [next] is the provider's own cursor for the following page, or null at the end. */
data class CatalogPage(val items: List<Experience>, val next: String? = null)

/** How a provider answered a diagnostics check. */
data class ProviderHealth(val ok: Boolean, val message: String, val latencyMs: Long? = null)

/** What [VrProvider.resolve] is asked for. */
enum class ResolveKind { PREVIEW, STREAM, DOWNLOAD }

/**
 * A playable or downloadable address, resolved on demand and never stored in the catalogue. [headers] can hold a
 * sign-in; [expiresAtMs] is when the provider said it stops working. Its toString hides the address so it never lands in
 * a log by accident.
 */
class ResolvedMedia(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val variant: QualityVariant? = null,
    val format: VideoFormat? = null,
    val expiresAtMs: Long? = null,
    /** "torrent" for a magnet or .torrent the provider authorised, otherwise "http". */
    val kind: String = "http"
) {
    override fun toString() = "ResolvedMedia(kind=$kind, variant=${variant?.label}, expires=$expiresAtMs)"
}

/**
 * A source of VR experiences. A provider implements the [capabilities] it has and leaves the rest at their defaults,
 * which return nothing. Every call blocks and none throw: a provider that cannot be reached answers empty, and
 * [health] says why.
 */
interface VrProvider {
    val id: String
    val name: String
    val capabilities: Set<Capability>
    /** A line for Settings on what this provider can and cannot do. */
    val limitations: String get() = ""

    /** The provider's own sections ("Nightlife", "New"), for browsing. */
    fun sections(): List<String> = emptyList()
    fun browse(section: String? = null, cursor: String? = null): CatalogPage = CatalogPage(emptyList())
    fun search(query: String, cursor: String? = null): CatalogPage = CatalogPage(emptyList())
    fun featured(): List<Experience> = emptyList()
    fun trending(): List<Experience> = emptyList()
    /** Full details for one experience, or null when the provider no longer has it. */
    fun details(contentId: String): Experience? = null
    /** The address to play or download one variant of an experience, or null when the provider does not allow it. */
    fun resolve(experience: Experience, kind: ResolveKind, variant: QualityVariant? = null): ResolvedMedia? = null
    fun health(): ProviderHealth = ProviderHealth(true, "Ready")

    fun supports(c: Capability) = c in capabilities
}

/** An HTTP answer: its status, body and headers (lower-case names). */
data class HttpReply(val code: Int, val body: String, val headers: Map<String, String> = emptyMap()) {
    val ok: Boolean get() = code in 200..299
}

/** How the VR code reaches the network; tests pass a fake. Never throws: a failure is code 0. */
fun interface VrHttp {
    fun request(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply

    fun get(url: String, headers: Map<String, String> = emptyMap()) = request("GET", url, headers, null)

    companion object {
        /** The real network, over HttpURLConnection. Bodies are capped so a wrong address cannot fill memory. */
        val DEFAULT = VrHttp { method, url, headers, body ->
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                c.requestMethod = method; c.connectTimeout = 8_000; c.readTimeout = 15_000; c.instanceFollowRedirects = true
                c.setRequestProperty("User-Agent", "Cinema-VR")
                headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
                if (body != null) {
                    c.doOutput = true
                    if (headers.keys.none { it.equals("Content-Type", true) }) c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toByteArray()) }
                }
                try {
                    val code = c.responseCode
                    val stream = if (code >= 400) c.errorStream else c.inputStream
                    val text = stream?.use { s -> String(s.readNBytes(8 * 1024 * 1024)) }.orEmpty()
                    val h = c.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }.mapValues { it.value.joinToString(",") }
                    HttpReply(code, text, h)
                } finally { c.disconnect() }
            } catch (_: Exception) { HttpReply(0, "") }
        }
    }
}

/** Hides everything after the host in an address, for logs and error messages: private links never leak. */
fun redactUrl(url: String): String = Regex("""^(\w+://[^/?#]+).*""").find(url)?.groupValues?.get(1)?.plus("/…") ?: "…"
