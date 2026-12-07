package com.danielportelabyrne.cinema.data.update

import org.json.JSONObject

/** A newer build of Cinema published on GitHub: its build number, title, the app file to install and its notes. */
data class AvailableUpdate(val build: Int, val title: String, val apkUrl: String, val sizeBytes: Long, val notes: String?,
                           /** The file's SHA-256 as GitHub reports it (the asset's "digest"), lower-case hex; null on older releases. */
                           val sha256: String? = null, val prerelease: Boolean = false)

/**
 * How Cinema finds out about a newer build. Every push to main builds the signed app and publishes it as a GitHub
 * release tagged `build-<n>`, with the app attached as [APK_NAME]; the repository is public, so the latest one can be
 * read without signing in. Plain Kotlin, so it is tested without a TV.
 */
object UpdateCheck {
    const val LATEST_URL = "https://api.github.com/repos/DanielPortelaByrne/cinema-tv/releases/latest"
    const val APK_NAME = "cinema-tv.apk"

    /**
     * The release in GitHub's answer, or null when it is not a Cinema build or has no app file attached. Files only come
     * over https, unless [allowHttp] (a test serving a release from the same machine).
     */
    fun parse(json: String, assetName: String = APK_NAME, allowHttp: Boolean = false): AvailableUpdate? {
        val o = try { JSONObject(json) } catch (_: Exception) { return null }
        return parseRelease(o, assetName, allowHttp, includePrerelease = false)
    }

    /** The release list's URL (newest first), for the experimental channel, which also takes pre-releases. */
    const val LIST_URL = "https://api.github.com/repos/DanielPortelaByrne/cinema-tv/releases?per_page=15"

    /** The newest usable release in GitHub's release list. */
    fun parseNewest(json: String, assetName: String, includePrerelease: Boolean, allowHttp: Boolean = false): AvailableUpdate? {
        val a = try { org.json.JSONArray(json) } catch (_: Exception) { return null }
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull { parseRelease(it, assetName, allowHttp, includePrerelease) }.maxByOrNull { it.build }
    }

    private fun parseRelease(o: JSONObject, assetName: String, allowHttp: Boolean, includePrerelease: Boolean): AvailableUpdate? {
        val build = buildOf(o.optString("tag_name")) ?: return null
        if (o.optBoolean("draft") || (o.optBoolean("prerelease") && !includePrerelease)) return null
        val assets = o.optJSONArray("assets") ?: return null
        val asset = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }.firstOrNull { it.optString("name") == assetName } ?: return null
        val url = asset.optString("browser_download_url").takeIf { it.startsWith("https://") || (allowHttp && it.startsWith("http://")) } ?: return null
        val digest = asset.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")?.lowercase()
            ?.takeIf { Regex("^[0-9a-f]{64}$").matches(it) }
        return AvailableUpdate(build, o.optString("name").ifBlank { "Cinema build $build" }, url, asset.optLong("size"),
            o.optString("body").trim().ifBlank { null }, digest, o.optBoolean("prerelease"))
    }

    /** The build number in a release tag ("build-312" is 312), or null for any other tag. */
    fun buildOf(tag: String): Int? = Regex("""^build-(\d+)$""").find(tag.trim())?.groupValues?.get(1)?.toIntOrNull()

    /** Whether [update] is newer than the build running, [current]. */
    fun isNewer(update: AvailableUpdate?, current: Long): Boolean = update != null && update.build > current

    /** The first line of a release's notes, for a one-line summary ("Lighter drawing work for low-end TVs"). */
    fun headline(update: AvailableUpdate): String? = update.notes?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }

    private val TRAILER = Regex("""^(co-authored-by|signed-off-by|generated with|🤖)""", RegexOption.IGNORE_CASE)

    /**
     * What a release changed, for the update sheet: the lines of its notes after the [headline], bullets, headings and
     * emphasis taken off, at most [max]. Git trailers (Co-Authored-By) and bare links are left out. Empty when the notes are
     * only a headline.
     */
    fun changes(update: AvailableUpdate, max: Int = 5): List<String> {
        val lines = update.notes?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toList().orEmpty().drop(1)
        return lines.map { it.replace(Regex("""^(#{1,6}\s+|[-*•]\s+|\d+[.)]\s+)"""), "").replace("**", "").replace("`", "").trim() }
            .filter { it.isNotEmpty() && !TRAILER.containsMatchIn(it) && !it.startsWith("http") }
            .distinct().take(max)
    }
}
