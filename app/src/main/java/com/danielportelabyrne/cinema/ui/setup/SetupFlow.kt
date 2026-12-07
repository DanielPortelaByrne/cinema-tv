package com.danielportelabyrne.cinema.ui.setup

import com.danielportelabyrne.cinema.device.AndroidPlatform
import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.danielportelabyrne.cinema.R
import com.danielportelabyrne.cinema.data.jellyfin.JellyfinClient
import com.danielportelabyrne.cinema.data.jellyfin.JellyfinDiscovery
import com.danielportelabyrne.cinema.data.letterboxd.LetterboxdRepository
import com.danielportelabyrne.cinema.data.movies.ArrSetup
import com.danielportelabyrne.cinema.data.music.SignIn
import com.danielportelabyrne.cinema.data.music.SubsonicApi
import com.danielportelabyrne.cinema.data.music.SubsonicClient
import com.danielportelabyrne.cinema.data.music.SubsonicConfig
import com.danielportelabyrne.cinema.data.movies.Catalog
import com.danielportelabyrne.cinema.data.movies.QueueClient
import com.danielportelabyrne.cinema.data.movies.SeerrClient
import com.danielportelabyrne.cinema.data.settings.Arr
import com.danielportelabyrne.cinema.data.settings.CinemaSettings
import com.danielportelabyrne.cinema.data.settings.Integration
import com.danielportelabyrne.cinema.data.settings.LibraryOrder
import com.danielportelabyrne.cinema.data.settings.ManualArr
import com.danielportelabyrne.cinema.design.Cinema
import com.danielportelabyrne.cinema.design.cinema.CinemaButton
import com.danielportelabyrne.cinema.ui.room.DownloadClientSignInSheet
import com.danielportelabyrne.cinema.ui.room.InfoSheet
import com.danielportelabyrne.cinema.ui.CinemaContentScrollView
import com.danielportelabyrne.cinema.ui.room.JellyfinConnectSheet
import com.danielportelabyrne.cinema.ui.phone.bindPhone
import com.danielportelabyrne.cinema.ui.phone.fieldIdFor
import com.danielportelabyrne.cinema.ui.phone.phoneRow
import com.danielportelabyrne.cinema.ui.room.SheetAction
import java.util.Locale
import java.util.concurrent.Executors

/**
 * First-run setup and Settings, drawn full screen over Cinema in [host].
 *
 * First run walks through the steps in order: Jellyfin's address, signing in to it, Seerr (optional), Sonarr and Radarr,
 * the torrent client, and the country. Settings is an overview of the same things; each "Change" opens that one step
 * and comes back to the overview. Network calls run on a background thread and never block the remote.
 */
class SetupFlow(
    private val activity: Activity,
    private val host: FrameLayout,
    private val infoSheet: InfoSheet,
    private val jellyfin: JellyfinClient,
    private val seerr: SeerrClient,
    private val settings: CinemaSettings,
    /** Cinema's own updates, for the Updates row; none in setups that cannot update themselves. */
    private val updates: com.danielportelabyrne.cinema.update.UpdatePrompt? = null,
    /** Setup finished or Settings closed; [changed] when a server, sign-in or region changed, so Cinema rebuilds. */
    private val onClosed: (changed: Boolean) -> Unit
) {
    private val ui = Handler(Looper.getMainLooper())
    private val pool = Executors.newCachedThreadPool()
    private val queue by lazy { QueueClient(seerr, AndroidPlatform(activity)) }
    /** The phone pairing on screen, if any: its QR page is the only thing that keeps its server open. */
    private val phone = PhonePairing(jellyfin, seerr, settings, ui, ::phoneFinished, AndroidPlatform(activity)) { queue }
    /** The page showing a QR for saving the sign-in, so its confirmation can be written onto it. */
    private var savePage: Page? = null
    private var settingsMode = false
    private var changed = false
    /** Bumped every time a page is drawn, so a late network answer never paints over the page that replaced it. */
    private var pageToken = 0
    /** Where Back goes from the page on screen; null means Back leaves (the overview, or Welcome on first run). */
    private var backTo: (() -> Unit)? = null
    /** Set when one step was opened from inside Cinema (a sign-in that lapsed): run once that step succeeds. */
    private var afterStep: (() -> Unit)? = null

    val isVisible: Boolean get() = host.visibility == View.VISIBLE

    fun startFirstRun() { settingsMode = false; changed = true; welcome() }

    fun openSettings() { settingsMode = true; changed = false; afterStep = null; overview() }

    /** Just the Jellyfin sign-in, from inside Cinema; [onDone] runs when it worked. */
    fun signInToJellyfin(onDone: () -> Unit) { settingsMode = true; changed = false; afterStep = onDone; jellyfinSignIn() }

    /** Just the Seerr step, from inside Cinema; [onDone] runs when Seerr is set up and signed in. */
    fun signInToSeerr(onDone: () -> Unit) { settingsMode = true; changed = false; afterStep = onDone; seerrStep() }

    /** The remote's Back. False when setup has nothing to go back to (first run's first page), so the app may close. */
    fun back(): Boolean {
        val to = backTo
        if (to != null) { to(); return true }
        if (settingsMode) { close(); return true }
        return false
    }

    fun close() {
        phone.close()
        host.removeAllViews(); host.visibility = View.GONE; pageToken++
        if (!settingsMode) settings.setupDone = true
        onClosed(changed)
    }

    fun shutdown() { phone.close(); pool.shutdownNow() }

    /** Debug builds only: opens one page by name, for screenshots without signing in. */
    fun debugOpen(name: String) {
        settingsMode = name != "welcome"; changed = false; afterStep = null
        when (name) {
            "welcome" -> welcome(); "jellyfin" -> jellyfinServer(); "signin" -> jellyfinSignIn(); "seerr" -> seerrStep()
            "arr" -> arrStep(); "client" -> clientStep(); "region" -> regionStep(); "advanced" -> advancedStep(); "order" -> libraryOrderStep()
            "integrations" -> integrationsStep(); "music" -> musicStep(); "suggestashow" -> suggestashowStep()
            else -> overview()
        }
    }

    /**
     * After a step succeeds: on first run, on to [then]; in Settings, back to the overview; and for a single step opened
     * from inside Cinema, back to Cinema to finish what it was doing.
     */
    private fun advance(then: () -> Unit) {
        val done = afterStep
        when {
            done != null -> { afterStep = null; changed = false; close(); done() }
            settingsMode -> overview()
            else -> then()
        }
    }

    // --- The steps ---------------------------------------------------------------------------------

    private fun welcome() {
        val p = page(null, "Cinema", "Your Jellyfin library, and what is streaming everywhere else, in one place. " +
            "Setting up takes a couple of minutes: you will need your Jellyfin address and sign-in, and optionally your Seerr.")
        backTo = null
        p.secondary("Set up from my phone") { phoneStep(PhoneKind.SETUP, back = ::welcome) }
        p.secondary("Restore from my phone") { phoneStep(PhoneKind.RESTORE, back = ::welcome) }
        p.primary("Set up with the remote", R.drawable.ic_cin_chev) { jellyfinServer() }
    }

    /**
     * A page with a QR code: the phone scans it and does the step there, and the TV waits. Leaving the page stops the
     * pairing, so nothing stays listening on the network.
     */
    private fun phoneStep(kind: PhoneKind, back: () -> Unit) {
        val (title, lead) = when (kind) {
            PhoneKind.SETUP -> "Set up from your phone" to "Scan this with your phone's camera. Your phone opens a page where you " +
                "type your Jellyfin address and sign-in. The TV signs in itself and keeps only the sign-in token."
            PhoneKind.RESTORE -> "Restore from your phone" to "Scan this, choose the cinema-restore.json file you saved, and enter its PIN."
            PhoneKind.SAVE -> "Save sign-in to your phone" to "Scan this to download cinema-restore.json to your phone. " +
                "Keep it and its PIN somewhere safe. The file holds your sign-ins."
        }
        val p = page(if (settingsMode) "SETTINGS" else null, title, lead)
        backTo = back
        if (kind == PhoneKind.SAVE) savePage = p
        val address = phone.start(kind)
        if (address == null) {
            p.done("Couldn't find this TV's network address. Check the TV is on Wi-Fi, then try again.")
        } else {
            p.qr(address.url)
            p.note("Or type ${address.url} into your phone's browser.")
            p.status("Waiting for your phone…")
        }
        p.secondary("Back") { back() }
    }

    /** A phone finished its step. Setup carries on as if typed on the remote; a restore reopens Cinema with it. */
    private fun phoneFinished(kind: PhoneKind) {
        phone.close()
        when (kind) {
            PhoneKind.SETUP -> { changed = true; ArrSetup.forget(); advance(if (seerr.hasServer) ::arrStep else ::regionStep) }
            PhoneKind.RESTORE -> { changed = true; close() }
            PhoneKind.SAVE -> savePage?.status("Saved to your phone. You can close this page there.")
        }
    }

    /**
     * Cinema opened signed out, because its Jellyfin sign-in was lost or rejected. Offers a restore from the phone, the
     * remote, or carrying on without signing in.
     */
    fun startSignBackIn() {
        settingsMode = true; changed = false; afterStep = null
        val p = page(null, "Sign back in", "Cinema lost its Jellyfin sign-in, so your films can't load. Restore it from your phone, " +
            "or sign in with the remote.")
        backTo = null
        p.secondary("Restore from my phone") { phoneStep(PhoneKind.RESTORE, back = ::startSignBackIn) }
        p.secondary("Sign in with the remote") { signInToJellyfin {} }
        p.primary("Later", R.drawable.ic_cin_chev) { close() }
    }

    private fun jellyfinServer() {
        val p = page(step(1), "Your Jellyfin server", "Cinema plays your films and series from Jellyfin. Pick your server, or type its address " +
            "(for example 192.168.1.20:8096).")
        backTo = if (settingsMode) ::overview else ::welcome
        val found = p.chips()
        val address = p.field("Server address", jellyfin.server.takeIf { it.isNotBlank() })
        val token = pageToken
        p.status("Looking for servers on your network…")
        bg({ JellyfinDiscovery.find() }) { servers ->
            if (token != pageToken) return@bg
            p.status("")
            servers.forEach { s ->
                found.chip("${s.name} · ${s.address.removePrefix("http://")}") { address.setText(s.address); address.requestFocus() }
            }
            if (address.text.isNullOrBlank()) servers.firstOrNull()?.let { address.setText(it.address) }
        }
        p.primary("Continue", R.drawable.ic_cin_chev) {
            val typed = address.text.toString().trim()
            if (typed.isEmpty()) { p.status("Enter your Jellyfin server's address."); return@primary }
            p.busy("Checking…")
            bg({ jellyfin.probe(typed) }) { ok ->
                if (token != pageToken) return@bg
                if (!ok) { p.done("Couldn't find Jellyfin at $typed. Check the address, and that this TV is on the same network."); return@bg }
                if (CinemaSettings.cleanUrl(typed) != jellyfin.server) changed = true
                jellyfin.setServer(typed)
                jellyfinSignIn()
            }
        }
        if (settingsMode) p.secondary("Cancel") { overview() }
    }

    private fun jellyfinSignIn() {
        val p = page(step(2), "Sign in to Jellyfin", "Use your Jellyfin username and password, or approve this TV from your phone with Quick Connect. " +
            "Only a sign-in token is kept on this TV, never your password.")
        backTo = if (afterStep != null) ::overview else ::jellyfinServer
        val user = p.field("Username", null)
        val password = p.field("Password", null, password = true)
        val token = pageToken
        fun signedIn() { changed = true; advance(::seerrStep) }
        p.primary("Sign in", R.drawable.ic_cin_check) {
            val u = user.text.toString().trim(); val pw = password.text.toString()
            if (u.isEmpty()) { p.status("Enter your Jellyfin username."); return@primary }
            p.busy("Signing in…")
            bg({ jellyfin.signInByName(u, pw) }) { error ->
                if (token != pageToken) return@bg
                if (error == null) signedIn() else p.done(error)
            }
        }
        p.secondary("Use Quick Connect") { JellyfinConnectSheet(activity, infoSheet).show(jellyfin) { if (token == pageToken) signedIn() } }
        password.setOnEditorActionListener { _, action, _ -> if (action == EditorInfo.IME_ACTION_DONE) { p.primaryButton?.performClick(); true } else false }
    }

    private fun seerrStep() {
        val p = page(step(3), "Requests and downloads", "Seerr (Jellyseerr or Overseerr) lets Cinema ask for films and series that are not in " +
            "your library yet, and shows them downloading. Skip this if you only want to watch what you already have.")
        backTo = if (settingsMode) ::overview else ::jellyfinSignIn
        val suggested = seerr.server.takeIf { it.isNotBlank() }
            ?: jellyfin.server.takeIf { it.isNotBlank() }?.let { runCatching { "http://" + java.net.URL(it).host + ":5055" }.getOrNull() }
        val address = p.field("Seerr address", suggested)
        var local = false
        val user = p.field("Jellyfin username", null)
        val password = p.field("Password", null, password = true)
        val mode = p.chips()
        lateinit var toggle: CinemaButton
        toggle = mode.chip("Use a Seerr email account instead") {
            local = !local
            user.hint = if (local) "Seerr email" else "Jellyfin username"
            user.inputType = if (local) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS else InputType.TYPE_CLASS_TEXT
            toggle.setText(if (local) "Use your Jellyfin account instead" else "Use a Seerr email account instead")
        }
        val token = pageToken
        bg({ jellyfin.userName() }) { name -> if (token == pageToken && name != null && user.text.isNullOrBlank() && !local) user.setText(name) }
        p.primary("Connect", R.drawable.ic_cin_check) {
            val a = address.text.toString().trim(); val u = user.text.toString().trim(); val pw = password.text.toString()
            if (a.isEmpty()) { p.status("Enter Seerr's address, or skip."); return@primary }
            if (u.isEmpty() || pw.isEmpty()) { p.status(if (local) "Enter your Seerr email and password." else "Enter your Jellyfin username and password."); return@primary }
            p.busy("Connecting…")
            bg({
                if (!seerr.probe(a)) "Couldn't find Seerr at $a. Check the address."
                else { seerr.setServer(a); if (local) seerr.signInLocal(u, pw) else seerr.signIn(u, pw) }
            }) { error ->
                if (token != pageToken) return@bg
                if (error != null) { p.done(error); return@bg }
                changed = true; ArrSetup.forget()
                advance(::arrStep)
            }
        }
        if (afterStep != null) p.secondary("Cancel") { overview() }
        else p.secondary(if (settingsMode && seerr.hasServer) "Turn off Seerr" else "Skip") {
            if (seerr.hasServer) { seerr.setServer(null); changed = true }
            if (settingsMode) overview() else regionStep()
        }
    }

    private fun arrStep() {
        val p = page(step(4), "Sonarr and Radarr", "Checking what Seerr shares…")
        backTo = if (settingsMode) ::overview else ::seerrStep
        val token = pageToken
        bg({ Triple(seerr.sonarrConfig() != null, seerr.radarrConfig() != null, Unit) }) { (sonarr, radarr, _) ->
            if (token != pageToken) return@bg
            val manualS = settings.manualArr(Arr.SONARR); val manualR = settings.manualArr(Arr.RADARR)
            if (sonarr && radarr && manualS == null && manualR == null && !settingsMode) {
                p.body("Found Sonarr and Radarr through Seerr. Downloads will show their progress here.")
                p.primary("Continue", R.drawable.ic_cin_chev) { clientStep() }
                return@bg
            }
            p.body("Cinema reads Sonarr and Radarr to show downloads, and to ask for single episodes. Seerr only shares them with an " +
                "admin account, so you can enter them here instead. The API key is in each app under Settings, General. Leave both " +
                "blank to use what Seerr shares" + (if (!sonarr && !radarr) ", or skip to go without download progress." else "."))
            val seerrHost = seerr.host.takeIf { it.isNotBlank() }
            fun suggest(arr: Arr) = settings.manualArr(arr)?.baseUrl ?: seerrHost?.let { "http://$it:${arr.defaultPort}" }
            val sUrl = p.field("Sonarr address", if (sonarr && manualS == null) null else suggest(Arr.SONARR))
            val sKey = p.field("Sonarr API key", manualS?.apiKey, password = true)
            val rUrl = p.field("Radarr address", if (radarr && manualR == null) null else suggest(Arr.RADARR))
            val rKey = p.field("Radarr API key", manualR?.apiKey, password = true)
            fun found(arr: Arr, ok: Boolean, manual: ManualArr?) =
                if (!ok) null else if (manual != null) "${arr.label} connected ✓" else "${arr.label} found through Seerr ✓"
            p.status(listOfNotNull(found(Arr.SONARR, sonarr, manualS), found(Arr.RADARR, radarr, manualR)).joinToString("   "))
            p.primary("Save", R.drawable.ic_cin_check) {
                val entries = listOf(Triple(Arr.SONARR, sUrl, sKey), Triple(Arr.RADARR, rUrl, rKey)).map { (arr, url, key) ->
                    val k = key.text.toString().trim()
                    Triple(arr, CinemaSettings.cleanUrl(url.text.toString()), k)
                }
                p.busy("Checking…")
                bg({
                    entries.firstNotNullOfOrNull { (arr, url, key) ->
                        when {
                            key.isEmpty() -> null
                            url == null -> "Enter ${arr.label}'s address as well as its key."
                            else -> ArrSetup.check(arr, ManualArr(url, key))
                        }
                    }
                }) { error ->
                    if (token != pageToken) return@bg
                    if (error != null) { p.done(error); return@bg }
                    entries.forEach { (arr, url, key) -> settings.setManualArr(arr, if (key.isEmpty() || url == null) null else ManualArr(url, key)) }
                    ArrSetup.forget(); changed = true
                    advance(::clientStep)
                }
            }
            p.secondary(if (settingsMode) "Cancel" else "Skip") { advance(::clientStep) }
        }
    }

    private fun clientStep() {
        val p = page(step(5), "Your torrent client", "Looking at the download clients Sonarr and Radarr use…")
        backTo = if (settingsMode) ::overview else ::arrStep
        val token = pageToken
        bg({ queue.detectClients().map { it to (it.config?.let { c -> queue.needsLogin(c) } ?: false) } }) { found ->
            if (token != pageToken) return@bg
            if (found.isEmpty()) {
                p.body("No torrent client found. Cinema needs Sonarr or Radarr (set up through Seerr, or in the previous step) to find it. " +
                    "Requests still work without it.")
            } else {
                p.body("Download progress works with any client. Cinema can also move a download to the front of the queue or start it " +
                    "at once in qBittorrent, Transmission and Deluge.")
                found.forEach { (client, needsLogin) ->
                    val config = client.config
                    val kindName = config?.kind?.label ?: client.listed.implementation
                    val state = when {
                        config == null -> "Progress only"
                        needsLogin -> "Needs your sign-in for the download controls"
                        else -> "Ready ✓"
                    }
                    val row = p.row("${client.listed.name} · $kindName", "${client.listed.host} · $state")
                    if (config != null) row.button(if (needsLogin) "Sign in" else "Sign in again", accent = needsLogin) {
                        DownloadClientSignInSheet(activity, infoSheet).show(config.kind, { u, pw -> queue.signIn(config, u, pw) }) {
                            if (token == pageToken) clientStep()
                        }
                    }
                }
            }
            p.primary(if (settingsMode) "Done" else "Continue", R.drawable.ic_cin_chev) { advance(::regionStep) }
        }
    }

    private fun regionStep() {
        val p = page(step(6), "Where are you watching?", "Cinema shows what is streaming on Netflix, Prime Video, Disney+ and the rest in your country.")
        backTo = if (settingsMode) ::overview else if (seerr.hasServer) ::clientStep else ::seerrStep
        val field = p.field("Two-letter country code", settings.region)
        val common = p.chips()
        listOf("GB", "IE", "US", "CA", "AU", "NZ", "DE", "FR", "ES", "IT", "NL", "SE").forEach { code ->
            common.chip(Locale("", code).getDisplayCountry(Locale.ENGLISH)) { field.setText(code) }
        }
        p.primary(if (settingsMode) "Save" else "Finish", R.drawable.ic_cin_check) {
            val code = field.text.toString().trim().uppercase(Locale.ROOT)
            if (!code.matches(Regex("[A-Z]{2}"))) { p.status("Use a two-letter country code, like GB or US."); return@primary }
            if (code != settings.region) changed = true
            settings.region = code; Catalog.country = code
            if (settingsMode) overview() else close()
        }
    }

    private fun advancedStep() {
        val p = page("ADVANCED", "Helper services", "Optional services that run next to Seerr. Leave these blank unless you run them.")
        backTo = ::overview
        val helper = p.field("Request helper address", settings.requestHelperUrl)
        p.note("Watches requests on the server, retries searches, and reports why a request is stuck.")
        val stream = p.field("Stream service address", settings.streamServiceUrl)
        p.note("Plays a film before it has downloaded. Adds Stream now to title pages.")
        p.primary("Save", R.drawable.ic_cin_check) {
            settings.requestHelperUrl = helper.text.toString(); settings.streamServiceUrl = stream.text.toString()
            changed = true; overview()
        }
        p.secondary("Cancel") { overview() }
    }

    private fun musicStep() {
        val p = page("MUSIC", "Music server", "A Subsonic server (Navidrome, Gonic, Airsonic) adds Music to the menu.")
        backTo = ::integrationsStep
        val current = settings.subsonic
        val address = p.field("Music server address", current?.baseUrl)
        val user = p.field("Username", current?.username)
        val password = p.field("Password", null, password = true)
        val key = p.field("API key (instead of a password)", null, password = true)
        p.note("Leave the password blank to keep the saved one. Your password never leaves this TV.")
        val token = pageToken
        p.primary("Connect", R.drawable.ic_cin_check) {
            val a = address.text.toString().trim(); val u = user.text.toString().trim()
            val pw = password.text.toString().ifEmpty { if (key.text.isEmpty()) current?.password.orEmpty() else "" }
            val k = key.text.toString().ifEmpty { if (password.text.isEmpty()) current?.apiKey.orEmpty() else "" }
            if (a.isEmpty()) { p.status("Enter the music server's address."); return@primary }
            if (k.isEmpty() && (u.isEmpty() || pw.isEmpty())) { p.status("Enter a username and password, or an API key."); return@primary }
            val config = SubsonicConfig(SubsonicApi.normalize(a), u, pw, k)
            p.busy("Connecting…")
            bg({ SubsonicClient(config).signIn() }) { result ->
                if (token != pageToken) return@bg
                when (result) {
                    SignIn.OK -> { settings.subsonic = config; settings.setOn(Integration.MUSIC, true); changed = true; integrationsStep() }
                    SignIn.WRONG_CREDENTIALS -> p.done("The server turned down that sign-in.")
                    SignIn.NEEDS_API_KEY -> p.done("This server needs an API key. Make one in its settings.")
                    SignIn.NOT_SUBSONIC -> p.done("That address is not a Subsonic server.")
                    else -> p.done("Couldn't reach $a. Check the address.")
                }
            }
        }
        if (current != null) p.secondary("Forget server") { settings.subsonic = null; changed = true; integrationsStep() }
        p.secondary("Cancel") { integrationsStep() }
    }

    private fun suggestashowStep() {
        val p = page("SUGGESTASHOW", "Suggestashow server", "Your own server works out Picked for you from everything watched on Jellyfin.")
        backTo = ::integrationsStep
        val address = p.field("Suggestashow address", settings.suggestashowUrl)
        p.note("Cinema sends this server your Jellyfin sign-in and which picks appeared. Use a server you trust.")
        val token = pageToken
        p.primary("Connect", R.drawable.ic_cin_check) {
            val a = CinemaSettings.cleanUrl(address.text.toString())
            if (a == null) { p.status("Enter the server's address."); return@primary }
            p.busy("Connecting…")
            bg({ com.danielportelabyrne.cinema.data.movies.SuggestashowClient.reachable(a) }) { ok ->
                if (token != pageToken) return@bg
                if (ok == true) { settings.suggestashowUrl = a; settings.setOn(Integration.SUGGESTASHOW, true); changed = true; integrationsStep() }
                else p.done("Couldn't reach suggestashow at $a.")
            }
        }
        if (settings.suggestashowUrl != null) p.secondary("Forget server") {
            settings.suggestashowUrl = null; settings.setOn(Integration.SUGGESTASHOW, false); changed = true; integrationsStep()
        }
        p.secondary("Cancel") { integrationsStep() }
    }

    // --- VR Experiences ------------------------------------------------------------------------------

    private val vrSettings by lazy { com.danielportelabyrne.cinema.data.vr.VrSettings(AndroidPlatform(activity)) }

    /** Everything VR Experiences needs, on one page. Nothing here is asked of any server until a button is pressed. */
    private fun vrStep() {
        val vr = vrSettings
        val p = page("VR EXPERIENCES", "VR Experiences", "Immersive 180° and 360° videos: browse and preview them here, keep them on your server, " +
            "and watch them in Cinema VR on a Meta Quest.")
        backTo = ::integrationsStep
        val token = pageToken
        p.row("Experiences in the menu", if (settings.isOn(Integration.VR_EXPERIENCES)) "On" else "Off: hidden, and nothing is fetched")
            .button(toggleLabel(Integration.VR_EXPERIENCES)) { settings.setOn(Integration.VR_EXPERIENCES, !settings.isOn(Integration.VR_EXPERIENCES)); changed = true; vrStep() }

        val service = p.row("Download service", vr.acquisitionUrl?.let { "$it · not checked yet" } ?: "Not set up: needed to keep experiences on your server")
        service.button(if (vr.acquisitionUrl == null) "Set up" else "Change") { vrServiceStep() }
        if (vr.acquisitionUrl != null) service.button("Test") {
            service.detail.text = "Checking…"
            bg({ vr.acquisitionClient()?.health() }) { h ->
                if (token != pageToken || h == null) return@bg
                service.detail.text = h.message + (h.storage?.let { s -> " · ${com.danielportelabyrne.cinema.data.vr.VrActions.size(s.freeBytes)} free · library ${com.danielportelabyrne.cinema.data.vr.VrActions.size(s.libraryBytes)} in ${s.libraryCount}" } ?: "") +
                    (h.torrentClient?.let { " · torrents via $it" } ?: "") + if (h.ok && !h.jellyfinLibrary) " · the Jellyfin VR library isn't set up yet" else ""
            }
        }

        val library = p.row("Jellyfin VR library", "\"${vr.libraryName}\" · a Home videos library apart from films and series")
        library.button("Check") {
            library.detail.text = "Checking…"
            bg({ com.danielportelabyrne.cinema.data.vr.JellyfinVrProvider(jellyfin.vrGateway(), { vr.libraryName }).health() }) { h ->
                if (token == pageToken) library.detail.text = h.message
            }
        }

        val quality = p.row("Quality to keep", vr.quality.label)
        quality.button("Change") {
            val all = com.danielportelabyrne.cinema.data.vr.QualityPreference.entries
            vr.quality = all[(all.indexOf(vr.quality) + 1) % all.size]; quality.detail.text = vr.quality.label
        }

        p.note("Providers: each says what it can do. Nothing is scraped, and nothing is ever bought for you.")
        vr.providers(if (jellyfin.isConnected) jellyfin.vrGateway() else null).forEach { provider ->
            val row = p.row(provider.name, (if (vr.providerOn(provider.id)) "On · " else "Off · ") + provider.limitations.ifBlank { provider.capabilities.joinToString { it.name.lowercase() } })
            row.button("Test") {
                row.detail.text = "Checking…"
                bg({ provider.health() }) { h -> if (token == pageToken) row.detail.text = h.message + (h.latencyMs?.let { " · $it ms" } ?: "") }
            }
            row.button(if (vr.providerOn(provider.id)) "Turn off" else "Turn on") { vr.setProviderOn(provider.id, !vr.providerOn(provider.id)); changed = true; vrStep() }
            if (provider is com.danielportelabyrne.cinema.data.vr.DeoVrProvider) row.button("Remove", danger = true) {
                vr.deoVrSources.firstOrNull { "deovr-" + com.danielportelabyrne.cinema.data.vr.DeoVrProvider.shortHash(it.catalogUrl) == provider.id }?.let { vr.removeDeoVrSource(it) }
                changed = true; vrStep()
            }
        }
        p.row("DeoVR-format catalogue", "A site that publishes its own catalogue in DeoVR's JSON format").button("Add") { vrDeoVrStep() }
        com.danielportelabyrne.cinema.data.vr.Studios.ALL.forEach { s -> p.row(s.name, s.policy) }
        p.row("Server transcoding for the headset", if (vr.allowServerTranscode) "Allowed" else "Off: an 8K file is never converted in real time")
            .button(if (vr.allowServerTranscode) "Turn off" else "Allow") { vr.allowServerTranscode = !vr.allowServerTranscode; vrStep() }
        p.primary("Done", R.drawable.ic_cin_check) { integrationsStep() }
    }

    private fun vrServiceStep() {
        val vr = vrSettings
        val p = page("VR EXPERIENCES", "Download service", "The small service that keeps VR experiences on your server (server/vr-acquisition). " +
            "Downloads carry on with the TV off, and the headset sees the same list.")
        backTo = ::vrStep
        val address = p.field("Address, for example http://192.168.1.20:5058", vr.acquisitionUrl)
        val secret = p.field(if (vr.acquisitionToken != null) "Token (saved; leave blank to keep it)" else "Token (VR_API_TOKEN)", null, password = true)
        val token = pageToken
        p.primary("Connect", R.drawable.ic_cin_check) {
            val a = CinemaSettings.cleanUrl(address.text.toString())
            if (a == null) { p.status("Enter the service's address."); return@primary }
            val t = secret.text.toString().ifBlank { vr.acquisitionToken }
            p.busy("Connecting…")
            bg({ com.danielportelabyrne.cinema.data.vr.VrAcquisitionClient(a, t).let { c -> c.health() to c.list() } }) { (h, list) ->
                if (token != pageToken) return@bg
                if (list is com.danielportelabyrne.cinema.data.vr.VrAcquisitionClient.Outcome.Ok) {
                    vr.acquisitionUrl = a; if (secret.text.isNotBlank()) vr.acquisitionToken = secret.text.toString(); changed = true; vrStep()
                } else p.done((list as com.danielportelabyrne.cinema.data.vr.VrAcquisitionClient.Outcome.Failed).reason + if (!h.ok) " (${h.message})" else "")
            }
        }
        if (vr.acquisitionUrl != null) p.secondary("Forget service") { vr.acquisitionUrl = null; vr.acquisitionToken = null; changed = true; vrStep() }
        p.secondary("Cancel") { vrStep() }
    }

    private fun vrDeoVrStep() {
        val vr = vrSettings
        val p = page("VR EXPERIENCES", "DeoVR-format catalogue", "Its address usually ends in /deovr. This is a site's own feed, not DeoVR's app catalogue.")
        backTo = ::vrStep
        val name = p.field("Name", null)
        val address = p.field("Catalogue address", null)
        val login = p.field("Sign-in (only if the site gives one)", null)
        val password = p.field("Password", null, password = true)
        var keep = false
        val keepRow = p.row("This site's terms let me keep copies", "No: experiences stream only")
        keepRow.button("Change") { keep = !keep; keepRow.detail.text = if (keep) "Yes: experiences can be kept on the server" else "No: experiences stream only" }
        val token = pageToken
        p.primary("Add", R.drawable.ic_cin_check) {
            val a = address.text.toString().trim()
            if (!a.startsWith("http")) { p.status("Enter an http(s) address."); return@primary }
            val source = com.danielportelabyrne.cinema.data.vr.DeoVrSource(name.text.toString().ifBlank { a.substringAfter("://").substringBefore('/') }, a,
                login.text.toString().ifBlank { null }, keep)
            p.busy("Reading the catalogue…")
            val pw = password.text.toString().ifBlank { null }
            bg({ com.danielportelabyrne.cinema.data.vr.DeoVrProvider(source, com.danielportelabyrne.cinema.data.vr.VrHttp.DEFAULT, { pw }).health() }) { h ->
                if (token != pageToken) return@bg
                if (h.ok) { vr.addDeoVrSource(source, pw); changed = true; vrStep() } else p.done(h.message)
            }
        }
        p.secondary("Cancel") { vrStep() }
    }

    private fun libraryOrderStep() {
        val p = page("SETTINGS", "Library order", "How My library lists your films and series.")
        backTo = ::overview
        val current = settings.libraryOrder
        LibraryOrder.entries.forEach { order ->
            p.row(order.label, order.detail).button(if (order == current) "In use ✓" else "Use", accent = order != current) {
                if (order != current) { settings.libraryOrder = order; changed = true }
                overview()
            }
        }
        p.secondary("Cancel") { overview() }
    }

    private fun integrationsStep() {
        val p = page("SETTINGS", "Integrations", "Optional services Cinema can add to the menu and to title pages. Switch off any you do not use.")
        backTo = ::overview
        Integration.entries.forEach { integration ->
            val row = p.row(integration.label, integrationDetail(integration))
            if (integration == Integration.MUSIC) row.button(if (settings.subsonic == null) "Set up" else "Server") { musicStep() }
            if (integration == Integration.STREMIO) row.button(if (settings.stremioKey == null) "Link" else "Open") { stremioStep() }
            if (integration == Integration.SUGGESTASHOW) row.button(if (settings.suggestashowUrl == null) "Set up" else "Server") { suggestashowStep() }
            if (integration == Integration.VR_EXPERIENCES) row.button("Settings") { vrStep() }
            row.button(toggleLabel(integration)) {
                settings.setOn(integration, !settings.isOn(integration)); changed = true
                row.detail.text = integrationDetail(integration)
                row.lastButton?.label?.text = toggleLabel(integration)
            }
        }
        p.primary("Done", R.drawable.ic_cin_check) { overview() }
    }

    // --- Stremio -------------------------------------------------------------------------------------

    private val STREMIO_LIST_LIMIT = 150
    private val stremio = com.danielportelabyrne.cinema.data.stremio.StremioClient()

    private fun filmCount(n: Int) = if (n == 1) "1 film" else "$n films"
    private fun seriesCount(n: Int) = if (n == 1) "1 series" else "$n series"

    private fun stremioStep() {
        val key = settings.stremioKey
        if (key == null) stremioIntroStep() else stremioLibraryStep(key)
    }

    private fun stremioIntroStep() {
        val p = page("STREMIO", "Stremio library", "Bring the films you saved in Stremio over to Cinema. You approve it once on your phone, so there is no typing on the TV.")
        backTo = ::integrationsStep
        p.primary("Port library from Stremio?", R.drawable.ic_cin_check) { stremioLinkStep() }
        p.secondary("Back") { integrationsStep() }
    }

    /** A code and QR picture; the phone approves it, and this page is waiting (up to ten minutes) for that. */
    private fun stremioLinkStep() {
        val p = page("STREMIO", "Link your account", null)
        backTo = ::stremioStep
        val token = pageToken
        p.status("Getting a code from Stremio…")
        bg({ stremio.createLink() }) { link ->
            if (token != pageToken) return@bg
            if (link == null) {
                p.status("Couldn't reach Stremio. Check the internet and try again.")
                p.primary("Try again", null) { stremioLinkStep() }
                p.secondary("Cancel") { stremioStep() }
                return@bg
            }
            p.status("Waiting for your phone…")
            p.body("Point your phone's camera at the picture and sign in to Stremio on the page that opens. No camera? Go to link.stremio.com and type this code:")
            p.column.addView(Cinema.text(activity, link.code, 72, Cinema.TERRA, serif = true, weight = 600))
            val qr = android.widget.ImageView(activity).apply {
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER; setBackgroundColor(android.graphics.Color.WHITE)
                setPadding(px(16), px(16), px(16), px(16))
            }
            p.column.addView(qr, LinearLayout.LayoutParams(px(320), px(320)).apply { topMargin = px(24) })
            com.danielportelabyrne.cinema.ui.RemoteImages.shared(activity).load(link.qr, maxWidth = px(640), tag = this) { b -> if (token == pageToken) qr.setImageBitmap(b) }
            p.secondary("Cancel") { stremioStep() }
            pool.execute {
                val deadline = System.currentTimeMillis() + 10 * 60_000L
                while (System.currentTimeMillis() < deadline && token == pageToken) {
                    val key = stremio.readLink(link.code)
                    if (key != null) {
                        ui.post { if (token == pageToken) { settings.stremioKey = key; changed = true; stremioStep() } }
                        return@execute
                    }
                    try { Thread.sleep(3000) } catch (_: InterruptedException) { return@execute }
                }
                ui.post { if (token == pageToken) p.status("That code timed out. Press Cancel and try again.") }
            }
        }
    }

    /** Linked: the saved films as a list, with the button that copies the unwatched ones into the Watchlist. */
    private fun stremioLibraryStep(key: String) {
        val p = page("STREMIO", "Stremio library", null)
        backTo = ::integrationsStep
        val token = pageToken
        p.status("Loading your Stremio library…")
        var shows: List<com.danielportelabyrne.cinema.data.stremio.StremioFilm> = emptyList()
        bg({ shows = stremio.savedSeries(key).orEmpty(); stremio.films(key).let { it to (it == null && stremio.keyRejected(key)) } }) { (films, rejected) ->
            if (token != pageToken) return@bg
            if (rejected) { settings.stremioKey = null; changed = true; stremioIntroStep(); return@bg }
            if (films == null) {
                p.status("Couldn't reach Stremio just now.")
                p.primary("Try again", null) { stremioStep() }
                p.secondary("Back") { integrationsStep() }
                return@bg
            }
            val toWatch = films.filter { !it.watched }
            p.status("")
            p.body("${filmCount(films.size)} saved in Stremio, ${toWatch.size} not watched yet, and ${seriesCount(shows.size)}. " +
                "Importing adds the films you haven't watched, or your series, to your Watchlist.")
            p.primary("Import to my watchlist", R.drawable.ic_cin_check) {
                val added = settings.addToWatchlist(toWatch.map { com.danielportelabyrne.cinema.data.movies.WatchlistFilm(it.imdbId, it.name, it.year, it.poster) })
                if (added > 0) changed = true
                p.done(if (added > 0) "Added ${filmCount(added)} to your Watchlist. Find it in My library." else "Your Watchlist already has all of them.")
            }
            // Series are added whether or not an episode has been watched: a series saved in Stremio is one being followed.
            if (shows.isNotEmpty()) p.secondary("Import my series to my watchlist") {
                val added = settings.addToWatchlist(shows.map { com.danielportelabyrne.cinema.data.movies.WatchlistFilm(it.imdbId, it.name, it.year, it.poster, com.danielportelabyrne.cinema.data.movies.Kind.SHOW) })
                if (added > 0) changed = true
                p.done(if (added > 0) "Added ${seriesCount(added)} to your Watchlist." else "Your Watchlist already has all of them.")
            }
            p.secondary("Add-ons from Stremio") { stremioAddonsStep(key) }
            p.secondary("Refresh") { stremioStep() }
            p.secondary("Disconnect Stremio") {
                settings.stremioKey = null; settings.stremioAddons = emptyList(); changed = true
                integrationsStep()
            }
            p.secondary("Back") { integrationsStep() }
            films.take(STREMIO_LIST_LIMIT).forEach { stremioFilmLine(p, it) }
            if (films.size > STREMIO_LIST_LIMIT) {
                p.column.addView(Cinema.text(activity, "…and ${films.size - STREMIO_LIST_LIMIT} more", 22, Cinema.DIM), LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(14) })
            }
        }
    }

    /** The add-ons installed in the owner's Stremio account, and the button that ports them to Cinema. */
    private fun stremioAddonsStep(key: String) {
        val p = page("STREMIO", "Add-ons from Stremio", null)
        backTo = { stremioStep() }
        val token = pageToken
        p.status("Loading your add-ons…")
        bg({ stremio.addons(key).let { it to (it == null && stremio.keyRejected(key)) } }) { (addons, rejected) ->
            if (token != pageToken) return@bg
            if (rejected) { settings.stremioKey = null; settings.stremioAddons = emptyList(); changed = true; stremioIntroStep(); return@bg }
            if (addons == null) {
                p.status("Couldn't reach Stremio just now.")
                p.primary("Try again", null) { stremioAddonsStep(key) }
                p.secondary("Back") { stremioStep() }
                return@bg
            }
            p.status("")
            p.body("${addons.size} installed in Stremio, ${addons.count { it.streams }} of them with streams. Porting keeps them on this TV; they are asked for copies when you press Play or Stream now.")
            p.primary("Port ${addons.size} add-ons", R.drawable.ic_cin_check) {
                settings.stremioAddons = addons
                changed = true
                p.done("Ported ${addons.size} add-ons. Cinema asks the ones that stream for copies when you press Play or Stream now.")
            }
            p.secondary("Back") { stremioStep() }
            addons.forEach { stremioAddonLine(p, it) }
        }
    }

    private fun stremioAddonLine(p: Page, addon: com.danielportelabyrne.cinema.data.stremio.StremioAddon) {
        val rest = Cinema.glass(activity, 30f)
        val line = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; isFocusable = true; clipChildren = false; clipToPadding = false
            setPadding(px(36), px(18), px(28), px(18)); background = rest
        }
        line.addView(Cinema.text(activity, addon.name, 30, Cinema.CREAM, weight = 600).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        line.addView(Cinema.text(activity, listOfNotNull(addon.types.joinToString(", ").ifBlank { null }, if (addon.streams) "Streams" else "No streams").joinToString("  ·  "), 22, Cinema.MUTED),
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(2) })
        line.setOnFocusChangeListener { v, focused ->
            v.background = if (focused) GradientDrawable().apply { cornerRadius = px(30).toFloat(); setColor(0xFF7A5C42.toInt()) } else rest
        }
        p.column.addView(line, LinearLayout.LayoutParams(px(1500), -2).apply { topMargin = px(12) })
    }

    private fun stremioFilmLine(p: Page, film: com.danielportelabyrne.cinema.data.stremio.StremioFilm) {
        val rest = Cinema.glass(activity, 30f)
        val line = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; isFocusable = true; clipChildren = false; clipToPadding = false
            setPadding(px(36), px(18), px(28), px(18)); background = rest
        }
        line.addView(Cinema.text(activity, film.name, 30, Cinema.CREAM, weight = 600).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        line.addView(Cinema.text(activity, listOfNotNull(film.year?.toString(), if (film.watched) "Watched" else "Not watched yet").joinToString("  ·  "), 22, Cinema.MUTED),
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(2) })
        line.setOnFocusChangeListener { v, focused ->
            v.background = if (focused) GradientDrawable().apply { cornerRadius = px(30).toFloat(); setColor(0xFF7A5C42.toInt()) } else rest
        }
        p.column.addView(line, LinearLayout.LayoutParams(px(1500), -2).apply { topMargin = px(12) })
    }

    private fun toggleLabel(integration: Integration) = if (settings.isOn(integration)) "Turn off" else "Turn on"

    private fun integrationDetail(integration: Integration): String {
        if (!settings.isOn(integration)) return "Off · ${integration.summary}"
        return when (integration) {
            Integration.LETTERBOXD -> LetterboxdRepository.followingCount(activity).let { n ->
                if (n == 0) "On · follow people from the Letterboxd page" else "On · following $n, managed from the Letterboxd page"
            }
            Integration.MUSIC -> settings.subsonic?.let { "On · ${it.baseUrl}" + if (it.username.isNotBlank()) " · ${it.username}" else "" }
                ?: "On · set up a server to add Music to the menu"
            Integration.STREMIO -> if (settings.stremioKey != null) "On · linked, open it to see and import your saved films" else "On · press Link to port your Stremio library"
            Integration.SUGGESTASHOW -> settings.suggestashowUrl?.let { "On · $it" } ?: "On · set up a server to use it for Picked for you"
            Integration.VR_EXPERIENCES -> vrSettings.acquisitionUrl?.let { "On · downloads through $it" } ?: "On · Experiences is in the menu; set up the download service to keep videos"
        }
    }

    // --- Settings overview ---------------------------------------------------------------------------

    private fun overview() {
        if (afterStep != null) { afterStep = null; changed = false; close(); return }
        val p = page("SETTINGS", "Settings", null)
        backTo = null
        val token = pageToken
        val jf = p.row("Jellyfin", if (jellyfin.isConnected) jellyfin.server else "Not signed in")
        jf.button("Change") { jellyfinServer() }
        bg({ if (jellyfin.isConnected) jellyfin.userName() else null }) { name -> if (token == pageToken && name != null) jf.detail.text = "${jellyfin.server} · $name" }

        val se = p.row("Seerr", when { !seerr.hasServer -> "Off"; seerr.isSignedIn -> seerr.server; else -> "${seerr.server} · not signed in" })
        se.button(if (seerr.hasServer) "Change" else "Set up") { seerrStep() }

        if (seerr.hasServer) {
            val manual = listOfNotNull(settings.manualArr(Arr.SONARR)?.let { "Sonarr" }, settings.manualArr(Arr.RADARR)?.let { "Radarr" })
            val arr = p.row("Sonarr and Radarr", if (manual.isEmpty()) "Through Seerr" else "${manual.joinToString(" and ")} entered here")
            arr.button("Change") { arrStep() }
            p.row("Torrent client", "Download controls for qBittorrent, Transmission and Deluge").button("Check") { clientStep() }
        }

        p.row("Country", Locale("", settings.region).getDisplayCountry(Locale.ENGLISH)).button("Change") { regionStep() }

        p.row("Library order", settings.libraryOrder.label).button("Change") { libraryOrderStep() }

        val on = Integration.entries.filter { settings.isOn(it) }.map { it.label }
        p.row("Integrations", if (on.isEmpty()) "None switched on" else on.joinToString(", ") + " on").button("Change") { integrationsStep() }

        val extras = listOfNotNull(settings.requestHelperUrl?.let { "request helper" }, settings.streamServiceUrl?.let { "stream service" })
        p.row("Helper services", if (extras.isEmpty()) "None" else extras.joinToString(" and ").replaceFirstChar { it.uppercase() })
            .button("Change") { advancedStep() }

        updates?.let { up ->
            val build = up.updater.currentBuild
            fun how() = if (up.updater.auto) "updates install by themselves" else "you're asked before each update"
            val row = p.row("Updates", "Cinema build $build · ${how()}")
            row.button("Check for updates") {
                row.detail.text = "Checking for a newer build…"
                up.checkNow { u, reached ->
                    if (token != pageToken) return@checkNow
                    when {
                        u != null -> {
                            row.detail.text = listOfNotNull("Build ${u.build} is ready", com.danielportelabyrne.cinema.data.update.UpdateCheck.headline(u)).joinToString(" · ")
                            up.offer(u)
                        }
                        !reached -> row.detail.text = "Couldn't reach GitHub just now · build $build"
                        else -> row.detail.text = "Up to date · build $build · ${how()}"
                    }
                }
            }
            row.button(if (up.updater.auto) "Turn off automatic" else "Turn on automatic") {
                up.updater.auto = !up.updater.auto
                row.lastButton?.label?.text = if (up.updater.auto) "Turn off automatic" else "Turn on automatic"
                row.detail.text = "Cinema build $build · ${how()}"
            }
        }

        val hidden = com.danielportelabyrne.cinema.data.movies.HiddenTitles(AndroidPlatform(activity))
        val hiddenScope = jellyfin.ownerScope
        val hiddenNone = "None. Hold OK on a title to hide it from every list"
        val hiddenCount = hidden.count(hiddenScope)
        val hiddenRow = p.row("Hidden titles", if (hiddenCount == 0) hiddenNone else "$hiddenCount hidden from every list")
        if (hiddenCount > 0) hiddenRow.button("Show them again") {
            hidden.clear(hiddenScope); changed = true
            hiddenRow.detail.text = "All shown again. $hiddenNone"
        }

        p.row("Save sign-in", "Download your settings and sign-ins to your phone, to restore after an update or reinstall")
            .button("Save to phone") { phoneStep(PhoneKind.SAVE, back = ::overview) }

        p.row("Reset", "Forget every server, sign-in and setting on this TV").button("Reset everything", danger = true) { confirmReset() }
        p.primary("Done", R.drawable.ic_cin_check) { close() }
    }

    /** Reset is a page like the rest of setup: the owner confirms it, or goes back to Settings. */
    private fun confirmReset() {
        val p = page("SETTINGS", "Reset everything?", "This TV forgets Jellyfin, Seerr, Sonarr, Radarr, download-client logins and the " +
            "country. Your servers are not changed. If you saved a file with Save sign-in, you can restore from it afterwards.")
        backTo = ::overview
        p.primary("Reset", R.drawable.ic_cin_check) {
            jellyfin.forget(); seerr.setServer(null); settings.reset(); ArrSetup.forget()
            LetterboxdRepository.forgetFollowing(activity)
            startFirstRun()
        }
        p.secondary("Cancel") { overview() }
    }

    private fun step(n: Int) = if (settingsMode) "SETTINGS" else "STEP $n OF 6"

    // --- Building pages ------------------------------------------------------------------------------

    private fun <T> bg(work: () -> T, then: (T) -> Unit) {
        try { pool.execute { val result = runCatching(work).getOrNull(); @Suppress("UNCHECKED_CAST") ui.post { then(result as T) } } }
        catch (_: java.util.concurrent.RejectedExecutionException) { }
    }

    private fun px(mock: Int) = Cinema.px(activity, mock)

    private fun page(eyebrow: String?, title: String, body: String?): Page {
        pageToken++
        // Any page leaves the QR of the page before it, so that pairing stops answering.
        phone.close()
        host.removeAllViews()
        host.visibility = View.VISIBLE
        host.setBackgroundColor(Cinema.BG)
        // The same page rules as the home screen: whatever takes focus is brought in view, and the top is reachable again.
        val scroll = CinemaContentScrollView(activity).apply { isFillViewport = true; isFocusable = false; isVerticalScrollBarEnabled = false; clipChildren = false }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false
            setPadding(px(200), px(110), px(200), px(110))
        }
        scroll.addView(column, FrameLayout.LayoutParams(-1, -2))
        host.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        eyebrow?.let { column.addView(Cinema.text(activity, it, 22, Cinema.TERRA, weight = 600, tracking = 0.2f, caps = true)) }
        column.addView(Cinema.text(activity, title, 84, Cinema.CREAM, serif = true, tracking = -0.02f), LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(10) })
        val page = Page(column)
        body?.let { page.body(it) }
        // Focus the first thing that takes it once the page has laid out (fields, then buttons).
        val token = pageToken
        column.post { if (token == pageToken && host.findFocus() == null) page.firstFocus()?.requestFocus() }
        return page
    }

    private inner class Page(val column: LinearLayout) {
        private var bodyView: TextView? = null
        private var statusView: TextView? = null
        private var buttons: LinearLayout? = null
        private val focusables = ArrayList<View>()
        var primaryButton: CinemaButton? = null

        fun firstFocus(): View? = focusables.firstOrNull { it.isShown && it.isEnabled }

        fun body(text: String) {
            val view = bodyView ?: Cinema.text(activity, "", 30, Cinema.MUTED).apply { setLineSpacing(0f, 1.25f); maxWidth = px(1500) }
                .also { bodyView = it; column.addView(it, insertAt(), LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(22); bottomMargin = px(14) }) }
            view.text = text
        }

        fun note(text: String) {
            column.addView(Cinema.text(activity, text, 22, Cinema.DIM).apply { maxWidth = px(1500) }, insertAt(), LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(6) })
        }

        fun field(hint: String, value: String?, password: Boolean = false): EditText {
            val rest = activity.getColor(R.color.btn_brown_on)
            val edit = EditText(activity).apply {
                this.hint = hint; setText(value.orEmpty())
                inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                // After inputType: a password type swaps in a monospace face, which would clash with the rest.
                Cinema.style(this, 30, Cinema.CREAM); setHintTextColor(Cinema.DIM)
                maxLines = 1; isSingleLine = true
                // isSingleLine replaces the password mask.
                if (password) transformationMethod = PasswordTransformationMethod.getInstance()
                imeOptions = (if (password) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT) or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                setPadding(px(40), 0, px(40), 0)
                background = GradientDrawable().apply { cornerRadius = px(52).toFloat(); setColor(rest) }
                setOnFocusChangeListener { v, focused -> (v.background as GradientDrawable).setColor(if (focused) 0xFF7A5C42.toInt() else rest) }
            }
            // The phone button beside the box, and the box follows the phone while it is connected.
            column.addView(phoneRow(activity, edit, px(1100), px(104), px(18)), insertAt(), LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(20) })
            bindPhone(edit, fieldIdFor(hint), hint, secret = password)
            focusables += edit
            return edit
        }

        /** A horizontally scrolling line of small buttons (found servers, countries). */
        fun chips(): Chips {
            val inner = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false; clipToPadding = false; setPadding(px(4), px(18), px(40), px(18)) }
            val scroller = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; clipChildren = false; clipToPadding = false; addView(inner) }
            column.addView(scroller, insertAt(), LinearLayout.LayoutParams(-1, -2))
            return Chips(inner)
        }

        inner class Chips(private val inner: LinearLayout) {
            fun chip(label: String, onClick: () -> Unit): CinemaButton = CinemaButton(activity, CinemaButton.Kind.GLASS, label, null, small = true).apply {
                setOnClickListener { onClick() }
                inner.addView(this, LinearLayout.LayoutParams(-2, px(64)).apply { if (inner.childCount > 0) marginStart = px(14) })
                focusables += this
            }
        }

        /** One line of the Settings overview (or a found client): a name, a detail line, and buttons on the right. */
        fun row(name: String, detail: String): Row {
            val line = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false
                setPadding(px(36), px(22), px(28), px(22)); background = Cinema.glass(activity, 30f)
            }
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(Cinema.text(activity, name, 30, Cinema.CREAM, weight = 600))
            val detailView = Cinema.text(activity, detail, 23, Cinema.MUTED).apply { maxLines = 2 }
            texts.addView(detailView, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(4) })
            line.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            column.addView(line, insertAt(), LinearLayout.LayoutParams(px(1500), -2).apply { topMargin = px(16) })
            return Row(line, detailView)
        }

        inner class Row(private val line: LinearLayout, val detail: TextView) {
            /** The button added last, so a toggle can relabel itself. */
            var lastButton: CinemaButton? = null
                private set

            fun button(label: String, accent: Boolean = false, danger: Boolean = false, onClick: () -> Unit): Row {
                val kind = when { danger -> CinemaButton.Kind.DANGER; accent -> CinemaButton.Kind.TERRA; else -> CinemaButton.Kind.GLASS }
                val b = CinemaButton(activity, kind, label, null, small = true).apply { setOnClickListener { onClick() } }
                line.addView(b, LinearLayout.LayoutParams(-2, px(64)).apply { marginStart = px(16) })
                focusables += b
                lastButton = b
                return this
            }
        }

        /** A QR code large enough to scan from across the room. */
        fun qr(text: String) {
            val image = ImageView(activity).apply { setImageBitmap(PhoneQr.bitmap(text)); contentDescription = "QR code for your phone" }
            column.addView(image, insertAt(), LinearLayout.LayoutParams(px(380), px(380)).apply { topMargin = px(16) })
        }

        fun status(text: String) {
            val view = statusView ?: Cinema.text(activity, "", 24, 0xFFE8C27A.toInt()).apply { maxWidth = px(1500) }
                .also { statusView = it; column.addView(it, insertAt(), LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(18) }) }
            view.text = text
            view.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }

        /** Shows [text] and greys the buttons out while a check runs. */
        fun busy(text: String) { status(text); setButtonsEnabled(false) }
        fun done(text: String) { status(text); setButtonsEnabled(true) }
        private fun setButtonsEnabled(on: Boolean) { buttons?.let { b -> (0 until b.childCount).forEach { b.getChildAt(it).isEnabled = on } } }

        fun primary(label: String, icon: Int?, onClick: () -> Unit) {
            primaryButton = button(CinemaButton.Kind.TERRA, label, icon, onClick)
        }

        fun secondary(label: String, onClick: () -> Unit) { button(CinemaButton.Kind.GLASS, label, null, onClick) }

        private fun button(kind: CinemaButton.Kind, label: String, icon: Int?, onClick: () -> Unit): CinemaButton {
            val row = buttons ?: LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false; clipToPadding = false }
                .also { buttons = it; column.addView(it, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(40) }) }
            val b = CinemaButton(activity, kind, label, icon).apply { setOnClickListener { if (isEnabled) onClick() } }
            row.addView(b, LinearLayout.LayoutParams(-2, px(84)).apply { if (row.childCount > 0) marginStart = px(20) })
            focusables += b
            // Steps that draw after a network answer: focus their first field (or this button) once it is laid out.
            val token = pageToken
            b.post { if (token == pageToken && host.findFocus() == null) firstFocus()?.requestFocus() }
            return b
        }

        /** New content goes above the button row, so a step can add to the page after a network answer arrives. */
        private fun insertAt(): Int = buttons?.let { column.indexOfChild(it) } ?: column.childCount
    }
}
