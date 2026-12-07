package com.danielportelabyrne.cinema.vr.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.danielportelabyrne.cinema.data.jellyfin.FoundServer
import com.danielportelabyrne.cinema.data.jellyfin.JellyfinClient
import com.danielportelabyrne.cinema.data.jellyfin.JellyfinDiscovery
import com.danielportelabyrne.cinema.data.jellyfin.QuickConnectTicket
import com.danielportelabyrne.cinema.data.update.AvailableUpdate
import com.danielportelabyrne.cinema.data.vr.Acquisition
import com.danielportelabyrne.cinema.data.vr.AcquisitionHealth
import com.danielportelabyrne.cinema.data.vr.CustomLinksProvider
import com.danielportelabyrne.cinema.data.vr.DeoVrSource
import com.danielportelabyrne.cinema.data.vr.Experience
import com.danielportelabyrne.cinema.data.vr.ProviderHealth
import com.danielportelabyrne.cinema.data.vr.QuestCompatibility
import com.danielportelabyrne.cinema.data.vr.VideoFormat
import com.danielportelabyrne.cinema.data.vr.VrAcquisitionClient
import com.danielportelabyrne.cinema.data.vr.VrActions
import com.danielportelabyrne.cinema.data.vr.VrCatalog
import com.danielportelabyrne.cinema.data.vr.VrFilters
import com.danielportelabyrne.cinema.data.vr.VrHome
import com.danielportelabyrne.cinema.data.vr.VrLocalState
import com.danielportelabyrne.cinema.data.vr.VrProvider
import com.danielportelabyrne.cinema.data.vr.VrSearchResult
import com.danielportelabyrne.cinema.data.vr.VrSettings
import com.danielportelabyrne.cinema.vr.device.QuestDecoders
import com.danielportelabyrne.cinema.vr.device.VrPlatform
import com.danielportelabyrne.cinema.vr.update.VrUpdater
import com.danielportelabyrne.cinema.data.update.UpdateCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Cinema VR's state: the Jellyfin sign-in, the VR settings shared with the TV's code, the catalogue, the server's download
 * queue and updates. Compose reads the fields; work runs off the main thread. Nothing here logs an address or a token.
 */
class VrModel(val platform: VrPlatform, val updater: VrUpdater) {
    val jellyfin = JellyfinClient(platform)
    val settings = VrSettings(platform)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val local: VrLocalState get() = VrLocalState(platform, jellyfin.ownerScope.ifBlank { "local" })
    private val decoders get() = QuestDecoders.video.ifEmpty { QuestCompatibility.QUEST2_REFERENCE }

    /** Formats the server recorded for library items, by Jellyfin item id (from provider metadata and the file itself). */
    @Volatile private var libraryFormats: Map<String, VideoFormat> = emptyMap()

    fun providers(): List<VrProvider> = settings.providers(if (jellyfin.isConnected) jellyfin.vrGateway() else null, formatOf = { libraryFormats[it] })
        .filter { settings.providerOn(it.id) }

    val catalog = VrCatalog(providers = ::providers, local = { local }, compatible = { QuestCompatibility.likely(it, decoders) })
    val links: CustomLinksProvider get() = providers().filterIsInstance<CustomLinksProvider>().firstOrNull() ?: CustomLinksProvider(platform.secretStore())

    // --- What the screens show ---------------------------------------------------------------------------------------
    var home by mutableStateOf<VrHome?>(null); private set
    var homeLoading by mutableStateOf(false); private set
    var downloads by mutableStateOf<List<Acquisition>>(emptyList()); private set
    var downloadsError by mutableStateOf<String?>(null); private set
    var serviceHealth by mutableStateOf<AcquisitionHealth?>(null); private set
    var message by mutableStateOf<String?>(null)
    val providerHealth = mutableStateListOf<Pair<String, ProviderHealth>>()
    var update by mutableStateOf<AvailableUpdate?>(null); private set
    var updateStatus by mutableStateOf<String?>(null); private set
    var updateProgress by mutableStateOf<Float?>(null); private set

    val signedIn: Boolean get() = jellyfin.isConnected
    val acquisition: VrAcquisitionClient? get() = settings.acquisitionClient()

    fun say(text: String) { message = text }

    fun refreshHome() {
        if (homeLoading) return
        homeLoading = true
        scope.launch {
            val h = withContext(Dispatchers.IO) {
                refreshDownloadsNow()
                catalog.home(downloads)
            }
            home = h
            homeLoading = false
        }
    }

    private suspend fun refreshDownloadsNow() {
        val client = acquisition ?: run { withContext(Dispatchers.Main) { downloads = emptyList(); downloadsError = null }; return }
        when (val r = withContext(Dispatchers.IO) { client.list() }) {
            is VrAcquisitionClient.Outcome.Ok -> {
                libraryFormats = r.value.mapNotNull { a -> a.jellyfinItemId?.let { id -> a.format?.let { id to it } } }.toMap()
                withContext(Dispatchers.Main) { downloads = r.value; downloadsError = null }
            }
            is VrAcquisitionClient.Outcome.Failed -> withContext(Dispatchers.Main) { downloadsError = r.reason }
        }
    }

    fun refreshDownloads() { scope.launch { refreshDownloadsNow() } }

    private var watcher: Job? = null

    /** Keeps the download list fresh while a screen that shows it is open (every 4 s while something moves, else 20 s). */
    fun watchDownloads(on: Boolean) {
        watcher?.cancel()
        if (!on) return
        watcher = scope.launch {
            while (isActive) {
                refreshDownloadsNow()
                delay(if (downloads.any { it.status.active }) 4_000 else 20_000)
            }
        }
    }

    fun search(query: String, filters: VrFilters, offset: Int, done: (VrSearchResult) -> Unit) {
        scope.launch { done(withContext(Dispatchers.IO) { catalog.search(query, filters, offset, 40) }) }
    }

    fun details(e: Experience, done: (Experience, List<Experience>) -> Unit) {
        scope.launch {
            val (full, related) = withContext(Dispatchers.IO) { catalog.details(e).let { it to catalog.related(it, home?.shelves?.flatMap { s -> s.items }.orEmpty()) } }
            done(full, related)
        }
    }

    fun provider(e: Experience): VrProvider? = providers().firstOrNull { it.id == e.providerId }

    fun requestCopy(e: Experience, done: (String) -> Unit = {}) {
        scope.launch {
            val r = withContext(Dispatchers.IO) { VrActions.requestCopy(e, provider(e), acquisition, settings.quality, decoders) }
            val text = when (r) {
                is VrAcquisitionClient.Outcome.Ok -> if (r.value.status.terminal) "Already ${r.value.status.label.lowercase()}" else "Queued on your server"
                is VrAcquisitionClient.Outcome.Failed -> r.reason
            }
            say(text); done(text)
            refreshDownloadsNow()
        }
    }

    fun downloadAction(id: String, action: String, freshSource: String? = null) {
        val client = acquisition ?: return
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                when (action) {
                    "pause" -> client.pause(id); "resume" -> client.resume(id); "cancel" -> client.cancel(id)
                    else -> client.retry(id, freshSource)
                }
            }
            if (r is VrAcquisitionClient.Outcome.Failed) say(r.reason)
            refreshDownloadsNow()
        }
    }

    /** Removes a download; with [deleteFile] (and the exact title typed or confirmed) also the file on the server. */
    fun removeDownload(a: Acquisition, deleteFile: Boolean) {
        val client = acquisition ?: return
        scope.launch {
            val r = withContext(Dispatchers.IO) { client.remove(a.id, deleteFile, if (deleteFile) a.title else null) }
            say(if (r is VrAcquisitionClient.Outcome.Failed) r.reason else if (deleteFile) "Deleted from your server" else "Removed from the list")
            refreshDownloadsNow()
        }
    }

    fun makeQuestCopy(a: Acquisition, maxHeight: Int) {
        val client = acquisition ?: return
        scope.launch {
            val r = withContext(Dispatchers.IO) { client.rendition(a.id, maxHeight) }
            say(if (r is VrAcquisitionClient.Outcome.Failed) r.reason else "Making a smaller copy on the server; the original stays as it is")
        }
    }

    fun toggleFavourite(e: Experience): Boolean = local.toggleFavourite(e)

    fun addLink(address: String, title: String?, format: VideoFormat?, done: (String?) -> Unit) {
        val r = links.add(address, title, format)
        done(r.exceptionOrNull()?.message)
        if (r.isSuccess) refreshHome()
    }

    // --- Jellyfin -------------------------------------------------------------------------------------------------
    fun discover(done: (List<FoundServer>) -> Unit) { scope.launch { done(withContext(Dispatchers.IO) { JellyfinDiscovery.find() }) } }

    fun startQuickConnect(address: String, done: (QuickConnectTicket?, String?) -> Unit) {
        scope.launch {
            var error: String? = null
            val t = withContext(Dispatchers.IO) { jellyfin.setServer(address); jellyfin.startQuickConnect(address) { error = it } }
            done(t, error)
        }
    }

    /** Waits for the code to be approved (up to 5 minutes), then signs in. */
    fun awaitQuickConnect(ticket: QuickConnectTicket, done: (Boolean) -> Unit): Job = scope.launch {
        repeat(150) {
            if (withContext(Dispatchers.IO) { jellyfin.isApproved(ticket) }) {
                val ok = withContext(Dispatchers.IO) { jellyfin.finishQuickConnect(ticket) }
                done(ok); if (ok) refreshHome(); return@launch
            }
            delay(2000)
        }
        done(false)
    }

    fun signIn(address: String, user: String, password: String, done: (String?) -> Unit) {
        scope.launch {
            val error = withContext(Dispatchers.IO) { jellyfin.setServer(address); jellyfin.signInByName(user, password) }
            done(error); if (error == null) refreshHome()
        }
    }

    fun setAcquisition(url: String, token: String?, done: (AcquisitionHealth) -> Unit) {
        settings.acquisitionUrl = url
        if (!token.isNullOrBlank()) settings.acquisitionToken = token
        testAcquisition(done)
    }

    fun testAcquisition(done: (AcquisitionHealth) -> Unit = {}) {
        val client = acquisition ?: return
        scope.launch {
            val h = withContext(Dispatchers.IO) { client.health() }
            serviceHealth = h; done(h)
        }
    }

    fun testProviders() {
        providerHealth.clear()
        scope.launch {
            for (p in providers()) {
                val h = withContext(Dispatchers.IO) { p.health() }
                providerHealth += p.name to h
            }
        }
    }

    fun addDeoVr(name: String, url: String, login: String?, password: String?, downloads: Boolean) {
        settings.addDeoVrSource(DeoVrSource(name.ifBlank { url.substringAfter("://").substringBefore('/') }, url.trim(), login?.ifBlank { null }, downloads), password)
        refreshHome()
    }

    // --- Updates --------------------------------------------------------------------------------------------------
    fun checkUpdate(quiet: Boolean = false) {
        scope.launch {
            if (!quiet) updateStatus = "Checking…"
            val (u, error) = withContext(Dispatchers.IO) { updater.check(settings.releaseChannel == com.danielportelabyrne.cinema.data.vr.ReleaseChannel.EXPERIMENTAL) }
            update = u
            updateStatus = error ?: if (u == null) "You have the latest version" else "Version 1.${u.build} is ready" + (UpdateCheck.headline(u)?.let { ": $it" } ?: "")
            if (quiet && u == null) updateStatus = null
        }
    }

    fun installUpdate() {
        val u = update ?: return
        scope.launch {
            updateProgress = 0f
            val r = withContext(Dispatchers.IO) { updater.install(u) { f -> scope.launch { updateProgress = f } } }
            updateProgress = null
            updateStatus = when (r) {
                is VrUpdater.Result.Installing -> "Confirm the install when the headset asks"
                is VrUpdater.Result.SavedToDownloads -> "Saved as ${r.name} in Downloads. Open it from the Files app to install."
                is VrUpdater.Result.Failed -> r.reason
            }
        }
    }
}
