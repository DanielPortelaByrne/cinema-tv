package com.danielportelabyrne.cinema.vr.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.danielportelabyrne.cinema.data.jellyfin.FoundServer
import com.danielportelabyrne.cinema.data.jellyfin.QuickConnectTicket
import com.danielportelabyrne.cinema.data.vr.LinkKind
import com.danielportelabyrne.cinema.data.vr.Projection
import com.danielportelabyrne.cinema.data.vr.QualityPreference
import com.danielportelabyrne.cinema.data.vr.ReleaseChannel
import com.danielportelabyrne.cinema.data.vr.StereoLayout
import com.danielportelabyrne.cinema.data.vr.Studios
import com.danielportelabyrne.cinema.data.vr.VideoFormat
import com.danielportelabyrne.cinema.data.vr.FormatSource
import com.danielportelabyrne.cinema.data.vr.VrActions
import com.danielportelabyrne.cinema.vr.data.VrModel
import com.danielportelabyrne.cinema.vr.device.QuestDecoders
import kotlinx.coroutines.Job

@Composable
fun SettingsPage(model: VrModel, nav: Nav) {
    var refresh by remember { mutableIntStateOf(0) }
    val s = model.settings
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item { Text("Settings", style = MaterialTheme.typography.displaySmall, color = Palette.ivory) }

        item {
            SectionTitle("Jellyfin")
            Text(if (model.signedIn) "Signed in at ${model.jellyfin.server}" else "Not signed in", style = MaterialTheme.typography.bodyMedium, color = Palette.ivoryMuted)
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CinemaButton(if (model.signedIn) "Change server or user" else "Connect", { nav.root(Screen.Setup) }, primary = !model.signedIn)
                if (model.signedIn) CinemaButton("Sign out", { model.jellyfin.disconnect(); refresh++; model.refreshHome() })
            }
            key(refresh) {
                var lib by remember { mutableStateOf(s.libraryName) }
                TextEntry("VR library name in Jellyfin", lib, { lib = it }) { s.libraryName = lib; model.refreshHome() }
            }
            Toggle("Let Jellyfin convert video when this headset can't play a file", s.allowServerTranscode) { s.allowServerTranscode = it; refresh++ }
            Text("Off by default: converting 8K on a small server in real time stutters. A smaller copy from Downloads is the better fix.",
                style = MaterialTheme.typography.bodySmall, color = Palette.dim)
        }

        item {
            SectionTitle("VR download service", "Keeps experiences on your server. See server/vr-acquisition in the Cinema repository.")
            var url by remember { mutableStateOf(s.acquisitionUrl.orEmpty()) }
            var token by remember { mutableStateOf("") }
            TextEntry("Address, for example http://192.168.1.20:5058", url, { url = it }, url = true)
            TextEntry(if (s.acquisitionToken != null) "Token (saved; type to replace)" else "Token", token, { token = it }, secret = true)
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                CinemaButton("Save and test", { model.setAcquisition(url, token.ifBlank { null }) { token = "" } }, primary = true)
                model.serviceHealth?.let { h ->
                    Text(h.message + (h.storage?.let { st -> " · ${VrActions.size(st.freeBytes)} free" } ?: "") + (h.torrentClient?.let { " · torrents via $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall, color = if (h.ok) Palette.teal else Palette.danger)
                }
            }
            Text("Quality to keep and stream", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.labelLarge, color = Palette.ivoryMuted)
            key(refresh) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (q in QualityPreference.entries) Chip(q.label, s.quality == q) { s.quality = q; refresh++ }
                }
            }
        }

        item {
            SectionTitle("Providers", "Where experiences come from. Each says what it can do; nothing is scraped or bought for you.")
            key(refresh) {
                model.providers().plus(s.providers(null).filter { !s.providerOn(it.id) }).distinctBy { it.id }.forEach { p ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(p.name, style = MaterialTheme.typography.titleMedium, color = Palette.ivory)
                            Text(p.limitations.ifBlank { p.capabilities.joinToString { it.name.lowercase() } }, style = MaterialTheme.typography.bodySmall, color = Palette.dim)
                            model.providerHealth.firstOrNull { it.first == p.name }?.let { (_, h) ->
                                Text(h.message + (h.latencyMs?.let { " · $it ms" } ?: ""), style = MaterialTheme.typography.bodySmall, color = if (h.ok) Palette.teal else Palette.danger)
                            }
                        }
                        Chip(if (s.providerOn(p.id)) "On" else "Off", s.providerOn(p.id)) { s.setProviderOn(p.id, !s.providerOn(p.id)); refresh++; model.refreshHome() }
                        if (p.id.startsWith("deovr-")) {
                            Spacer(Modifier.width(8.dp))
                            CinemaButton("Remove", { s.deoVrSources.firstOrNull { "deovr-" + com.danielportelabyrne.cinema.data.vr.DeoVrProvider.shortHash(it.catalogUrl) == p.id }?.let { s.removeDeoVrSource(it) }; refresh++; model.refreshHome() })
                        }
                    }
                }
            }
            CinemaButton("Test connections", { model.testProviders() })
            AddDeoVr(model) { refresh++ }
            Studios.ALL.forEach { st -> Note("${st.name}: ${st.policy}") }
        }

        item {
            SectionTitle("Updates")
            val u = model.update
            Text("Cinema VR ${model.updater.currentVersion}" + (u?.let { " · 1.${it.build} available" + if (it.prerelease) " (experimental)" else "" } ?: ""),
                style = MaterialTheme.typography.bodyMedium, color = Palette.ivoryMuted)
            model.updateStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted) }
            model.updateProgress?.let { LinearProgressIndicator(progress = { it }, Modifier.fillMaxWidth().padding(vertical = 6.dp), color = Palette.butter) }
            u?.notes?.let { Text(it.take(900), Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.bodySmall, color = Palette.reading) }
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CinemaButton("Check now", { model.checkUpdate() })
                if (u != null && model.updateProgress == null) CinemaButton("Download and install", { model.installUpdate() }, primary = true)
            }
            key(refresh) {
                Toggle("Check for updates when Cinema VR starts", s.autoUpdateCheck) { s.autoUpdateCheck = it; refresh++ }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (c in ReleaseChannel.entries) Chip(c.label, s.releaseChannel == c) { s.releaseChannel = c; refresh++ }
                }
            }
            Text("Updates come from Cinema's public GitHub releases. Each one is checked (checksum, package, signature, newer build) before the headset asks you to install it; your settings stay.",
                style = MaterialTheme.typography.bodySmall, color = Palette.dim)
        }

        item {
            SectionTitle("This headset")
            Text("Hardware video decoders", style = MaterialTheme.typography.labelLarge, color = Palette.ivoryMuted)
            QuestDecoders.summary().forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.dim) }
            Text("Audio: " + QuestDecoders.audio.joinToString(), style = MaterialTheme.typography.bodySmall, color = Palette.dim)
            Spacer(Modifier.height(40.dp))
        }
    }
}

@Composable
private fun key(k: Int, content: @Composable () -> Unit) = androidx.compose.runtime.key(k) { content() }

@Composable
fun Toggle(label: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = Palette.ivory)
        Chip(if (on) "On" else "Off", on) { set(!on) }
    }
}

@Composable
private fun AddDeoVr(model: VrModel, added: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    if (!open) { CinemaButton("Add a DeoVR-format catalogue", { open = true }); return }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var login by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var downloads by remember { mutableStateOf(false) }
    Column(Modifier.padding(vertical = 8.dp)) {
        Text("A site that publishes its own catalogue in DeoVR's JSON format (its address usually ends in /deovr). Not DeoVR's own app catalogue.",
            style = MaterialTheme.typography.bodySmall, color = Palette.dim)
        TextEntry("Name", name, { name = it })
        TextEntry("Catalogue address", url, { url = it }, url = true)
        TextEntry("Sign-in (only if the site gives one)", login, { login = it })
        TextEntry("Password", password, { password = it }, secret = true)
        Toggle("This site's terms let me keep copies", downloads) { downloads = it }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CinemaButton("Add", { if (url.startsWith("http")) { model.addDeoVr(name, url, login, password, downloads); open = false; added() } else model.say("Enter an http(s) address") }, primary = true)
            CinemaButton("Cancel", { open = false })
        }
    }
}

/** First run, or changing server: find Jellyfin, then Quick Connect (or a username and password). */
@Composable
fun SetupPage(model: VrModel, nav: Nav) {
    var servers by remember { mutableStateOf<List<FoundServer>?>(null) }
    var address by remember { mutableStateOf(model.jellyfin.server) }
    var ticket by remember { mutableStateOf<QuickConnectTicket?>(null) }
    var waiting by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    DisposableEffect(Unit) { model.discover { servers = it }; onDispose { waiting?.cancel() } }

    LazyColumn(Modifier.fillMaxSize().padding(start = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("Welcome to Cinema VR", style = MaterialTheme.typography.displayMedium, color = Palette.ivory)
            Text("Connect your Jellyfin server to watch your VR library. Nothing leaves your network.", style = MaterialTheme.typography.bodyLarge, color = Palette.reading)
        }
        item {
            SectionTitle("Your server")
            val found = servers
            if (found == null) Text("Looking on your network…", color = Palette.dim)
            else if (found.isEmpty()) Text("No server answered on this network. Type its address instead.", color = Palette.dim)
            else Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { found.forEach { s -> Chip("${s.name} · ${s.address}", address == s.address) { address = s.address } } }
            TextEntry("Server address, for example http://192.168.1.20:8096", address, { address = it }, url = true)
        }
        item {
            val t = ticket
            if (t == null) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CinemaButton("Sign in with Quick Connect", {
                    error = null
                    model.startQuickConnect(address) { tk, why ->
                        ticket = tk; error = why
                        if (tk != null) waiting = model.awaitQuickConnect(tk) { ok ->
                            if (ok) { model.say("Signed in"); nav.root(Screen.Home) } else { error = "The code wasn't approved in time"; ticket = null }
                        }
                    }
                }, primary = true)
                CinemaButton("Skip for now", { nav.root(Screen.Home) })
            } else Column {
                Text("Approve this code in Jellyfin on your phone or computer (Settings → Quick Connect):", color = Palette.reading)
                Text(t.code, Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.displayLarge, color = Palette.butter)
                CinemaButton("Cancel", { waiting?.cancel(); ticket = null })
            }
            error?.let { Note(it, Palette.danger) }
        }
        item {
            SectionTitle("Or a username and password", "Only the access token is kept, never the password.")
            TextEntry("Username", user, { user = it })
            TextEntry("Password", password, { password = it }, secret = true)
            CinemaButton("Sign in", { model.signIn(address, user, password) { why -> if (why == null) { password = ""; nav.root(Screen.Home) } else error = why } })
            Spacer(Modifier.height(40.dp))
        }
    }
}

/** Adds a link the owner has: a file, an HLS/DASH stream, an authorised torrent, a file on the server, a studio's private link. */
@Composable
fun AddLinkPage(model: VrModel, nav: Nav) {
    var address by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var projection by remember { mutableStateOf<Projection?>(null) }
    var stereo by remember { mutableStateOf<StereoLayout?>(null) }
    var keep by remember { mutableStateOf(true) }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text("Add a link", style = MaterialTheme.typography.displaySmall, color = Palette.ivory)
            Text("A video you own or may use: a file address, an HLS or DASH stream, a magnet link you're allowed to use, a path on the server, " +
                "or the private download link a studio sent after a purchase. It is stored encrypted on this headset and never shown in lists.",
                style = MaterialTheme.typography.bodyMedium, color = Palette.reading)
            TextEntry("Address", address, { address = it }, url = true)
            val kind = LinkKind.of(address.trim())
            if (address.isNotBlank()) Text("Recognised as: ${kind.label}" + (Studios.forHost(address)?.let { " from ${it.name}" } ?: ""), style = MaterialTheme.typography.bodySmall, color = Palette.dim)
            if (kind == LinkKind.YOUTUBE) Note("YouTube videos open on YouTube; Cinema doesn't download or extract them.")
            TextEntry("Title (optional)", title, { title = it })
            Text("How was it filmed? Leave unset if the file name says (for example _180_LR).", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelLarge, color = Palette.ivoryMuted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { Projection.entries.forEach { p -> Chip(p.label, projection == p) { projection = if (projection == p) null else p } } }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { StereoLayout.entries.forEach { s -> Chip(s.label, stereo == s) { stereo = if (stereo == s) null else s } } }
            if (kind.downloadable && model.acquisition != null) Toggle("Also keep it on my server now", keep) { keep = it }
            Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CinemaButton("Add", {
                    val format = projection?.let { VideoFormat(it, stereo ?: StereoLayout.MONO, if (it == Projection.FISHEYE) 180 else null, false, FormatSource.MANUAL) }
                    model.addLink(address, title.ifBlank { null }, format) { why ->
                        if (why != null) model.say(why)
                        else {
                            val link = model.links.all().firstOrNull { it.address == address.trim() }
                            if (link != null && keep && kind.downloadable && model.acquisition != null) model.requestCopy(model.links.experienceOf(link))
                            else model.say("Added")
                            address = ""; title = ""
                            nav.back()
                        }
                    }
                }, primary = true)
                CinemaButton("Cancel", { nav.back() })
            }
        }
    }
}
