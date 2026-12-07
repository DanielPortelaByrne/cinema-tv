package com.danielportelabyrne.cinema.vr.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.danielportelabyrne.cinema.data.update.AvailableUpdate
import com.danielportelabyrne.cinema.data.update.UpdateCheck
import com.danielportelabyrne.cinema.data.update.VrUpdates
import com.danielportelabyrne.cinema.platform.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Cinema VR's updates, from the public GitHub releases (no token anywhere in the app). Only the headset's own asset
 * (cinema-vr.apk) is ever taken. A download is checked before it goes near the installer: SHA-256 against what GitHub
 * published, the package name, a newer build number and the same signing key as this copy (VrUpdates.refusal). Android's
 * own installer then asks the person to confirm. Where the headset will not install from an app, the checked file is
 * saved to Downloads for the headset's file manager instead.
 */
class VrUpdater(private val context: Context) {
    val currentBuild: Long = info(context.packageName)?.let { versionOf(it) } ?: 0L
    val currentVersion: String = info(context.packageName)?.versionName ?: "?"

    /** Progress of a download, as a fraction, or null when the size is unknown. */
    fun interface Progress { fun update(fraction: Float?) }

    sealed class Result {
        object Installing : Result()
        data class SavedToDownloads(val name: String) : Result()
        data class Failed(val reason: String) : Result()
    }

    /** The newest release on [experimental]'s channel, newer than this build, or null. Blocking. */
    fun check(experimental: Boolean): Pair<AvailableUpdate?, String?> = try {
        val c = URL(VrUpdates.checkUrl(experimental)).openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json"); c.connectTimeout = 8000; c.readTimeout = 10_000
        try {
            when (c.responseCode) {
                200 -> VrUpdates.parse(c.inputStream.bufferedReader().readText(), experimental)?.takeIf { UpdateCheck.isNewer(it, currentBuild) } to null
                403, 429 -> null to "GitHub is limiting checks just now; try again in a while"
                else -> null to "GitHub answered ${c.responseCode}"
            }
        } finally { c.disconnect() }
    } catch (e: Exception) { Log.w(TAG, "update check failed: ${e.javaClass.simpleName}"); null to "Couldn't reach GitHub" }

    /** Downloads, verifies and installs [update]. Blocking. */
    fun install(update: AvailableUpdate, progress: Progress): Result {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apk = File(dir, VrUpdates.ASSET)
        val partial = File(dir, VrUpdates.ASSET + ".part")
        try {
            download(update.apkUrl, partial, update.sizeBytes, progress)
        } catch (e: Exception) {
            partial.delete()
            Log.w(TAG, "update download failed: ${e.javaClass.simpleName}")
            return Result.Failed("The download didn't finish. Check the network and try again.")
        }
        if (!partial.renameTo(apk)) { partial.delete(); return Result.Failed("Couldn't save the download") }

        val archive = context.packageManager.getPackageArchiveInfo(apk.path, signingFlags())
        VrUpdates.refusal(update, currentBuild, VrUpdates.sha256(apk), archive?.packageName, archive?.let { versionOf(it) },
            archive?.let { signers(it) }.orEmpty(), info(context.packageName)?.let { signers(it) }.orEmpty())
            ?.let { apk.delete(); return Result.Failed(it) }

        if (!context.packageManager.canRequestPackageInstalls()) return saveToDownloads(apk)
        return try {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(context.packageName) }
            val id = installer.createSession(params)
            installer.openSession(id).use { s ->
                s.openWrite("cinema-vr", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                s.commit(PendingIntent.getBroadcast(context, id, Intent(context, InstallResult::class.java), flags).intentSender)
            }
            Result.Installing
        } catch (e: Exception) {
            Log.w(TAG, "installer refused: ${e.javaClass.simpleName}")
            saveToDownloads(apk)
        }
    }

    /** Puts the checked APK in Downloads, for the headset's Files app or an on-headset installer. */
    private fun saveToDownloads(apk: File): Result = try {
        val name = "cinema-vr-v1.${readBuild(apk)}.apk"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("no Downloads entry")
        context.contentResolver.openOutputStream(uri)!!.use { out -> apk.inputStream().use { it.copyTo(out) } }
        Result.SavedToDownloads(name)
    } catch (e: Exception) {
        Log.w(TAG, "couldn't save to Downloads: ${e.javaClass.simpleName}")
        Result.Failed("This headset wouldn't install it from Cinema VR, and it couldn't be saved to Downloads either")
    }

    private fun readBuild(apk: File): Long = context.packageManager.getPackageArchiveInfo(apk.path, 0)?.let { versionOf(it) } ?: 0L

    private fun download(url: String, to: File, expected: Long, progress: Progress) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true; c.connectTimeout = 10_000; c.readTimeout = 30_000
        try {
            check(c.responseCode == 200) { "status ${c.responseCode}" }
            val total = c.contentLengthLong.takeIf { it > 0 } ?: expected.takeIf { it > 0 }
            var done = 0L
            var last = 0L
            c.inputStream.use { input -> to.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (done - last > 512 * 1024) { last = done; progress.update(total?.let { (done.toFloat() / it).coerceAtMost(1f) }) }
                }
            } }
            if (total != null) check(done == total) { "short download" }
            progress.update(1f)
        } finally { c.disconnect() }
    }

    private fun info(pkg: String): PackageInfo? = try { context.packageManager.getPackageInfo(pkg, signingFlags()) } catch (_: Exception) { null }

    @Suppress("DEPRECATION")
    private fun signingFlags() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }
            else info.signatures
        return sigs.orEmpty().map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
    }

    @Suppress("DEPRECATION")
    private fun versionOf(info: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    class InstallResult : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION") val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                PackageInstaller.STATUS_SUCCESS -> Log.i(TAG, "update installed")
                PackageInstaller.STATUS_FAILURE_ABORTED -> Log.i(TAG, "update cancelled")
                else -> Log.w(TAG, "update failed: status ${intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)}")
            }
        }
    }

    private companion object { const val TAG = "VrUpdater" }
}
