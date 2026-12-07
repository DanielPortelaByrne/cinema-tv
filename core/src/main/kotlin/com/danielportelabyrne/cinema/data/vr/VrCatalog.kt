package com.danielportelabyrne.cinema.data.vr

import com.danielportelabyrne.cinema.platform.Log
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Narrowing a list of experiences. Every field left null matches everything; an unknown value never matches a set filter. */
data class VrFilters(
    val category: ExperienceCategory? = null,
    val providerId: String? = null,
    val minDurationSec: Int? = null,
    val maxDurationSec: Int? = null,
    /** At least this picture height in the largest variant (2160 for 4K-class 180 SBS... see [QualityVariant]). */
    val minWidth: Int? = null,
    val minFps: Double? = null,
    val projection: Projection? = null,
    val stereo: Boolean? = null,
    val cameraMotion: String? = null,
    val comfort: String? = null,
    val free: Boolean? = null,
    val streamable: Boolean? = null,
    val downloadable: Boolean? = null,
    val inLibrary: Boolean? = null,
    val questCompatible: Boolean? = null
) {
    val active: Boolean get() = this != VrFilters()

    fun matches(e: Experience, compatible: (Experience) -> Boolean?): Boolean {
        if (category != null && category !in e.categories) return false
        if (providerId != null && e.providerId != providerId) return false
        if (minDurationSec != null && (e.durationSec ?: return false) < minDurationSec) return false
        if (maxDurationSec != null && (e.durationSec ?: return false) > maxDurationSec) return false
        if (minWidth != null && (e.best?.width ?: e.best?.height?.times(2) ?: return false) < minWidth) return false
        if (minFps != null && (e.maxFps ?: return false) < minFps) return false
        if (projection != null && e.format?.projection != projection) return false
        if (stereo != null && (e.format ?: return false).stereo.stereo != stereo) return false
        if (cameraMotion != null && !cameraMotion.equals(e.cameraMotion, true)) return false
        if (comfort != null && !comfort.equals(e.comfort, true)) return false
        if (free != null) { if (e.access == AccessRequirement.UNKNOWN) return false; if ((e.access == AccessRequirement.FREE || e.access == AccessRequirement.ACCOUNT) != free) return false }
        if (streamable != null && e.streamable != streamable) return false
        if (downloadable != null && e.downloadable != downloadable) return false
        if (inLibrary != null && e.inLibrary != inLibrary) return false
        if (questCompatible != null && compatible(e) != questCompatible) return false
        return true
    }
}

/** One row of the discovery page. */
data class VrShelf(val key: String, val title: String, val items: List<Experience>, val caption: String? = null)

/** The discovery page: the featured experience, its rows, and which providers could not be reached. */
data class VrHome(val featured: Experience?, val featuredFrom: String?, val shelves: List<VrShelf>, val failures: List<String>)

/** Search results across providers, a page at a time, with which providers failed. */
data class VrSearchResult(val items: List<Experience>, val total: Int, val failures: List<String>)

/**
 * Every enabled provider as one catalogue. Providers are asked in parallel with a time limit; one that is slow or down
 * only loses its own rows, and its name goes in [VrHome.failures] for an honest message. The same video seen through two
 * providers (a library copy and its source) is shown once, as the library copy with the source's details.
 */
class VrCatalog(
    private val providers: () -> List<VrProvider>,
    private val local: () -> VrLocalState?,
    private val compatible: (Experience) -> Boolean? = { QuestCompatibility.likely(it) },
    private val pool: ExecutorService = SHARED,
    private val timeoutMs: Long = 12_000
) {
    private fun <T> each(task: (VrProvider) -> T): Pair<List<Pair<VrProvider, T>>, List<String>> {
        val list = providers()
        val futures = list.map { p -> p to pool.submit(Callable { task(p) }) }
        val ok = ArrayList<Pair<VrProvider, T>>(); val failed = ArrayList<String>()
        val deadline = System.currentTimeMillis() + timeoutMs
        for ((p, f) in futures) {
            try { ok += p to f.get((deadline - System.currentTimeMillis()).coerceAtLeast(1), TimeUnit.MILLISECONDS) }
            catch (e: Exception) { f.cancel(true); failed += p.name; Log.w(TAG, "${p.id} failed: ${e.javaClass.simpleName}") }
        }
        return ok to failed
    }

    /** Merges duplicates: the library copy keeps its id and gains the richer provider metadata; otherwise the first wins. */
    fun dedupe(items: List<Experience>): List<Experience> {
        val byKey = LinkedHashMap<String, Experience>()
        val byId = HashSet<String>()
        for (e in items) {
            if (!byId.add(e.id)) continue
            val k = e.dedupeKey
            val seen = byKey[k]
            byKey[k] = when {
                seen == null -> e
                seen.inLibrary && !e.inLibrary -> merge(library = seen, source = e)
                e.inLibrary && !seen.inLibrary -> merge(library = e, source = seen)
                else -> seen
            }
        }
        return byKey.values.toList()
    }

    private fun merge(library: Experience, source: Experience) = library.copy(
        description = library.description ?: source.description, creator = library.creator ?: source.creator,
        sourcePage = library.sourcePage ?: source.sourcePage, artworkUrl = library.artworkUrl ?: source.artworkUrl,
        tags = (library.tags + source.tags).distinct(), categories = library.categories + source.categories,
        published = library.published ?: source.published, format = library.format ?: source.format,
        hasPreview = library.hasPreview || source.hasPreview)

    /** Everything browsable from every provider (first page each), deduplicated, with the providers that failed. */
    fun everything(): Pair<List<Experience>, List<String>> {
        val (pages, failed) = each { it.browse() }
        return dedupe(pages.flatMap { it.second.items }) to failed
    }

    fun home(downloads: List<Acquisition> = emptyList()): VrHome {
        val (featuredLists, f1) = each { if (it.supports(Capability.FEATURED)) it.featured() else emptyList() }
        val (trending, f2) = each { if (it.supports(Capability.TRENDING)) it.trending() else emptyList() }
        val (all, f3) = everything()
        val failures = (f1 + f2 + f3).distinct()
        val state = local()
        val library = all.filter { it.inLibrary }
        val shelves = ArrayList<VrShelf>()
        val watched = state?.recentlyWatched().orEmpty()
        val favourites = state?.favourites().orEmpty()

        val featuredPick = featuredLists.firstNotNullOfOrNull { (p, l) -> l.firstOrNull()?.let { it to p.name } }
            ?: all.filter { !it.inLibrary && it.providerRank == 1 && it.artworkUrl != null }.firstOrNull()?.let { e -> e to (providers().firstOrNull { it.id == e.providerId }?.name ?: "") }
            ?: library.firstOrNull { it.artworkUrl != null }?.let { it to "Your VR library" }

        fun add(key: String, title: String, items: List<Experience>, caption: String? = null) {
            val shown = dedupe(items).filterNot { it.id == featuredPick?.first?.id && key != "library" }
            if (shown.isNotEmpty()) shelves += VrShelf(key, title, shown.take(40), caption)
        }
        add("continue", "Continue watching", watched.filter { state?.resumeMs(it.id) != null })
        add("downloads", "Active downloads", downloads.filter { it.status.active || it.status == AcquisitionStatus.PAUSED }.mapNotNull { d -> all.firstOrNull { it.id == d.experienceId } ?: placeholder(d) })
        add("trending", "Trending", trending.flatMap { it.second }, "As the providers rank them")
        add("recent", "Recently added", (library + all.filter { !it.inLibrary && it.published != null }.sortedByDescending { it.published }).take(40))
        add("recommended", "Recommended for you", recommend(all, watched + favourites), "From the kinds of experience you watch")
        for (c in ExperienceCategory.entries) add("cat:${c.name}", c.label, all.filter { c in it.categories })
        add("library", "My VR library", library)
        add("watched", "Recently watched", watched)
        add("favourites", "Favourites", favourites)
        // Provider sections that are not one of the categories above, so nothing a provider lists is unreachable.
        val covered = all.filter { it.categories.isNotEmpty() || it.inLibrary }.map { it.id }.toSet()
        all.filter { it.id !in covered }.groupBy { it.providerId to (it.section ?: "") }.forEach { (k, items) ->
            val provider = providers().firstOrNull { it.id == k.first }?.name ?: k.first
            add("section:${k.first}:${k.second}", if (k.second.isBlank() || k.second == provider) provider else "${k.second} · $provider", items.sortedBy { it.providerRank ?: Int.MAX_VALUE })
        }
        return VrHome(featuredPick?.first, featuredPick?.second, shelves, failures)
    }

    /** Experiences in the categories the viewer watched or saved most, that they have not watched yet. Empty without history. */
    fun recommend(all: List<Experience>, history: List<Experience>): List<Experience> {
        if (history.isEmpty()) return emptyList()
        val seen = history.map { it.id }.toSet()
        val weights = HashMap<ExperienceCategory, Int>()
        history.forEach { h -> (all.firstOrNull { it.id == h.id }?.categories ?: ExperienceCategory.fromTags(h.tags)).forEach { weights.merge(it, 1, Int::plus) } }
        if (weights.isEmpty()) return emptyList()
        return all.filter { it.id !in seen }.map { e -> e to e.categories.sumOf { weights[it] ?: 0 } }.filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<Experience, Int>> { it.second }.thenBy { it.first.providerRank ?: Int.MAX_VALUE }).map { it.first }
    }

    /** Searches every provider that can, then filters; [offset]/[limit] page through the merged list. */
    fun search(query: String, filters: VrFilters = VrFilters(), offset: Int = 0, limit: Int = 40): VrSearchResult {
        val (pages, failed) = if (query.isBlank()) everything().let { (items, f) -> listOf<Pair<VrProvider?, List<Experience>>>(null to items) to f }
            else each { if (it.supports(Capability.SEARCH)) it.search(query).items else emptyList() }.let { (r, f) -> r.map { it.first as VrProvider? to it.second } to f }
        val merged = dedupe(pages.flatMap { it.second }).filter { filters.matches(it, compatible) }
        return VrSearchResult(merged.drop(offset).take(limit), merged.size, failed)
    }

    /** Full details for [e] from its provider, kept to [e] if the provider has nothing more. */
    fun details(e: Experience): Experience {
        val p = providers().firstOrNull { it.id == e.providerId } ?: return e
        val full = try { pool.submit(Callable { p.details(e.contentId) }).get(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: Exception) { null } ?: return e
        return full.copy(jellyfinItemId = full.jellyfinItemId ?: e.jellyfinItemId, acquisition = if (full.acquisition == AcquisitionStatus.DISCOVERED) e.acquisition else full.acquisition)
    }

    /** Others like [e]: sharing a category or the same provider section, nearest first. */
    fun related(e: Experience, all: List<Experience>): List<Experience> = all.asSequence().filter { it.id != e.id }
        .map { o -> o to ((o.categories intersect e.categories).size * 2 + (if (o.section != null && o.section == e.section) 1 else 0) + (if (o.creator != null && o.creator == e.creator) 1 else 0)) }
        .filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }.take(20).toList()

    fun provider(id: String): VrProvider? = providers().firstOrNull { it.id == id }

    /** A card for a download whose experience no provider lists any more (an imported link, for one). */
    private fun placeholder(d: Acquisition) = Experience(providerId = d.experienceId.substringBefore(':'), contentId = d.experienceId.substringAfter(':'),
        title = d.title, format = d.format, acquisition = d.status, jellyfinItemId = d.jellyfinItemId)

    companion object {
        private const val TAG = "VrCatalog"
        private val SHARED: ExecutorService = Executors.newFixedThreadPool(4) { r -> Thread(r, "vr-catalog").apply { isDaemon = true } }
    }
}

/**
 * Whether an experience is likely to play on a Quest 2, from what the provider says about its encodings. On the headset
 * itself the real decoders are checked instead ([QuestDeviceProfile.canDecode]) and actual playback is measured; this is
 * only the estimate the TV can make. It uses Meta's published maximum hardware decode size for 180/360 video
 * (8192 x 4096 at 60 fps, HEVC) and treats AV1 as unsupported on Quest 2. Null when the codec or size is not known.
 */
object QuestCompatibility {
    val QUEST2_REFERENCE = listOf(
        DecoderCaps("hevc", true, 8192, 4096, 60.0, tenBit = true),
        DecoderCaps("h264", true, 4096, 4096, 60.0),
        DecoderCaps("vp9", true, 8192, 4096, 30.0)
    )

    fun likely(e: Experience, decoders: List<DecoderCaps> = QUEST2_REFERENCE): Boolean? {
        val known = e.variants.filter { it.codec != null && it.width != null && it.height != null }
        if (known.isEmpty()) return null
        return known.any { QuestDeviceProfile.canDecode(decoders, it.codec!!, it.width!!, it.height!!, it.fps) }
    }

    /** The best variant that should play, honouring the quality preference; the largest known one if none is certain. */
    fun pick(e: Experience, preference: QualityPreference, decoders: List<DecoderCaps> = QUEST2_REFERENCE, want: (QualityVariant) -> Boolean = { it.streamable }): QualityVariant? {
        val candidates = e.variants.filter(want)
        if (candidates.isEmpty()) return null
        val fits = candidates.filter { v -> v.codec == null || v.width == null || v.height == null || QuestDeviceProfile.canDecode(decoders, v.codec, v.width, v.height, v.fps) }
            .ifEmpty { candidates }
        val capped = preference.maxHeight?.let { cap -> fits.filter { (it.height ?: 0) <= cap }.ifEmpty { listOf(fits.minByOrNull { it.height ?: Int.MAX_VALUE }!!) } } ?: fits
        return if (preference == QualityPreference.SMALLEST) capped.minByOrNull { it.height ?: Int.MAX_VALUE }
        else capped.maxByOrNull { (it.height ?: 0).toLong() * 1000 + (it.fps ?: 0.0).toLong() }
    }
}
