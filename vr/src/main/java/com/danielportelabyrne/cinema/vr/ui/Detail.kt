package com.danielportelabyrne.cinema.vr.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.danielportelabyrne.cinema.data.vr.AcquisitionStatus
import com.danielportelabyrne.cinema.data.vr.Experience
import com.danielportelabyrne.cinema.data.vr.Studios
import com.danielportelabyrne.cinema.data.vr.VrActions
import com.danielportelabyrne.cinema.vr.data.VrModel
import com.danielportelabyrne.cinema.vr.device.QuestDecoders
import com.danielportelabyrne.cinema.vr.player.VrPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One experience: everything its provider says about it, and only the actions it really supports. Playing the library
 * copy and streaming from the provider are separate buttons, so it is always clear which one is playing.
 */
@Composable
fun DetailPage(model: VrModel, player: VrPlayer, nav: Nav, start: Experience) {
    var e by remember(start.id) { mutableStateOf(start) }
    var related by remember(start.id) { mutableStateOf<List<Experience>>(emptyList()) }
    var favourite by remember(start.id) { mutableStateOf(model.local.isFavourite(start.id)) }
    var busy by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    LaunchedEffect(start.id) { model.details(start) { full, rel -> e = full; related = rel } }
    DisposableEffect(start.id) { model.watchDownloads(true); onDispose { model.watchDownloads(false) } }

    val provider = model.provider(e)
    val download = VrActions.downloadOf(e, model.downloads)
    val libraryId = e.jellyfinItemId ?: download?.jellyfinItemId?.takeIf { download.status == AcquisitionStatus.AVAILABLE }
    val resume = model.local.resumeMs(e.id)

    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(26.dp)) {
                Thumb(e.backdropUrl ?: e.artworkUrl, Modifier.width(420.dp))
                Column(Modifier.weight(1f)) {
                    Text(e.title, style = MaterialTheme.typography.displaySmall, color = Palette.ivory)
                    Text(listOfNotNull(e.creator, provider?.name ?: e.providerId, e.published).joinToString(" · "), style = MaterialTheme.typography.labelLarge, color = Palette.butter)
                    Text(facts(e), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium, color = Palette.ivoryMuted)
                    val more = listOfNotNull(e.format?.let { "Format: ${it.projection.label}, ${it.stereo.label}" + (it.fovDegrees?.let { f -> ", $f°" } ?: "") + " (from ${it.source.name.lowercase()})" } ?: "Format: not stated; you'll be asked",
                        e.audio?.let { "Audio: $it" }, e.access.takeIf { it.name != "UNKNOWN" }?.let { "Access: ${it.label}" },
                        e.cameraMotion?.let { "Camera: $it" }, e.comfort?.let { "Comfort: $it" }, compatLine(e, QuestDecoders.video))
                    more.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.dim) }
                    if (e.categories.isNotEmpty()) Text(e.categories.joinToString { it.label }, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted)
                }
            }
        }
        item {
            Row(Modifier.padding(vertical = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (libraryId != null) {
                    val target = e.copy(jellyfinItemId = libraryId)
                    CinemaButton(if (resume != null) "Resume from your library" else "Play from your library", { player.playLibrary(target) }, primary = true)
                    if (resume != null) CinemaButton("From the start", { player.playLibrary(target, fromStart = true) })
                }
                if (e.streamable && provider != null && e.providerId != "jellyfin") CinemaButton("Stream from ${provider.name}", {
                    busy = "Asking ${provider.name}…"
                    scope.launch {
                        val (media, why) = withContext(Dispatchers.IO) { VrActions.streamFromProvider(e, provider, model.settings.quality, QuestDecoders.video) }
                        busy = null
                        if (media != null) player.playResolved(e, media, VrPlayer.Source.PROVIDER) else model.say(why ?: "Can't stream it")
                    }
                }, primary = libraryId == null)
                if (e.hasPreview) CinemaButton("Preview", {
                    scope.launch {
                        val media = withContext(Dispatchers.IO) { VrActions.preview(e, provider) }
                        if (media != null) player.playResolved(e, media, VrPlayer.Source.PREVIEW) else model.say("The preview isn't available")
                    }
                })
                if (libraryId == null && download == null) {
                    val why = VrActions.cannotRequest(e, provider, model.acquisition)
                    if (why == null) CinemaButton("Keep on my server", { model.requestCopy(e) })
                }
                CinemaButton(if (favourite) "★ Favourite" else "☆ Favourite", { favourite = model.toggleFavourite(e) })
                e.sourcePage?.let { page -> CinemaButton("Open source", { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }) }
            }
            busy?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.dim) }
            if (libraryId == null && download == null) VrActions.cannotRequest(e, provider, model.acquisition)?.takeIf { e.providerId != "jellyfin" }?.let {
                Text("Keeping a copy: $it", style = MaterialTheme.typography.bodySmall, color = Palette.dim)
            }
            Studios.ALL.firstOrNull { it.name == e.creator }?.let { s -> Note(s.policy) }
        }
        download?.takeIf { it.status != AcquisitionStatus.AVAILABLE }?.let { d ->
            item {
                Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Text("On your server: ${d.status.label}", style = MaterialTheme.typography.titleMedium, color = Palette.ivory)
                    if (d.status.active || d.status == AcquisitionStatus.PAUSED) {
                        LinearProgressIndicator(progress = { (d.progress ?: 0.0).toFloat() }, Modifier.fillMaxWidth().padding(vertical = 6.dp), color = Palette.butter)
                        Text(VrActions.progressLine(d), style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted)
                    }
                    d.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.danger) }
                    Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (d.canPause && d.status == AcquisitionStatus.DOWNLOADING) CinemaButton("Pause", { model.downloadAction(d.id, "pause") })
                        if (d.status == AcquisitionStatus.PAUSED) CinemaButton("Resume", { model.downloadAction(d.id, "resume") })
                        if (d.status.retryable) CinemaButton("Retry", { model.downloadAction(d.id, "retry") })
                        if (!d.status.terminal) CinemaButton("Cancel", { model.downloadAction(d.id, "cancel") })
                        CinemaButton("All downloads", { nav.root(Screen.Downloads) })
                    }
                }
            }
        }
        e.description?.let { item { Text(it, Modifier.padding(bottom = 12.dp), style = MaterialTheme.typography.bodyLarge, color = Palette.reading) } }
        if (e.variants.size > 1 || e.variants.any { it.width != null }) item {
            SectionTitle("Versions")
            e.variants.forEach { v ->
                Text(listOfNotNull(v.label, v.resolutionLabel, v.width?.let { "${it}×${v.height}" }, v.fps?.let { "${it.toInt()} fps" }, v.codec?.uppercase(),
                    v.bitrateKbps?.let { "${it / 1000} Mbit/s" }, v.sizeBytes?.let { VrActions.size(it) },
                    if (v.streamable) "streams" else null, if (v.downloadable) "can keep" else null).distinct().joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted)
            }
        }
        if (e.tags.isNotEmpty()) item { Text(e.tags.joinToString("  ·  "), Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall, color = Palette.dim) }
        if (related.isNotEmpty()) item { Shelf("More like this", null, related, { nav.go(Screen.Detail(it)) }) }
        item { Spacer(Modifier.height(40.dp)) }
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) { CinemaButton("Back", { nav.back() }) }
}
