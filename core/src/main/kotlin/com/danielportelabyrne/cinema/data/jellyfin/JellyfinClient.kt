package com.danielportelabyrne.cinema.data.jellyfin

import com.danielportelabyrne.cinema.data.exchange
import com.danielportelabyrne.cinema.platform.Log
import com.danielportelabyrne.cinema.platform.Platform
import com.danielportelabyrne.cinema.ui.Perf
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "Jellyfin"

/** A Quick Connect attempt in progress: [code] is what to type into an already signed-in Jellyfin. */
data class QuickConnectTicket(val secret: String, val code: String)

/** A Jellyfin sign-in as a restore file keeps it: where the server is, and the access token for this TV's user. */
data class JellyfinSession(val server: String, val token: String, val userId: String)

/**
 * Talks to the owner's Jellyfin server, at the address they gave during setup. Signed in once, either with Quick Connect
 * (a short code approved from a phone or browser) or with a username and password; either way only the access token is
 * kept, in private storage, never the password.
 * Every call here blocks, so callers run it off the main thread, and none of them throw.
 */
class JellyfinClient(private val platform: Platform) {
    private val prefs = platform.preferences("jellyfin")

    private val deviceId: String = prefs.getString("deviceId", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("deviceId", it).apply() }
    private val deviceName: String = platform.deviceName
    private val libraryFiles = File(platform.cacheDir, "jellyfin")

    /** The server's address, or "" before setup has given one. */
    val server: String get() = debugServer ?: prefs.getString("server", null).orEmpty()
    val hasServer: Boolean get() = server.isNotBlank()

    /** Points this TV at a (possibly different) server; any sign-in for the old one is dropped. */
    fun setServer(address: String) {
        val base = JellyfinApi.cleanBase(address)
        if (base != prefs.getString("server", null)) prefs.edit().putString("server", base).remove("token").remove("userId")
            .remove(SCOPE_SERVER).remove(SERVER_ID).apply()
        invalidateLibrary()
    }

    /** True when something answering as Jellyfin is at [address]. Blocking. */
    fun probe(address: String): Boolean = request("GET", JellyfinApi.cleanBase(address) + "/System/Info/Public", authed = false)
        ?.let { try { JSONObject(it).has("Id") } catch (_: Exception) { false } } == true

    /** Signs in with a username and password. Null on success, otherwise a short reason to show. Only the token is kept. */
    fun signInByName(username: String, password: String): String? {
        if (!hasServer) return "Enter the server address first"
        val body = request("POST", JellyfinApi.cleanBase(server) + "/Users/AuthenticateByName", authed = false,
            json = JSONObject().put("Username", username).put("Pw", password).toString())
            ?: return "Couldn't sign in. Check the username and password."
        return try {
            val o = JSONObject(body)
            prefs.edit().putString("token", o.getString("AccessToken")).putString("userId", o.getJSONObject("User").getString("Id")).apply()
            invalidateLibrary()
            null
        } catch (_: Exception) { "Jellyfin gave an unexpected answer" }
    }
    val isConnected: Boolean get() = !prefs.getString("token", null).isNullOrBlank() && !prefs.getString("userId", null).isNullOrBlank()
    private val token: String? get() = prefs.getString("token", null)
    private val userId: String? get() = prefs.getString("userId", null)

    /**
     * Who owns per-user lists on this TV: this server and this signed-in user, so nothing leaks between them. When the
     * server's address changes, [adoptListsFromOtherAddresses] moves the lists to the new one.
     */
    val ownerScope: String get() = com.danielportelabyrne.cinema.data.movies.FavouritesStore.scope(server, userId)

    /**
     * The signed-in user's lists (history, favourites, dismissals...) kept under an earlier address of the server move to
     * where it is now, in the person's own files. Where both exist, the fuller one is kept. Returns how many moved.
     */
    fun adoptListsFromOtherAddresses(): Int {
        val user = userId ?: return 0
        val here = com.danielportelabyrne.cinema.data.movies.FavouritesStore.scope(server, user)
        if (here.isBlank()) return 0
        val elsewhere = Regex("""https?://[^|\s]+\|""" + Regex.escape(user))
        var moved = 0
        for (name in com.danielportelabyrne.cinema.data.account.ProfileScope.PERSONAL) {
            val file = platform.preferences(name)
            val all = HashMap(file.all)   // a copy: entries are moved while going through them
            val edit = file.edit()
            var changed = false
            for ((key, value) in all) {
                val at = elsewhere.find(key) ?: continue
                val target = key.replaceRange(at.range, here)
                if (target == key) continue
                val existing = all[target]
                if (existing == null || (value is String && existing is String && value.length > existing.length)) when (value) {
                    is String -> edit.putString(target, value)
                    is Boolean -> edit.putBoolean(target, value)
                    is Long -> edit.putLong(target, value)
                    is Int -> edit.putInt(target, value)
                    else -> continue
                }
                edit.remove(key); changed = true; moved++
            }
            if (changed) edit.apply()
        }
        if (moved > 0) Log.i(TAG, "moved $moved list(s) to the server's current address")
        return moved
    }

    /**
     * What a player needs to fetch a stream: the token travels in a header, never in the address. Jellyfin 12
     * answers 401 to the older X-Emby-Token header and to ?api_key=, so it has to be the Authorization header.
     */
    /** The Authorization header for this TV's sign-in, or null when signed out. Other servers use it to check the viewer. */
    fun authorization(): String? = token?.takeIf { isConnected }?.let { JellyfinApi.authHeader(deviceId, deviceName, it) }

    /** A signed-in call to any Jellyfin API path ("/Users/…/Items?…"), for features with their own requests (VR). Blocking. */
    fun api(method: String, pathAndQuery: String, json: String? = null): String? =
        if (!hasServer) null else request(method, JellyfinApi.cleanBase(server) + pathAndQuery, json = json)

    /** This sign-in as the VR code sees it. */
    fun vrGateway(): com.danielportelabyrne.cinema.data.vr.JellyfinGateway = object : com.danielportelabyrne.cinema.data.vr.JellyfinGateway {
        override val base: String get() = JellyfinApi.cleanBase(server)
        override val userId: String? get() = currentUserId?.takeIf { isConnected }
        override fun authorization(): String? = this@JellyfinClient.authorization()
        override fun call(method: String, pathAndQuery: String, json: String?): String? = api(method, pathAndQuery, json)
    }

    fun playbackHeaders(): Map<String, String> = token?.let { mapOf("Authorization" to JellyfinApi.authHeader(deviceId, deviceName, it)) }.orEmpty()

    fun streamUrl(item: JellyfinItem) = JellyfinApi.directStreamUrl(JellyfinApi.cleanBase(server), item)
    fun transcodeUrl(item: JellyfinItem) = JellyfinApi.transcodeUrl(JellyfinApi.cleanBase(server), item, deviceId)

    fun disconnect() { prefs.edit().remove("token").remove("userId").apply() }

    /** Forgets the server as well as the sign-in (Settings, Reset everything). */
    fun forget() { prefs.edit().remove("server").remove("token").remove("userId").remove(SCOPE_SERVER).remove(SERVER_ID).apply(); invalidateLibrary() }

    /** The server and token a restore file carries, or null when not signed in. The password is never here. */
    fun savedSession(): JellyfinSession? {
        val session = JellyfinSession(server, token.orEmpty(), userId.orEmpty())
        return session.takeIf { it.server.isNotBlank() && it.token.isNotBlank() && it.userId.isNotBlank() }
    }

    /** Puts back a sign-in from a restore file, as a normal sign-in would keep it: the token only. */
    fun restoreSession(session: JellyfinSession) {
        val edit = prefs.edit()
        if (JellyfinApi.cleanBase(session.server) != JellyfinApi.cleanBase(server)) edit.remove(SCOPE_SERVER).remove(SERVER_ID)
        edit.putString("server", session.server).putString("token", session.token).putString("userId", session.userId).apply()
        invalidateLibrary()
    }

    // --- Sign in ---------------------------------------------------------------------------------

    /** Null means the server could not be reached or has Quick Connect switched off; [error] says which. */
    fun startQuickConnect(address: String, error: (String) -> Unit): QuickConnectTicket? {
        val base = JellyfinApi.cleanBase(address)
        val enabled = request("GET", "$base/QuickConnect/Enabled", authed = false)
        if (enabled == null) { error("Couldn't reach Jellyfin at $base"); return null }
        if (!enabled.trim().equals("true", ignoreCase = true)) { error("Quick Connect is switched off on the server"); return null }
        val body = request("POST", "$base/QuickConnect/Initiate", authed = false, json = "{}") ?: run { error("Quick Connect didn't start"); return null }
        return try {
            val o = JSONObject(body)
            prefs.edit().putString("server", base).apply()
            QuickConnectTicket(o.getString("Secret"), o.getString("Code"))
        } catch (_: Exception) { error("Quick Connect gave an unexpected answer"); null }
    }

    /** True once the code has been approved on another device. */
    fun isApproved(ticket: QuickConnectTicket): Boolean {
        val body = request("GET", "${JellyfinApi.cleanBase(server)}/QuickConnect/Connect?secret=${java.net.URLEncoder.encode(ticket.secret, "UTF-8")}", authed = false) ?: return false
        return try { JSONObject(body).optBoolean("Authenticated", false) } catch (_: Exception) { false }
    }

    /** Trades an approved ticket for an access token. */
    fun finishQuickConnect(ticket: QuickConnectTicket): Boolean {
        val body = request("POST", "${JellyfinApi.cleanBase(server)}/Users/AuthenticateWithQuickConnect", authed = false,
            json = JSONObject().put("Secret", ticket.secret).toString()) ?: return false
        return try {
            val o = JSONObject(body)
            val newToken = o.getString("AccessToken")
            val id = o.getJSONObject("User").getString("Id")
            prefs.edit().putString("token", newToken).putString("userId", id).apply()
            true
        } catch (_: Exception) { false }
    }

    // --- People (see AccountStore) ---------------------------------------------------------------

    /** The signed-in user's id, or null. */
    val currentUserId: String? get() = userId

    /** Signs [username] in without touching this TV's own sign-in: the session for a second person. Null on failure. */
    fun authenticate(username: String, password: String): JellyfinSession? {
        if (!hasServer) return null
        val body = request("POST", JellyfinApi.cleanBase(server) + "/Users/AuthenticateByName", authed = false,
            json = JSONObject().put("Username", username).put("Pw", password).toString()) ?: return null
        return try {
            val o = JSONObject(body)
            JellyfinSession(JellyfinApi.cleanBase(server), o.getString("AccessToken"), o.getJSONObject("User").getString("Id"))
        } catch (_: Exception) { null }
    }

    /** Trades an approved Quick Connect ticket for a session, without touching this TV's own sign-in. */
    fun quickConnectSession(ticket: QuickConnectTicket): JellyfinSession? {
        val body = request("POST", "${JellyfinApi.cleanBase(server)}/Users/AuthenticateWithQuickConnect", authed = false,
            json = JSONObject().put("Secret", ticket.secret).toString()) ?: return null
        return try {
            val o = JSONObject(body)
            JellyfinSession(JellyfinApi.cleanBase(server), o.getString("AccessToken"), o.getJSONObject("User").getString("Id"))
        } catch (_: Exception) { null }
    }

    /** The name of the user a [session] belongs to. */
    fun userName(session: JellyfinSession): String? = try {
        val c = URL(JellyfinApi.cleanBase(session.server) + "/Users/Me").openConnection() as HttpURLConnection
        c.connectTimeout = 6000; c.readTimeout = 10000
        c.setRequestProperty("Authorization", JellyfinApi.authHeader(deviceId, deviceName, session.token))
        c.setRequestProperty("Accept", "application/json")
        c.exchange { if (c.responseCode in 200..299) JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optString("Name").ifBlank { null } else null }
    } catch (_: Exception) { null }

    data class ServerPerson(
        val id: String, val name: String, val hasPassword: Boolean,
        var alias: String = "", var hidden: Boolean = false, var avatar: String? = null
    ) {
        val displayName get() = alias.ifBlank { name }
    }

    private fun cardPath(id: String) = "/DisplayPreferences/cinema-card?userId=${java.net.URLEncoder.encode(id, "UTF-8")}&client=cinema-card"

    private fun readCard(id: String): JSONObject? =
        api("GET", cardPath(id))?.let { runCatching { JSONObject(it) }.getOrNull() }

    @Synchronized
    fun updateCard(id: String, key: String, value: String): Boolean {
        val dto = readCard(id) ?: return false
        val prefs = dto.optJSONObject("CustomPrefs") ?: JSONObject()
        dto.put("CustomPrefs", prefs.put(key, value))
        return api("POST", cardPath(id), dto.toString()) != null
    }

    fun serverPeople(): List<ServerPerson> {
        val body = api("GET", "/Users") ?: return emptyList()
        return runCatching {
            val users = org.json.JSONArray(body)
            (0 until users.length()).mapNotNull { index ->
                val user = users.getJSONObject(index)
                if (user.optJSONObject("Policy")?.optBoolean("IsDisabled") == true) return@mapNotNull null
                ServerPerson(user.getString("Id"), user.getString("Name"), user.optBoolean("HasPassword", true)).also { person ->
                    val card = readCard(person.id)?.optJSONObject("CustomPrefs") ?: return@also
                    person.alias = card.optString("alias")
                    person.hidden = card.optBoolean("hidden")
                    if (card.has("avatar")) person.avatar = card.optString("avatar")
                }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * Makes a new Jellyfin user called [name], with no password, using this TV's sign-in (which must be an administrator).
     * Returns its session, or a short reason it could not be made.
     */
    fun createUser(name: String): Pair<JellyfinSession?, String?> {
        request("POST", JellyfinApi.cleanBase(server) + "/Users/New", json = JSONObject().put("Name", name).put("Password", "").toString())
            ?: return null to "Couldn't make a Jellyfin user. Whoever is signed in here needs to be a Jellyfin administrator."
        return (authenticate(name, "") ?: return null to "The user was made, but signing in as them failed") to null
    }

    /**
     * Gives [to] the same watched and part-watched state as [from], item by item (films and episodes): what [from] has
     * watched is marked watched for [to], and where [from] stopped part-way is where [to] stops. Blocks; returns how
     * many items were set.
     */
    fun copyWatchState(from: JellyfinSession, to: JellyfinSession): Int {
        val base = JellyfinApi.cleanBase(from.server)
        fun call(method: String, url: String, token: String, json: String? = null): Pair<Int, String?> = try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = method; c.connectTimeout = 8000; c.readTimeout = 30000
            c.setRequestProperty("Authorization", JellyfinApi.authHeader(deviceId, deviceName, token))
            c.setRequestProperty("Accept", "application/json")
            if (json != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json") }
            c.exchange {
                if (json != null) c.outputStream.use { it.write(json.toByteArray()) }
                val code = c.responseCode
                code to (if (code in 200..299) c.inputStream.bufferedReader().use { it.readText() } else null)
            }
        } catch (_: Exception) { -1 to null }
        val seen = LinkedHashMap<String, JSONObject>()
        listOf("IsPlayed", "IsResumable").forEach { filter ->
            val (_, body) = call("GET", "$base/Items?userId=${java.net.URLEncoder.encode(from.userId, "UTF-8")}&Recursive=true" +
                "&IncludeItemTypes=Movie,Episode&Filters=$filter&Fields=UserData&Limit=10000", from.token)
            val items = body?.let { runCatching { JSONObject(it).optJSONArray("Items") }.getOrNull() } ?: return@forEach
            for (i in 0 until items.length()) items.optJSONObject(i)?.let { o -> o.optString("Id").takeIf { it.isNotBlank() }?.let { seen[it] = o } }
        }
        var done = 0
        val uid = java.net.URLEncoder.encode(to.userId, "UTF-8")
        seen.forEach { (id, o) ->
            val data = o.optJSONObject("UserData") ?: return@forEach
            val body = JSONObject().put("Played", data.optBoolean("Played")).put("PlaybackPositionTicks", data.optLong("PlaybackPositionTicks"))
            data.optString("LastPlayedDate").takeIf { it.isNotBlank() }?.let { body.put("LastPlayedDate", it) }
            // Jellyfin 10.9 and later, then the older address.
            val (code, _) = call("POST", "$base/UserItems/$id/UserData?userId=$uid", to.token, body.toString())
            val ok = code in 200..299 || call("POST", "$base/Users/$uid/Items/$id/UserData", to.token, body.toString()).first in 200..299
            if (ok) done++
        }
        Log.i(TAG, "copied watch state: $done of ${seen.size} items")
        return done
    }

    private val profilePrefsUrl: String? get() = userId?.let { "${JellyfinApi.cleanBase(server)}/DisplayPreferences/cinema-profile?userId=${java.net.URLEncoder.encode(it, "UTF-8")}&client=cinema" }

    /** The signed-in person's saved Cinema data on the server (Jellyfin's per-user display preferences), or null. */
    fun profileData(): Map<String, String>? {
        val body = request("GET", profilePrefsUrl ?: return null) ?: return null
        return try {
            val custom = JSONObject(body).optJSONObject("CustomPrefs") ?: return emptyMap()
            custom.keys().asSequence().associateWith { custom.optString(it) }
        } catch (_: Exception) { null }
    }

    /** Saves [data] as the signed-in person's Cinema data on the server. */
    fun saveProfileData(data: Map<String, String>): Boolean {
        val url = profilePrefsUrl ?: return false
        val dto = JSONObject().put("Id", "cinema-profile").put("Client", "cinema").put("SortBy", "SortName").put("SortOrder", "Ascending")
            .put("RememberIndexing", false).put("RememberSorting", false).put("ShowBackdrop", false).put("ShowSidebar", false)
            .put("ScrollDirection", "Horizontal").put("PrimaryImageHeight", 0).put("PrimaryImageWidth", 0)
            .put("CustomPrefs", JSONObject(data))
        return request("POST", url, json = dto.toString()) != null
    }

    // --- Library ---------------------------------------------------------------------------------

    @Volatile private var library: List<JellyfinItem> = emptyList()
    @Volatile private var libraryAt = 0L

    /** The library as already loaded; never fetches. */
    val loadedLibrary: List<JellyfinItem> get() = library

    private val libraryFlight = SingleFlight<List<JellyfinItem>>()
    @Volatile private var restored = false
    private val refreshing = AtomicBoolean(false)
    @Volatile private var libraryPoll: ScheduledFuture<*>? = null

    @Volatile var onLibraryChanged: (() -> Unit)? = null

    /** Periodically re-fetch the Jellyfin library while the app is running, so new server-scanned content appears. */
    @Synchronized fun startLibraryPolling(intervalMs: Long = LIBRARY_POLL_MS) {
        if (libraryPoll?.isCancelled == false) return
        libraryPoll = libraryPoller.scheduleWithFixedDelay({
            if (isConnected && !reachability.backingOff) userId?.let(::refreshLater)
        }, intervalMs, intervalMs, TimeUnit.MILLISECONDS)
    }

    @Synchronized fun stopLibraryPolling() {
        libraryPoll?.cancel(false)
        libraryPoll = null
    }

    /** When the library was last fetched (0 = never). Lets a page tell whether badges need another look. */
    val libraryLoadedAt: Long get() = libraryAt

    /**
     * Every film and series, newest first, with play dates, kept for a few minutes so flicking through picks costs
     * two requests, not many.
     * One fetch at a time: callers arriving while it runs share its answer, and no lock is held across the network.
     */
    fun library(force: Boolean = false): List<JellyfinItem> {
        val uid = userId ?: return emptyList()
        if (!restored) synchronized(libraryFiles) { if (!restored) { restoreLibrary(uid); restored = true } }
        if (!force && libraryAt != 0L && System.currentTimeMillis() - libraryAt < LIBRARY_TTL_MS) return library
        // The server was unreachable a moment ago: answer from what we have rather than making every caller wait again.
        if (!force && reachability.backingOff) return library
        if (!force && libraryAt != 0L && library.isNotEmpty()) { refreshLater(uid); return library }
        return fetchNow(uid)
    }

    private fun fetchNow(uid: String): List<JellyfinItem> = libraryFlight.run {
        fetchLibrary(uid)?.let { library = it; libraryAt = System.currentTimeMillis() }
        library
    }

    private fun refreshLater(uid: String) {
        if (!refreshing.compareAndSet(false, true)) return
        refresher.execute {
            try {
                val before = library
                if (fetchNow(uid) != before) onLibraryChanged?.invoke()
            } finally { refreshing.set(false) }
        }
    }

    /** Null when the server cannot be asked. Without play dates it still sorts by date added. */
    private fun fetchLibrary(uid: String): List<JellyfinItem>? {
        val base = JellyfinApi.cleanBase(server)
        val itemsJson = request("GET", JellyfinApi.libraryUrl(base, uid)) ?: return null
        val items = JellyfinApi.parseItems(itemsJson)
        val playedJson = request("GET", JellyfinApi.recentlyPlayedUrl(base, uid))
        saveLibrary(uid, itemsJson, playedJson)
        return JellyfinApi.withPlays(items, playedJson?.let { JellyfinApi.parseItems(it) }.orEmpty())
    }

    private fun libraryKey(uid: String) = "${JellyfinApi.cleanBase(server)}|$uid"

    private fun saveLibrary(uid: String, itemsJson: String, playedJson: String?) {
        try {
            libraryFiles.mkdirs()
            val tmp = File(libraryFiles, "library.tmp")
            tmp.writeText("${libraryKey(uid)}\n${System.currentTimeMillis()}\n${itemsJson.replace('\n', ' ')}\n${playedJson?.replace('\n', ' ').orEmpty()}")
            val target = File(libraryFiles, "library.txt")
            if (!tmp.renameTo(target) && !(target.delete() && tmp.renameTo(target))) tmp.delete()
        } catch (e: Exception) { Log.w(TAG, "library not saved: ${e.javaClass.simpleName}") }
    }

    private fun restoreLibrary(uid: String) {
        try {
            val lines = File(libraryFiles, "library.txt").takeIf { it.exists() }?.readLines() ?: return
            if (lines.size < 3 || lines[0] != libraryKey(uid)) return
            val items = JellyfinApi.parseItems(lines[2]).takeIf { it.isNotEmpty() } ?: return
            val played = lines.getOrNull(3)?.takeIf { it.isNotBlank() }?.let { JellyfinApi.parseItems(it) }.orEmpty()
            library = JellyfinApi.withPlays(items, played)
            libraryAt = lines[1].toLong()
        } catch (e: Exception) { Log.w(TAG, "saved library unreadable: ${e.javaClass.simpleName}") }
    }

    /** Films and episodes part-watched, most recently watched first. Blocking; empty when signed out or unreachable. */
    fun continueWatching(): List<JellyfinItem> {
        val uid = userId ?: return emptyList()
        val items = request("GET", JellyfinApi.resumeUrl(JellyfinApi.cleanBase(server), uid))?.let { JellyfinApi.parseItems(it) }
        return items.orEmpty().sortedByDescending { it.playedMs ?: 0L }
    }

    /** The library as last fetched, without asking the server. */
    fun loadedLibrary(): List<JellyfinItem> = library

    /** Forgets when the library was fetched, so the next [library] call asks the server (after playback or a delete). */
    fun invalidateLibrary() { libraryAt = 0L }

    fun movies(force: Boolean = false): List<JellyfinItem> = library(force).filter { it.isMovie }

    /**
     * Fetches the library from the server now, replaces the cached copy with it, and says whether it still holds [itemId].
     * Null when the server cannot be asked. Used after a delete, so the cache does not keep showing what was removed.
     */
    fun stillInLibrary(itemId: String): Boolean? {
        val uid = userId ?: return null
        library = fetchLibrary(uid) ?: return null; libraryAt = System.currentTimeMillis()
        return library.any { it.id == itemId }
    }

    /** The library copy of a title from elsewhere, matched on IMDb or TMDB id. May fetch the library, so not for the main thread. */
    fun find(imdbId: String?, tmdbId: String?, series: Boolean): JellyfinItem? = JellyfinApi.findByIds(library(), imdbId, tmdbId, series)

    /** Like [find] but only ever looks at what is already loaded, so it is safe to call while drawing. */
    fun findLoaded(imdbId: String?, tmdbId: String?, series: Boolean): JellyfinItem? = JellyfinApi.findByIds(library, imdbId, tmdbId, series)

    /** Current server resume state for a single item; call off the main thread. */
    /** Debug aid: which of the player's extra fields the server's item answer carries at all (no values, no secrets). */
    fun itemFieldReport(itemId: String): String {
        val uid = userId ?: return "not signed in"
        val body = request("GET", JellyfinApi.itemUrl(JellyfinApi.cleanBase(server), uid, itemId)) ?: return "no answer"
        return try {
            val o = JSONObject(body)
            "Chapters=${if (o.has("Chapters")) o.optJSONArray("Chapters")?.length() ?: "null" else "absent"} Trickplay=${if (o.has("Trickplay")) (o.optJSONObject("Trickplay")?.length() ?: "null") else "absent"}"
        } catch (_: Exception) { "unreadable" }
    }

    fun item(itemId: String): JellyfinItem? {
        val uid = userId ?: return null
        val body = request("GET", JellyfinApi.itemUrl(JellyfinApi.cleanBase(server), uid, itemId)) ?: return null
        return try { JellyfinApi.parseItem(JSONObject(body)) } catch (_: Exception) { null }
    }

    /**
     * The episode to play for a series: the next unwatched one, else the first. Null when it has none, when Jellyfin is
     * unreachable, or when the episode is not one of this series' own: Jellyfin answers a series it no longer has with
     * some other show's next episode, which must never play under this series' name.
     */
    fun episodeToPlay(seriesId: String): JellyfinItem? {
        val uid = userId ?: return null
        val base = JellyfinApi.cleanBase(server)
        val next = request("GET", JellyfinApi.nextUpUrl(base, uid, seriesId))?.let { JellyfinApi.parseItems(it).firstOrNull() }
        val ep = next ?: request("GET", JellyfinApi.firstEpisodeUrl(base, uid, seriesId))?.let { JellyfinApi.parseItems(it).firstOrNull() }
        if (ep == null) return null
        if (!sameId(ep.seriesId, seriesId)) { invalidateLibrary(); return null }
        return ep
    }

    /** Jellyfin writes an id with or without its dashes, in either case. */
    private fun sameId(a: String?, b: String): Boolean = a != null && a.replace("-", "").equals(b.replace("-", ""), ignoreCase = true)

    /** Where an episode's end credits begin on the server, in ms, when its segments know them; null otherwise. */
    fun creditsStartMs(itemId: String): Long? {
        val body = request("GET", JellyfinApi.segmentsUrl(JellyfinApi.cleanBase(server), itemId)) ?: return null
        return com.danielportelabyrne.cinema.data.intro.CreditsTimes.fromJellyfinSegments(body)
    }

    /** Where an item's intro runs on the server, when its segments know it; null otherwise. */
    fun introWindow(itemId: String): com.danielportelabyrne.cinema.data.intro.IntroWindow? {
        val body = request("GET", JellyfinApi.segmentsUrl(JellyfinApi.cleanBase(server), itemId, "Intro")) ?: return null
        return com.danielportelabyrne.cinema.data.intro.CreditsTimes.introFromJellyfinSegments(body)
    }

    /** Every episode of a series, with season and episode numbers, or empty when there are none or Jellyfin cannot be reached. */
    fun episodes(seriesId: String): List<JellyfinItem> {
        val uid = userId ?: return emptyList()
        val body = request("GET", JellyfinApi.episodesUrl(JellyfinApi.cleanBase(server), uid, seriesId))
        // No answer for the series: it is gone from Jellyfin, so the cached library that still lists it is dropped.
        if (body == null) { invalidateLibrary(); return emptyList() }
        return JellyfinApi.parseItems(body)
    }

    /** Resolve ahead of the end screen; no dependency on a watched-state report reaching the server first. */
    fun followingEpisode(current: JellyfinItem): JellyfinItem? = current.seriesId?.let {
        JellyfinApi.followingEpisode(current, episodes(it))
    }

    /** The signed-in user's name, to save typing it into the request service. */
    fun userName(): String? = request("GET", JellyfinApi.cleanBase(server) + "/Users/Me")?.let { try { JSONObject(it).optString("Name").ifBlank { null } } catch (_: Exception) { null } }

    fun backdropUrl(id: String) = JellyfinApi.backdropUrl(JellyfinApi.cleanBase(server), id)

    /** Asks Jellyfin to rescan its libraries. Used when something has been downloaded that it has not yet picked up. Needs an admin sign-in. */
    fun refreshLibrary(): Boolean = request("POST", JellyfinApi.cleanBase(server) + "/Library/Refresh", json = "{}") != null

    /**
     * Deletes an item from Jellyfin and its files from disk. For what the download manager does not hold (added some other
     * way). Needs a user allowed to delete media. True when Jellyfin accepted it.
     */
    fun deleteItem(itemId: String): Boolean = request("DELETE", JellyfinApi.cleanBase(server) + "/Items/" + java.net.URLEncoder.encode(itemId, "UTF-8")) != null

    /** How much space the library takes, in bytes; null when Jellyfin cannot be reached. */
    fun libraryBytes(): Long? {
        val uid = userId ?: return null
        return request("GET", JellyfinApi.sizesUrl(JellyfinApi.cleanBase(server), uid))?.let { JellyfinApi.parseTotalBytes(it) }
    }

    /** The film in the library with this IMDb id, or null when there is none (or Jellyfin cannot be reached). */
    fun findMovieByImdb(imdbId: String): JellyfinItem? = JellyfinApi.findByImdb(movies(), imdbId)

    // --- Live TV ---------------------------------------------------------------------------------

    /** The owner's live channels with what is on now. Null when Jellyfin could not be reached, so "none yet" and "offline" are told apart. */
    fun liveChannels(): List<LiveChannel>? {
        val uid = userId ?: return null
        val body = request("GET", JellyfinApi.channelsUrl(JellyfinApi.cleanBase(server), uid)) ?: return null
        return JellyfinApi.parseChannels(body)
    }

    /** Opens the channel's stream on the server and returns the HLS address to play, or null. */
    fun liveStreamUrl(channelId: String): String? {
        val uid = userId ?: return null
        val base = JellyfinApi.cleanBase(server)
        val body = request("POST", JellyfinApi.playbackInfoUrl(base, uid, channelId), json = JellyfinApi.PLAYBACK_INFO_BODY) ?: return null
        return JellyfinApi.parseLiveStreamUrl(base, body)
    }

    /** The schedule for every channel between [fromMs] and [toMs]. Empty when there is none or Jellyfin cannot be reached. */
    fun guide(fromMs: Long, toMs: Long): List<Programme> {
        val uid = userId ?: return emptyList()
        val body = request("GET", JellyfinApi.programsUrl(JellyfinApi.cleanBase(server), uid, fromMs, toMs)) ?: return emptyList()
        return JellyfinApi.parsePrograms(body)
    }

    fun imageUrl(id: String, maxHeight: Int = 300) = JellyfinApi.posterUrl(JellyfinApi.cleanBase(server), id, maxHeight)

    /** An episode's still from the library. Load it with [playbackHeaders], like any other image from this server. */
    fun episodeImageUrl(id: String) = JellyfinApi.episodeImageUrl(JellyfinApi.cleanBase(server), id)

    /** When a request last found the server unreachable. Callers then stop queuing up behind a server that is not there. */
    private val reachability = Reachability(UNREACHABLE_BACKOFF_MS)
    @Volatile private var reportedUnreachable = false

    /** Called when a request first detects the server is unreachable, and again when it responds. */
    @Volatile var onReachabilityChanged: ((Boolean) -> Unit)? = null

    private fun reached() {
        reachability.reached()
        if (reportedUnreachable) {
            reportedUnreachable = false
            onReachabilityChanged?.invoke(true)
        }
    }

    /** True for a short while after the server could not be reached. */
    val backingOff: Boolean get() = reachability.backingOff

    // --- Following a server that has moved --------------------------------------------------------

    private val relocating = AtomicBoolean(false)
    @Volatile private var lastRelocation = 0L

    /** The saved address stopped answering: look for the server elsewhere, in the background, at most once a minute. */
    private fun relocateSoon() {
        if (!isConnected || debugServer != null) return
        val now = System.currentTimeMillis()
        if (now - lastRelocation < RELOCATE_EVERY_MS || !relocating.compareAndSet(false, true)) return
        lastRelocation = now
        Thread({ try { relocate() } finally { relocating.set(false) } }, "jellyfin-relocate").apply { isDaemon = true }.start()
    }

    /**
     * Home routers hand out addresses afresh, so the server that was at one address yesterday can be at another today.
     * Asks the network who is Jellyfin ([found]) and moves to the one that is this same server: the same server id when
     * it is known, and in every case one that accepts this TV's sign-in (a token from one server means nothing to
     * another). The sign-in and the lists stay as they are. Blocking; true when the TV has moved to a new address.
     */
    fun relocate(found: List<FoundServer> = JellyfinDiscovery.find()): Boolean {
        val user = userId ?: return false
        val old = JellyfinApi.cleanBase(server)
        val knownId = prefs.getString(SERVER_ID, null)
        for (candidate in found) {
            val base = JellyfinApi.cleanBase(candidate.address)
            if (base == old || (knownId != null && candidate.id.isNotBlank() && candidate.id != knownId)) continue
            if (!acceptsSignIn(base, user)) continue
            prefs.edit().putString(SCOPE_SERVER, prefs.getString(SCOPE_SERVER, null) ?: old).putString("server", base)
                .apply { if (candidate.id.isNotBlank()) putString(SERVER_ID, candidate.id) }.apply()
            Log.i(TAG, "Jellyfin has moved from $old to $base; following it")
            com.danielportelabyrne.cinema.data.settings.ServerMove.follow(platform, old, base)
            adoptListsFromOtherAddresses()
            invalidateLibrary()
            reached()
            return true
        }
        return false
    }

    /**
     * Catches up the other services after a move this TV made before it knew to move them too: anything still on the
     * address the server first had is moved to where it is now. Does nothing once they have caught up.
     */
    fun followEarlierMove() {
        if (debugServer != null || server.isBlank()) return
        adoptListsFromOtherAddresses()
        val first = prefs.getString(SCOPE_SERVER, null) ?: return
        com.danielportelabyrne.cinema.data.settings.ServerMove.follow(platform, first, server)
    }

    /**
     * Whether [token] still signs [userId] in here: true, false when the server refuses it (Jellyfin forgets a device's
     * old token when that user signs in on it again), or null when the server could not say (unreachable). Never signs out.
     */
    fun tokenWorks(token: String, userId: String): Boolean? = try {
        val connection = URL("${JellyfinApi.cleanBase(server)}/Users/$userId").openConnection() as HttpURLConnection
        connection.connectTimeout = 4000
        connection.readTimeout = 6000
        connection.setRequestProperty("Authorization", JellyfinApi.authHeader(deviceId, deviceName, token))
        connection.exchange { when (connection.responseCode) { 200 -> true; 401, 403 -> false; else -> null } }
    } catch (_: Exception) { null }

    /** True when the server at [base] knows this TV's sign-in for [user]. Never signs out, whatever it answers. */
    private fun acceptsSignIn(base: String, user: String): Boolean = try {
        val connection = URL("$base/Users/$user").openConnection() as HttpURLConnection
        connection.connectTimeout = 3000
        connection.readTimeout = 5000
        connection.setRequestProperty("Authorization", JellyfinApi.authHeader(deviceId, deviceName, token))
        connection.exchange { connection.responseCode == 200 }
    } catch (_: Exception) { false }

    companion object {
        /** Debug builds only: overrides the address for this process, to time the app with the server unreachable. */
        @Volatile var debugServer: String? = null
        private const val LIBRARY_TTL_MS = 5 * 60_000L
        private const val LIBRARY_POLL_MS = 5 * 60_000L
        private const val UNREACHABLE_BACKOFF_MS = 30_000L
        private const val RELOCATE_EVERY_MS = 60_000L
        /** The address the per-user lists are kept under, once the server has moved from it (see [ownerScope]). */
        private const val SCOPE_SERVER = "scopeServer"
        private const val SERVER_ID = "serverId"
        private val refresher = Executors.newSingleThreadExecutor { r -> Thread(r, "library-refresh").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
        private val libraryPoller = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "library-poll").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    }

    // --- Plumbing --------------------------------------------------------------------------------

    /**
     * One quiet retry for reads, but only after a timeout: the TV's Wi-Fi drops a request now and then. A server that
     * refuses the connection or cannot be routed to will not answer a second try any sooner.
     */
    private fun request(method: String, url: String, authed: Boolean = true, json: String? = null): String? {
        // Signed-in reads give up at once while the server is known to be unreachable (asleep, off the network).
        if (method == "GET" && authed && reachability.backingOff) return null
        val first = requestOnce(method, url, authed, json)
        if (first.body != null || first.unreachable) return first.body
        return if (method == "GET" && (!authed || isConnected)) requestOnce(method, url, authed, json).body else null
    }

    /** [unreachable] when the request never reached the server, rather than failing on the server's answer. */
    private class Outcome(val body: String?, val unreachable: Boolean = false)

    private fun requestOnce(method: String, url: String, authed: Boolean, json: String?): Outcome {
        var connected = false
        val at = Perf.now()
        return try {
            val connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = method
            connection.connectTimeout = 6000
            connection.readTimeout = 10000
            connection.setRequestProperty("Authorization", JellyfinApi.authHeader(deviceId, deviceName, if (authed) token else null))
            connection.setRequestProperty("Accept", "application/json")
            if (json != null) { connection.doOutput = true; connection.setRequestProperty("Content-Type", "application/json") }
            connection.exchange {
                // Connecting separately tells a server that never answers (asleep) from one that is only slow to reply.
                connection.connect(); connected = true; reached()
                if (json != null) connection.outputStream.use { it.write(json.toByteArray()) }
                val code = connection.responseCode
                Outcome(when {
                    code == 401 && authed -> { Log.w(TAG, "Token rejected; signing out"); disconnect(); null }
                    code !in 200..299 -> { Log.w(TAG, "$method ${url.substringBefore('?')} -> HTTP $code"); null }
                    else -> connection.inputStream.bufferedReader().use { it.readText() }
                }).also { Perf.took("jellyfin $method ${url.substringBefore('?').removePrefix(server)} -> $code", Perf.now() - at) }
            }
        } catch (e: Exception) {
            val unreachable = reachability.failed(e, duringConnect = !connected)
            if (unreachable && !reportedUnreachable) {
                reportedUnreachable = true
                onReachabilityChanged?.invoke(false)
            }
            if (unreachable) relocateSoon()
            Log.w(TAG, "$method ${url.substringBefore('?')} failed: ${e.javaClass.simpleName} after ${Perf.now() - at} ms" + if (unreachable) " (unreachable)" else "")
            Outcome(null, unreachable)
        }
    }
}
