package com.danielportelabyrne.cinema.data.vr

/*
 * VR Experiences: immersive videos (nightclubs, festivals, city walks, nature...) found through VR providers, streamed
 * from them, or downloaded to the server and played from Jellyfin. This file is the shared model both Cinema TV and
 * Cinema VR use. Anything a provider has not told us stays null ("unknown"); nothing here is guessed.
 */

/** How the picture wraps around the viewer. */
enum class Projection(val label: String) {
    FLAT("Flat"),
    /** Equirectangular, 180 degrees across (VR180). */
    EQUIRECT_180("180°"),
    /** Equirectangular, 360 degrees across. */
    EQUIRECT_360("360°"),
    /** A fisheye lens image ([fovDegrees] across), as some VR180 cameras record it. */
    FISHEYE("Fisheye");

    val immersive: Boolean get() = this != FLAT
}

/** Where each eye's picture sits in the video frame. */
enum class StereoLayout(val label: String) {
    MONO("Mono"),
    /** Left eye on the left half, right eye on the right half. */
    SIDE_BY_SIDE("Side by side"),
    /** Left eye on the top half, right eye on the bottom half. */
    TOP_BOTTOM("Top and bottom");

    val stereo: Boolean get() = this != MONO
}

/** How a projection and stereo layout were decided, strongest first. */
enum class FormatSource { PROVIDER, EMBEDDED, SIDECAR, FILENAME, MANUAL, UNKNOWN }

/**
 * A video's immersive format. [fovDegrees] is the fisheye lens's field of view (180, 190, 200...), null otherwise.
 * [swapEyes] fixes videos mastered right-eye first.
 */
data class VideoFormat(
    val projection: Projection,
    val stereo: StereoLayout,
    val fovDegrees: Int? = null,
    val swapEyes: Boolean = false,
    val source: FormatSource = FormatSource.UNKNOWN
) {
    val label: String get() = buildString {
        append(if (projection == Projection.FISHEYE && fovDegrees != null) "Fisheye ${fovDegrees}°" else projection.label)
        if (projection != Projection.FLAT || stereo.stereo) append(" · ").append(if (stereo.stereo) "3D ${stereo.label.lowercase()}" else "2D")
    }

    companion object {
        val FLAT_2D = VideoFormat(Projection.FLAT, StereoLayout.MONO)
    }
}

/** The broad kinds of experience on the discovery page. A provider's own tags decide these, never a guess from a title. */
enum class ExperienceCategory(val label: String, val keywords: List<String>) {
    NIGHTLIFE("Nightlife and clubbing", listOf("nightlife", "club", "clubbing", "nightclub", "party", "bar", "lounge", "dj")),
    RAVES("Raves and festivals", listOf("rave", "festival", "techno", "edm", "warehouse")),
    MUSIC("Live music and concerts", listOf("concert", "live music", "gig", "band", "orchestra", "music")),
    CITY_WALKS("City walks", listOf("city walk", "walking tour", "street", "walk", "downtown", "market")),
    TRAVEL("Travel and sightseeing", listOf("travel", "sightseeing", "tour", "landmark", "destination", "trip")),
    NATURE("Nature and wildlife", listOf("nature", "wildlife", "animals", "forest", "ocean", "underwater", "mountain", "beach")),
    SOCIAL("Social environments", listOf("social", "hangout", "meetup", "crowd", "cafe")),
    RELAXING("Relaxing environments", listOf("relax", "relaxing", "calm", "meditation", "ambient", "sleep", "chill")),
    ADVENTURE("Adventure and adrenaline", listOf("adventure", "adrenaline", "extreme", "skydiving", "rollercoaster", "flight", "racing", "car show")),
    CULTURE("Documentaries and culture", listOf("documentary", "culture", "history", "museum", "heritage", "art"));

    companion object {
        /** The categories a provider's tags put an experience in. Whole-word matches only, so "barcelona" is not a bar. */
        fun fromTags(tags: Collection<String>): Set<ExperienceCategory> {
            val words = tags.map { it.lowercase().trim() }.filter { it.isNotEmpty() }
            return entries.filterTo(LinkedHashSet()) { c ->
                c.keywords.any { k -> words.any { w -> w == k || Regex("""(^|[^a-z])${Regex.escape(k)}([^a-z]|$)""").containsMatchIn(w) } }
            }
        }
    }
}

/** One encoding of an experience a provider offers: its size, codec and how it can be had. */
data class QualityVariant(
    val label: String,
    val width: Int? = null,
    val height: Int? = null,
    val fps: Double? = null,
    val codec: String? = null,
    val bitrateKbps: Int? = null,
    val sizeBytes: Long? = null,
    val container: String? = null,
    val streamable: Boolean = false,
    val downloadable: Boolean = false,
    /** The provider's own handle for this variant, used to ask it for the real address later. Never an address itself. */
    val ref: String = label
) {
    /** "8K" style label from the height or width, when known. */
    val resolutionLabel: String? get() = resolutionLabel(width, height)

    companion object {
        fun resolutionLabel(width: Int?, height: Int?): String? {
            val w = width ?: height?.let { it * 2 } ?: return null
            return when {
                w >= 7600 -> "8K"; w >= 6000 -> "6K"; w >= 5500 -> "5.7K"; w >= 5000 -> "5K"; w >= 3800 -> "4K"
                w >= 2500 -> "2.7K"; w >= 1900 -> "1080p"; w >= 1200 -> "720p"; else -> "${w}w"
            }
        }
    }
}

/** What has to be true before an experience can be watched or downloaded. */
enum class AccessRequirement(val label: String) { FREE("Free"), ACCOUNT("Free account"), PURCHASE("Purchase"), SUBSCRIPTION("Membership"), UNKNOWN("Unknown") }

/**
 * Where an experience is in the server's acquisition queue. The happy path runs
 * DISCOVERED → REQUESTED → QUEUED → DOWNLOADING → VERIFYING → IMPORTING → AVAILABLE.
 */
enum class AcquisitionStatus(val label: String, val terminal: Boolean, val active: Boolean) {
    DISCOVERED("Not requested", false, false),
    REQUESTED("Requested", false, true),
    QUEUED("Queued", false, true),
    DOWNLOADING("Downloading", false, true),
    PAUSED("Paused", false, false),
    VERIFYING("Checking the file", false, true),
    IMPORTING("Adding to Jellyfin", false, true),
    AVAILABLE("In your library", true, false),
    FAILED("Failed", true, false),
    CANCELLED("Cancelled", true, false),
    EXPIRED("Link expired", true, false),
    MANUAL_ACTION_REQUIRED("Needs you", true, false);

    val retryable: Boolean get() = this == FAILED || this == EXPIRED || this == CANCELLED

    companion object {
        fun of(name: String?): AcquisitionStatus = entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: DISCOVERED
    }
}

/**
 * One immersive experience, as every provider describes it. [id] is stable across sessions: the provider id and the
 * provider's own content id. Addresses that need a sign-in or expire are never kept here; a provider resolves them on
 * demand (see [VrProvider.resolve]).
 */
data class Experience(
    val providerId: String,
    val contentId: String,
    val title: String,
    val description: String? = null,
    val creator: String? = null,
    /** The provider's public web page for it, for "Open original source". */
    val sourcePage: String? = null,
    val artworkUrl: String? = null,
    val backdropUrl: String? = null,
    val tags: List<String> = emptyList(),
    val categories: Set<ExperienceCategory> = ExperienceCategory.fromTags(tags),
    val durationSec: Int? = null,
    /** Day it was published, as ISO yyyy-mm-dd, when the provider says. */
    val published: String? = null,
    val format: VideoFormat? = null,
    val variants: List<QualityVariant> = emptyList(),
    val audio: String? = null,
    val hasPreview: Boolean = false,
    val access: AccessRequirement = AccessRequirement.UNKNOWN,
    /** Whether the provider lets this user keep a copy: true only when it says so. */
    val acquisitionAllowed: Boolean = false,
    /** Set when the experience is (also) in the Jellyfin VR library. */
    val jellyfinItemId: String? = null,
    val acquisition: AcquisitionStatus = AcquisitionStatus.DISCOVERED,
    /** The provider's own ordering (newest first, its featured pick first), when it has one. Never made up. */
    val providerRank: Int? = null,
    /** The provider's section this came from ("Nightlife", "New"), kept for its shelf. */
    val section: String? = null,
    /** How the camera moves ("static", "walking", "vehicle"), only when the provider says. */
    val cameraMotion: String? = null,
    /** The provider's comfort rating ("comfortable", "moderate", "intense"), only when it says. */
    val comfort: String? = null
) {
    val id: String get() = "$providerId:$contentId"

    val best: QualityVariant? get() = variants.maxByOrNull { (it.width ?: 0) * 10_000 + (it.height ?: 0) }
    val streamable: Boolean get() = variants.any { it.streamable }
    val downloadable: Boolean get() = acquisitionAllowed && variants.any { it.downloadable }
    val inLibrary: Boolean get() = jellyfinItemId != null
    val maxFps: Double? get() = variants.mapNotNull { it.fps }.maxOrNull()
    val estimatedSizeBytes: Long? get() = best?.sizeBytes

    /** A key that is the same for the same video seen through two providers: its title and length, folded. */
    val dedupeKey: String get() = title.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim() + "|" + (durationSec?.div(5) ?: "?")
}

/** An experience the viewer chose a playback format for by hand; kept per experience. */
data class FormatOverride(val projection: Projection?, val stereo: StereoLayout?, val fovDegrees: Int?, val swapEyes: Boolean?, val zoom: Float? = null)
