package com.danielportelabyrne.cinema.data.update

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * The rules Cinema VR updates itself by, kept apart from Android so they can be tested. The headset only ever takes
 * [ASSET]: never the TV's or the phone's app. A download is installed only when its SHA-256 matches what GitHub
 * published, its package is Cinema VR, it is signed by the same key as the copy running, and it is newer.
 */
object VrUpdates {
    const val ASSET = "cinema-vr.apk"
    const val PACKAGE = "com.danielportelabyrne.cinema.vr"

    /** Why a downloaded update was not installed; null means it can be. */
    fun refusal(
        update: AvailableUpdate, installedBuild: Long,
        downloadedSha256: String, apkPackage: String?, apkBuild: Long?, apkSigners: Set<String>, installedSigners: Set<String>
    ): String? = when {
        update.sha256 != null && !update.sha256.equals(downloadedSha256, ignoreCase = true) -> "The download is damaged (its checksum does not match). Try again."
        apkPackage != PACKAGE -> "That file is not Cinema VR, so it was not installed."
        apkBuild == null || apkBuild <= installedBuild -> "That build is not newer than the one installed, so it was not installed."
        apkBuild != update.build.toLong() -> "That file is a different build from the release, so it was not installed."
        installedSigners.isNotEmpty() && apkSigners != installedSigners -> "That file is signed by a different key, so it can't update this copy."
        else -> null
    }

    fun sha256(file: File): String = file.inputStream().use { sha256(it) }

    fun sha256(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Where to ask GitHub, by channel: the latest published release, or the release list for pre-releases too. */
    fun checkUrl(experimental: Boolean) = if (experimental) UpdateCheck.LIST_URL else UpdateCheck.LATEST_URL

    fun parse(json: String, experimental: Boolean): AvailableUpdate? =
        if (experimental) UpdateCheck.parseNewest(json, ASSET, includePrerelease = true) else UpdateCheck.parse(json, ASSET)
}
