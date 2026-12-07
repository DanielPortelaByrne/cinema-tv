package com.danielportelabyrne.cinema.vr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.danielportelabyrne.cinema.data.vr.Acquisition
import com.danielportelabyrne.cinema.data.vr.AcquisitionStatus
import com.danielportelabyrne.cinema.data.vr.Experience
import com.danielportelabyrne.cinema.data.vr.ExperienceCategory
import com.danielportelabyrne.cinema.data.vr.Projection
import com.danielportelabyrne.cinema.data.vr.VrActions
import com.danielportelabyrne.cinema.data.vr.VrFilters
import com.danielportelabyrne.cinema.vr.data.VrModel
import com.danielportelabyrne.cinema.vr.player.Scene
import com.danielportelabyrne.cinema.vr.player.VrPlayer
import kotlinx.coroutines.delay

/** Where the panel is. The rail's pages are roots; a detail page sits on top of the page it was opened from. */
sealed class Screen {
    object Home : Screen()
    object Search : Screen()
    object Library : Screen()
    object Downloads : Screen()
    object Settings : Screen()
    object Setup : Screen()
    object AddLink : Screen()
    data class Detail(val experience: Experience) : Screen()
}

class Nav(private val model: VrModel, private val player: VrPlayer) {
    val stack = mutableStateListOf<Screen>(if (model.signedIn || model.settings.deoVrSources.isNotEmpty()) Screen.Home else Screen.Setup)
    val top: Screen get() = stack.last()

    fun go(s: Screen) { stack += s }
    fun root(s: Screen) { stack.clear(); stack += s }

    /** Back: out of the film first, then down the page stack. False at the root. */
    fun back(): Boolean {
        if (player.isActive) { player.stop(); return true }
        if (stack.size > 1) { stack.removeAt(stack.lastIndex); return true }
        return false
    }
}

@Composable
fun VrRoot(model: VrModel, player: VrPlayer, scene: Scene, nav: Nav) {
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF1A120D), Palette.bg)))) {
        if (player.isActive) PlayerControls(model, player, scene)
        else Row(Modifier.fillMaxSize()) {
            if (nav.top != Screen.Setup) Rail(nav, model)
            Box(Modifier.weight(1f).fillMaxHeight().padding(start = 8.dp, end = 28.dp, top = 20.dp)) {
                when (val s = nav.top) {
                    Screen.Home -> HomePage(model, nav)
                    Screen.Search -> SearchPage(model, nav)
                    Screen.Library -> LibraryPage(model, nav)
                    Screen.Downloads -> DownloadsPage(model, nav)
                    Screen.Settings -> SettingsPage(model, nav)
                    Screen.Setup -> SetupPage(model, nav)
                    Screen.AddLink -> AddLinkPage(model, nav)
                    is Screen.Detail -> DetailPage(model, player, nav, s.experience)
                }
            }
        }
        model.message?.let { text ->
            LaunchedEffect(text) { delay(4500); if (model.message == text) model.message = null }
            Text(text, Modifier.align(Alignment.BottomCenter).padding(24.dp).clip(RoundedCornerShape(20.dp)).background(Palette.railFill)
                .padding(horizontal = 22.dp, vertical = 12.dp), style = MaterialTheme.typography.titleSmall, color = Palette.ivory)
        }
    }
}

@Composable
private fun Rail(nav: Nav, model: VrModel) {
    Column(Modifier.width(210.dp).fillMaxHeight().background(Palette.railFill).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Cinema VR", Modifier.padding(bottom = 14.dp, top = 6.dp), style = MaterialTheme.typography.headlineSmall, color = Palette.butter)
        val root = nav.stack.first()
        for ((label, s) in listOf("Home" to Screen.Home, "Search" to Screen.Search, "Library" to Screen.Library, "Downloads" to Screen.Downloads, "Settings" to Screen.Settings)) {
            Pressable({ nav.root(s) }, Modifier.fillMaxWidth(), selected = root == s) {
                Text(label + if (s == Screen.Downloads) model.downloads.count { it.status.active }.takeIf { it > 0 }?.let { "  ·  $it" }.orEmpty() else "",
                    Modifier.padding(horizontal = 16.dp, vertical = 14.dp), style = MaterialTheme.typography.titleMedium, color = if (root == s) Palette.butter else Palette.ivory)
            }
        }
        Spacer(Modifier.weight(1f))
        model.update?.let { u -> Pressable({ nav.root(Screen.Settings) }, Modifier.fillMaxWidth()) {
            Text("Update ready: 1.${u.build}", Modifier.padding(12.dp), style = MaterialTheme.typography.labelMedium, color = Palette.butter) } }
        Text("Trigger to select · stick to scroll · B back · X recenter", style = MaterialTheme.typography.bodySmall, color = Palette.dim)
    }
}

@Composable
fun HomePage(model: VrModel, nav: Nav) {
    val home = model.home
    DisposableEffect(Unit) { model.watchDownloads(true); onDispose { model.watchDownloads(false) } }
    if (home == null) { Loading("Gathering your VR experiences…"); return }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            home.featured?.let { f -> Hero(f, home.featuredFrom) { nav.go(Screen.Detail(f)) } }
            if (home.failures.isNotEmpty()) Note("Couldn't reach ${home.failures.joinToString()}; showing everything else.", Palette.danger)
            if (home.shelves.isEmpty()) EmptyHome(model, nav)
        }
        items(home.shelves, key = { it.key }) { s ->
            Shelf(s.title, s.caption, s.items, { nav.go(Screen.Detail(it)) }) { e ->
                VrActions.downloadOf(e, model.downloads)?.takeIf { it.status.active || it.status == AcquisitionStatus.PAUSED }?.let { "${((it.progress ?: 0.0) * 100).toInt()}%" }
            }
        }
        item { Spacer(Modifier.height(40.dp)) }
    }
}

@Composable
private fun EmptyHome(model: VrModel, nav: Nav) {
    Column(Modifier.padding(top = 30.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Nothing to show yet", style = MaterialTheme.typography.headlineMedium, color = Palette.ivory)
        Note(when {
            !model.signedIn -> "Sign in to your Jellyfin server to see your VR library, and add a DeoVR-format catalogue or your own links for more."
            else -> "Your VR library in Jellyfin (\"${model.settings.libraryName}\") is empty, and no catalogue is set up. Add a DeoVR-format catalogue in Settings, or add a link you own."
        })
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!model.signedIn) CinemaButton("Connect Jellyfin", { nav.root(Screen.Setup) }, primary = true)
            CinemaButton("Add a link", { nav.go(Screen.AddLink) })
            CinemaButton("Settings", { nav.root(Screen.Settings) })
        }
    }
}

@Composable
private fun Hero(e: Experience, from: String?, open: () -> Unit) {
    Pressable(open, Modifier.fillMaxWidth().height(300.dp), RoundedCornerShape(18.dp)) {
        Box(Modifier.fillMaxSize()) {
            (e.backdropUrl ?: e.artworkUrl)?.let { AsyncImage(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Color(0xF0120D0A), Color(0x00120D0A)))))
            Column(Modifier.align(Alignment.CenterStart).padding(32.dp).width(520.dp)) {
                from?.let { Text("Featured · $it", style = MaterialTheme.typography.labelLarge, color = Palette.butter) }
                Text(e.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.displaySmall, color = Palette.ivory)
                Text(facts(e), style = MaterialTheme.typography.bodyMedium, color = Palette.ivoryMuted)
                e.description?.let { Text(it, Modifier.padding(top = 8.dp), maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, color = Palette.reading) }
            }
        }
    }
}

@Composable
fun Loading(text: String) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(color = Palette.butter)
        Text(text, Modifier.padding(top = 14.dp), color = Palette.ivoryMuted)
    }
}

@Composable
fun SearchPage(model: VrModel, nav: Nav) {
    var query by remember { mutableStateOf("") }
    var filters by remember { mutableStateOf(VrFilters()) }
    var results by remember { mutableStateOf<List<Experience>?>(null) }
    var total by remember { mutableIntStateOf(0) }
    var failures by remember { mutableStateOf<List<String>>(emptyList()) }
    var run by remember { mutableIntStateOf(0) }
    LaunchedEffect(run, filters) {
        results = null
        model.search(query, filters, 0) { r -> results = r.items; total = r.total; failures = r.failures }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            TextEntry("Search every provider", query, { query = it }) { run++ }
            FilterBar(filters, model) { filters = it }
            if (failures.isNotEmpty()) Note("Couldn't search ${failures.joinToString()}.", Palette.danger)
        }
        val r = results
        if (r == null) item { Box(Modifier.fillMaxWidth().height(200.dp)) { Loading("Searching…") } }
        else if (r.isEmpty()) item { Note(if (filters.active) "Nothing matches these filters. Unknown details never match a filter, so try fewer." else "Nothing found.") }
        else {
            item { Text("$total found", Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.labelLarge, color = Palette.dim) }
            items(r.chunked(4)) { row ->
                Row(Modifier.padding(bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) { row.forEach { e -> ExperienceCard(e, { nav.go(Screen.Detail(e)) }) } }
            }
            if (r.size < total) item {
                CinemaButton("Show more", { model.search(query, filters, r.size) { more -> results = r + more.items } })
            }
        }
    }
}

@Composable
private fun FilterBar(f: VrFilters, model: VrModel, set: (VrFilters) -> Unit) {
    Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(ExperienceCategory.entries) { c -> Chip(c.label, f.category == c) { set(f.copy(category = if (f.category == c) null else c)) } }
        }
        androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Chip("180°", f.projection == Projection.EQUIRECT_180) { set(f.copy(projection = if (f.projection == Projection.EQUIRECT_180) null else Projection.EQUIRECT_180)) } }
            item { Chip("360°", f.projection == Projection.EQUIRECT_360) { set(f.copy(projection = if (f.projection == Projection.EQUIRECT_360) null else Projection.EQUIRECT_360)) } }
            item { Chip("Fisheye", f.projection == Projection.FISHEYE) { set(f.copy(projection = if (f.projection == Projection.FISHEYE) null else Projection.FISHEYE)) } }
            item { Chip("3D", f.stereo == true) { set(f.copy(stereo = if (f.stereo == true) null else true)) } }
            item { Chip("2D", f.stereo == false) { set(f.copy(stereo = if (f.stereo == false) null else false)) } }
            item { Chip("4K+", f.minWidth == 3800) { set(f.copy(minWidth = if (f.minWidth == 3800) null else 3800)) } }
            item { Chip("8K", f.minWidth == 7600) { set(f.copy(minWidth = if (f.minWidth == 7600) null else 7600)) } }
            item { Chip("60 fps", f.minFps == 50.0) { set(f.copy(minFps = if (f.minFps == 50.0) null else 50.0)) } }
            item { Chip("Under 10 min", f.maxDurationSec == 600) { set(f.copy(maxDurationSec = if (f.maxDurationSec == 600) null else 600)) } }
            item { Chip("Free", f.free == true) { set(f.copy(free = if (f.free == true) null else true)) } }
            item { Chip("Streams", f.streamable == true) { set(f.copy(streamable = if (f.streamable == true) null else true)) } }
            item { Chip("Can keep", f.downloadable == true) { set(f.copy(downloadable = if (f.downloadable == true) null else true)) } }
            item { Chip("In library", f.inLibrary == true) { set(f.copy(inLibrary = if (f.inLibrary == true) null else true)) } }
            item { Chip("Plays here", f.questCompatible == true) { set(f.copy(questCompatible = if (f.questCompatible == true) null else true)) } }
            item { Chip("Comfortable", f.comfort == "comfortable") { set(f.copy(comfort = if (f.comfort == "comfortable") null else "comfortable")) } }
            item { Chip("Still camera", f.cameraMotion == "static") { set(f.copy(cameraMotion = if (f.cameraMotion == "static") null else "static")) } }
        }
        val providers = remember { model.providers().map { it.id to it.name } }
        if (providers.size > 1) androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(providers) { (id, name) -> Chip(name, f.providerId == id) { set(f.copy(providerId = if (f.providerId == id) null else id)) } }
        }
    }
}

@Composable
fun LibraryPage(model: VrModel, nav: Nav) {
    val home = model.home
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Library", Modifier.weight(1f), style = MaterialTheme.typography.displaySmall, color = Palette.ivory)
                CinemaButton("Add a link", { nav.go(Screen.AddLink) })
            }
        }
        if (home == null) { item { Box(Modifier.height(200.dp)) { Loading("Loading…") } }; return@LazyColumn }
        val wanted = listOf("continue", "library", "favourites", "watched", "downloads")
        val shelves = home.shelves.filter { it.key in wanted || it.key.startsWith("section:links") }
        if (shelves.isEmpty()) item { Note("Your VR library is empty. Experiences you keep on your server appear here, with favourites and what you watched.") }
        items(shelves, key = { it.key }) { s -> Shelf(s.title, s.caption, s.items, { nav.go(Screen.Detail(it)) }) }
    }
}

@Composable
fun DownloadsPage(model: VrModel, nav: Nav) {
    DisposableEffect(Unit) { model.watchDownloads(true); model.testAcquisition(); onDispose { model.watchDownloads(false) } }
    var confirm by remember { mutableStateOf<Acquisition?>(null) }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("Downloads", style = MaterialTheme.typography.displaySmall, color = Palette.ivory)
            Text("Kept on your server, so they carry on with the headset off. The TV shows the same list.", style = MaterialTheme.typography.bodyMedium, color = Palette.dim)
            model.serviceHealth?.storage?.let { s ->
                Column(Modifier.padding(vertical = 10.dp)) {
                    Text("${VrActions.size(s.freeBytes)} free of ${VrActions.size(s.totalBytes)} · VR library ${VrActions.size(s.libraryBytes)} in ${s.libraryCount} videos",
                        style = MaterialTheme.typography.labelLarge, color = Palette.ivoryMuted)
                    LinearProgressIndicator(progress = { if (s.totalBytes > 0) 1f - s.freeBytes.toFloat() / s.totalBytes else 0f }, Modifier.fillMaxWidth().padding(top = 6.dp), color = Palette.terracotta)
                }
            }
            if (model.acquisition == null) Note("Set up the VR download service in Settings to keep experiences on your server.")
            model.downloadsError?.let { Note(it, Palette.danger) }
            if (model.acquisition != null && model.downloads.isEmpty() && model.downloadsError == null) Note("Nothing downloading. Open an experience and choose Keep on my server.")
        }
        items(model.downloads, key = { it.id }) { a -> DownloadRow(a, model, nav) { confirm = a } }
        item { Spacer(Modifier.height(30.dp)) }
    }
    confirm?.let { a ->
        Box(Modifier.fillMaxSize().background(Color(0xD0000000)), contentAlignment = Alignment.Center) {
            Column(Modifier.width(620.dp).clip(RoundedCornerShape(18.dp)).background(Palette.railFill).padding(26.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Delete \"${a.title}\" from your server?", style = MaterialTheme.typography.headlineSmall, color = Palette.ivory)
                Text("The video file, its details and its Jellyfin entry are deleted for good" + (a.bytesTotal?.let { ", freeing ${VrActions.size(it)}." } ?: ".") +
                    " Removing only the entry keeps the file.", style = MaterialTheme.typography.bodyMedium, color = Palette.reading)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CinemaButton("Delete the file", { model.removeDownload(a, true); confirm = null }, primary = true)
                    CinemaButton("Only remove from the list", { model.removeDownload(a, false); confirm = null })
                    CinemaButton("Cancel", { confirm = null })
                }
            }
        }
    }
}

@Composable
private fun DownloadRow(a: Acquisition, model: VrModel, nav: Nav, askDelete: () -> Unit) {
    var fresh by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Palette.glass).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(a.title, style = MaterialTheme.typography.titleMedium, color = Palette.ivory)
                Text(listOfNotNull(a.status.label, a.strategy.label, a.quality, a.sourceHost).joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                    color = if (a.status == AcquisitionStatus.FAILED || a.status == AcquisitionStatus.EXPIRED) Palette.danger else Palette.dim)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (a.status == AcquisitionStatus.AVAILABLE && a.jellyfinItemId != null)
                    CinemaButton("Open", { nav.go(Screen.Detail(Experience("jellyfin", a.jellyfinItemId!!, a.title, format = a.format, jellyfinItemId = a.jellyfinItemId))) }, primary = true)
                if (a.canPause && a.status == AcquisitionStatus.DOWNLOADING) CinemaButton("Pause", { model.downloadAction(a.id, "pause") })
                if (a.status == AcquisitionStatus.PAUSED) CinemaButton("Resume", { model.downloadAction(a.id, "resume") })
                if (a.status.retryable) CinemaButton("Retry", { model.downloadAction(a.id, "retry") })
                if (!a.status.terminal) CinemaButton("Cancel", { model.downloadAction(a.id, "cancel") })
                if (a.status.terminal) CinemaButton("Delete…", askDelete)
            }
        }
        if (a.status.active || a.status == AcquisitionStatus.PAUSED) {
            LinearProgressIndicator(progress = { (a.progress ?: 0.0).toFloat() }, Modifier.fillMaxWidth().padding(top = 10.dp), color = Palette.butter)
            Text(VrActions.progressLine(a), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted)
        }
        a.error?.let { Text(it, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall, color = Palette.danger) }
        if (a.status == AcquisitionStatus.EXPIRED) TextEntry("Paste a fresh link to carry on (the part already downloaded is kept)", fresh, { fresh = it }, url = true) {
            if (fresh.isNotBlank()) { model.downloadAction(a.id, "retry", fresh.trim()); fresh = "" }
        }
        a.probe?.let { p ->
            Text(listOfNotNull(p.codec?.uppercase(), p.width?.let { w -> "$w×${p.height}" }, p.fps?.let { "${it.toInt()} fps" }, p.bitrateKbps?.let { "${it / 1000} Mbit/s" }).joinToString(" · "),
                Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = Palette.dim)
            val fits = p.codec == null || p.width == null || p.height == null ||
                com.danielportelabyrne.cinema.data.vr.QuestDeviceProfile.canDecode(com.danielportelabyrne.cinema.vr.device.QuestDecoders.video, p.codec!!, p.width!!, p.height!!, p.fps)
            if (a.status == AcquisitionStatus.AVAILABLE && !fits)
                Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("This headset's decoder can't take this file.", style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted)
                    CinemaButton("Make a 5.7K copy", { model.makeQuestCopy(a, 2880) })
                    CinemaButton("Make a 4K copy", { model.makeQuestCopy(a, 2048) })
                }
        }
    }
}

@Composable
fun Thumb(url: String?, modifier: Modifier = Modifier) {
    Box(modifier.aspectRatio(16f / 9f).clip(RoundedCornerShape(14.dp)).background(Palette.placeholder)) {
        url?.let { AsyncImage(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
fun Dot() = Box(Modifier.size(6.dp).clip(RoundedCornerShape(3.dp)).background(Palette.butter))
