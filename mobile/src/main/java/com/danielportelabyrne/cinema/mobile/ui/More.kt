package com.danielportelabyrne.cinema.mobile.ui

import android.app.Activity
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.danielportelabyrne.cinema.data.movies.ByteSize
import com.danielportelabyrne.cinema.data.movies.Kind
import com.danielportelabyrne.cinema.data.movies.DownloadAction
import com.danielportelabyrne.cinema.data.movies.DownloadActionResult
import com.danielportelabyrne.cinema.data.movies.QueueItem
import com.danielportelabyrne.cinema.data.movies.SeerrRequest
import com.danielportelabyrne.cinema.data.movies.Stage
import com.danielportelabyrne.cinema.data.update.AvailableUpdate
import com.danielportelabyrne.cinema.mobile.Model
import com.danielportelabyrne.cinema.mobile.Screen
import com.danielportelabyrne.cinema.mobile.offline.DownloadText
import com.danielportelabyrne.cinema.mobile.offline.OfflineCopy
import com.danielportelabyrne.cinema.mobile.offline.OfflineShare
import kotlinx.coroutines.delay

@Composable
fun MoreScreen(model: Model) {
    var update by remember { mutableStateOf<AvailableUpdate?>(null) }
    var checking by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        TabHeader("More", listOf("Cinema", "Build ${model.updater.currentBuild}"))
        LazyColumn {
            item { Entry(Icons.Filled.SettingsRemote, "TV remote", model.remote.current?.let { "Paired with ${it.name}" } ?: "Control Cinema on a TV") { model.push(Screen.Remote) } }
            item { Entry(Icons.Filled.PhoneAndroid, "On this phone", "${model.offline.copies.size} offline ${if (model.offline.copies.size == 1) "copy" else "copies"}") { model.push(Screen.Offline) } }
            item { Entry(Icons.Filled.CloudDownload, "Downloads", "What Sonarr and Radarr are fetching") { model.push(Screen.Downloads) } }
            item { Entry(Icons.Filled.PlaylistAdd, "Requests", if (model.seerr.isSignedIn) "Your Seerr requests" else "Sign in to Seerr in Settings") { model.push(Screen.Requests) } }
            item { Entry(Icons.Filled.Settings, "Settings", "Jellyfin, Seerr, country, helper services") { model.push(Screen.Settings) } }
            item {
                val sub = when {
                    checking -> "Checking…"
                    update != null -> "Build ${update!!.build} is ready. Tap to install."
                    else -> "Build ${model.updater.currentBuild}. Tap to check."
                }
                Entry(Icons.Filled.SystemUpdate, "Updates", sub) {
                    val u = update
                    if (u != null) { model.toast("Downloading build ${u.build}…"); model.bg({ model.updater.install(u) }) { ok -> if (ok != true) model.toast("The update didn't download") } }
                    else { checking = true; model.bg({ model.updater.check() }) { checking = false; update = it; if (it == null) model.toast("Cinema is up to date") } }
                }
            }
        }
    }
}

@Composable
private fun Entry(icon: ImageVector, title: String, sub: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Palette.butter)
        Column(Modifier.padding(start = 16.dp).weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Palette.ivory)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted)
        }
        Icon(Icons.AutoMirrored.Filled.ArrowForward, null, tint = Palette.ivoryMuted)
    }
    HorizontalDivider(color = Palette.surface)
}

@Composable
fun OfflineScreen(model: Model) {
    val context = LocalContext.current
    var preparing by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf<Pair<OfflineCopy, OfflineShare>?>(null) }
    var exportId by rememberSaveable { mutableStateOf<String?>(null) }
    var exportToken by rememberSaveable { mutableStateOf<Long?>(null) }
    fun export(work: () -> Unit) {
        exporting = true
        model.toast("Exporting to Downloads…")
        model.bg(work) {
            exporting = false
            model.toast(if (it != null) "Exported to Downloads" else "Couldn't export the download")
        }
    }
    val saveDocument = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val copy = exportId?.let(model.offline::find)?.takeIf { it.token == exportToken }
        exportId = null
        exportToken = null
        if (result.resultCode == Activity.RESULT_OK) result.data?.data?.let { target ->
            export { OfflineShare.exportToDocument(model.context, copy, target) }
        }
    }
    sharing?.let { (copy, share) ->
        AlertDialog(
            onDismissRequest = { sharing = null },
            containerColor = Color(0xFF241A13),
            title = { Text("Share download", color = Palette.ivory) },
            text = {
                Column {
                    Text(share.filename, color = Palette.ivoryMuted)
                    val note = when {
                        share.exceedsWhatsAppLimit -> "This file exceeds WhatsApp’s 2 GB document limit. You can still share it through other apps."
                        !share.containerKnown -> "Cinema couldn’t identify the video format."
                        else -> "To send the original through WhatsApp, export it and attach it as a document."
                    }
                    Text(note, Modifier.padding(top = 8.dp), color = Palette.ivoryMuted)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    sharing = null
                    runCatching { context.startActivity(share.shareIntent(context)) }
                        .onFailure { model.toast("Couldn't share the download") }
                }) { Text("Share", color = Palette.butter) }
            },
            dismissButton = {
                TextButton(enabled = !exporting, onClick = {
                    sharing = null
                    if (Build.VERSION.SDK_INT >= 29) {
                        export { share.exportToDownloads(model.context) }
                    } else {
                        exportId = copy.id
                        exportToken = copy.token
                        runCatching { saveDocument.launch(share.createDocumentIntent()) }.onFailure {
                            exportId = null
                            exportToken = null
                            model.toast("Couldn't open Downloads")
                        }
                    }
                }) { Text("Export to Downloads", color = Palette.butter) }
            },
        )
    }
    Column(Modifier.fillMaxSize()) {
        TabHeader("On this phone", listOf("Offline"), RibbonShape.LOOP)
        val copies = model.offline.copies
        val waiting = model.waiting.items
        if (copies.isEmpty() && waiting.isEmpty()) { Empty("Nothing kept on this phone yet. Use Download on a film or an episode; it downloads over Wi-Fi."); return }
        val current = model.offline.next()?.id
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            if (waiting.isNotEmpty()) item { RowTitle("Waiting for your server") }
            items(waiting, key = { "waiting:" + it.key }) { w ->
                Row(Modifier.fillMaxWidth().padding(16.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    RemoteImage(model, w.poster, Modifier.width(56.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)))
                    Column(Modifier.padding(start = 12.dp).weight(1f)) {
                        Text(w.name, style = MaterialTheme.typography.titleSmall, color = Palette.ivory)
                        Text(if (w.kind == Kind.MOVIE) "Film" else "${w.episodes.size} ${if (w.episodes.size == 1) "episode" else "episodes"} to come", style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted)
                        Text("Saves to this phone once your server has it.", style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted)
                    }
                    IconButton(onClick = { model.waiting.remove(w.key) }) { Icon(Icons.Filled.Close, "Don't save to phone", tint = Palette.ivoryMuted) }
                }
            }
            items(copies, key = { it.id }) { c ->
                Row(Modifier.fillMaxWidth().clickable(enabled = c.complete || c.failed) { if (c.failed) model.retryDownload(c.id) else model.playOffline(c.id) }.padding(16.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    RemoteImage(model, model.offline.posterOf(c), Modifier.width(56.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)))
                    Column(Modifier.padding(start = 12.dp).weight(1f)) {
                        Text(c.name, style = MaterialTheme.typography.titleSmall, color = Palette.ivory)
                        c.subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted) }
                        when {
                            c.failed -> Text("Download failed. ${c.status.orEmpty()} Tap to try again.", style = MaterialTheme.typography.bodySmall, color = Palette.terracotta)
                            !c.complete -> {
                                WaveBar(c.progress, Modifier.padding(top = 6.dp))
                                // How far it has got always shows; the line under it says how fast, or why it is not moving.
                                Text(DownloadText.amount(c.doneBytes, c.sizeBytes), style = MaterialTheme.typography.titleSmall, color = Palette.ivory, modifier = Modifier.padding(top = 4.dp))
                                val note = if (c.id != current) "Waiting its turn" else c.status ?: DownloadText.pace(c.speed, c.doneBytes, c.sizeBytes) ?: "Connecting…"
                                Text(note, style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted)
                            }
                            else -> c.sizeBytes?.let { Text(ByteSize.format(it), style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted) }
                        }
                    }
                    if (c.complete) {
                        Icon(Icons.Filled.PlayArrow, null, tint = Palette.butter)
                        IconButton(enabled = !preparing, onClick = {
                            preparing = true
                            model.bg({ OfflineShare.from(model.context, c) }) { share ->
                                preparing = false
                                if (share == null) model.toast("Couldn't open the download")
                                else if (model.offline.wants(c.id, c.token)) sharing = c to share
                            }
                        }) { Icon(Icons.Filled.Share, "Share download", tint = Palette.ivoryMuted) }
                    }
                    IconButton(onClick = { model.offline.remove(c.id) }) { Icon(Icons.Filled.Delete, "Delete from phone", tint = Palette.ivoryMuted) }
                }
            }
        }
    }
}

@Composable
fun DownloadsScreen(model: Model) {
    var removing by remember { mutableStateOf<QueueItem?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun prioritize(item: QueueItem, action: DownloadAction) {
        busy = true
        model.bg({ model.queue.prioritize(item, action) }) { result ->
            busy = false
            model.toast(when (result) {
                DownloadActionResult.DONE -> if (action == DownloadAction.NEXT) "Moved ${item.title} to the front" else "Starting ${item.title} now"
                DownloadActionResult.QUEUE_DISABLED -> "Queueing is off. Use Download now."
                DownloadActionResult.NEEDS_SIGN_IN -> "Sign in to the torrent client in Settings"
                DownloadActionResult.NOT_CONFIGURED -> "Check the torrent client in Settings"
                DownloadActionResult.NOT_FOUND -> "This download has finished or left the queue"
                else -> "Couldn't change the download"
            })
        }
    }
    removing?.let { item ->
        AlertDialog(onDismissRequest = { removing = null },
            title = { Text("Remove ${item.title}?") },
            text = { Text("This deletes the finished torrent and its downloaded files. The library copy is kept.") },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    model.bg({ model.queue.removeCompleted(item) }) { ok ->
                        model.toast(if (ok == true) "Download removed" else "Couldn't remove download")
                    }
                }) { Text("Remove files") }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Keep") } })
    }
    var items by remember { mutableStateOf<List<QueueItem>?>(null) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            model.bg({ model.queue.items() }) { r -> failed = r == null; items = r.orEmpty() }
            delay(5000)
        }
    }
    Column(Modifier.fillMaxSize()) {
        TabHeader("Downloads", listOf("Sonarr", "Radarr"), RibbonShape.LOOP)
        val list = items
        when {
            list == null -> LoadingLine("Asking your servers")
            failed && list.isEmpty() -> Empty("Couldn't read Sonarr or Radarr. Sign in to Seerr as an admin, or add them in Settings.")
            list.isEmpty() -> Empty("Nothing is downloading.")
            else -> LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(list, key = { "${it.source}-${it.id}" }) { q ->
                    Column(Modifier.fillMaxWidth().padding(16.dp, 10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(q.title, style = MaterialTheme.typography.titleSmall, color = Palette.ivory)
                                Text(listOfNotNull(q.detail, q.status.replaceFirstChar { it.uppercase() },
                                    q.etaSeconds?.let { "${it / 60} min left" }, q.speedBytes?.let { "${ByteSize.format(it)}/s" }).joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted)
                            }
                            if (q.canCancel) TextButton(onClick = {
                                model.bg({ model.queue.cancel(q) }) { ok -> model.toast(if (ok == true) "Cancelled ${q.title}" else "Couldn't cancel ${q.title}"); if (ok == true) items = items?.filterNot { it === q } }
                            }) { Text("Cancel", color = Palette.terracotta) }
                        }
                        if (q.canPrioritize) Row {
                            TextButton(enabled = !busy, onClick = { prioritize(q, DownloadAction.NEXT) }) {
                                Text("Download next", color = Palette.terracotta)
                            }
                            TextButton(enabled = !busy, onClick = { prioritize(q, DownloadAction.NOW) }) {
                                Text("Download now", color = Palette.terracotta)
                            }
                        }
                        if (q.canRemoveCompleted) TextButton(onClick = { removing = q }) {
                            Text("Remove download and files", color = Palette.terracotta)
                        }
                        q.progress()?.let { WaveBar(it, Modifier.padding(top = 6.dp)) }
                    }
                }
            }
        }
    }
}

@Composable
fun RequestsScreen(model: Model) {
    var list by remember { mutableStateOf<List<SeerrRequest>?>(null) }
    val names = remember { mutableStateMapOf<Int, Pair<String, String?>>() }
    LaunchedEffect(Unit) {
        model.bg({ model.seerr.requestsOrNull() }) { r ->
            list = r.orEmpty()
            r.orEmpty().forEach { req -> model.bg({ model.seerr.titleInfo(req.kind, req.tmdbId) }) { info -> if (info != null) names[req.id] = info } }
        }
    }
    Column(Modifier.fillMaxSize()) {
        TabHeader("Requests", listOf("Seerr"), RibbonShape.SWOOP)
        val l = list
        when {
            !model.seerr.isSignedIn -> Empty("Sign in to Seerr in Settings to see your requests.")
            l == null -> LoadingLine("Asking Seerr")
            l.isEmpty() -> Empty("No requests yet. Find a title and press Request.")
            else -> LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(l, key = { it.id }) { r ->
                    val info = names[r.id]
                    Row(Modifier.fillMaxWidth().padding(16.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        RemoteImage(model, info?.second, Modifier.width(48.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)))
                        Column(Modifier.padding(start = 12.dp).weight(1f)) {
                            Text(info?.first ?: "…", style = MaterialTheme.typography.titleSmall, color = Palette.ivory)
                            Text(when (r.stage) {
                                Stage.WAITING_APPROVAL -> "Waiting for approval"; Stage.SEARCHING -> "Searching"; Stage.DOWNLOADING -> "Downloading"
                                Stage.READY -> "Ready to watch"; Stage.DECLINED -> "Declined"; Stage.FAILED -> "Failed"
                            } + if (r.seasons.isNotEmpty()) " · Seasons ${r.seasons.joinToString(", ")}" else "", style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted)
                            r.progress()?.takeIf { r.stage == Stage.DOWNLOADING }?.let {
                                WaveBar(it, Modifier.padding(top = 6.dp))
                            }
                        }
                        if (r.stage == Stage.SEARCHING || r.stage == Stage.FAILED) {
                            TextButton(onClick = {
                                model.bg({
                                    if (model.seerr.hasRequestHelper) model.seerr.retrySearch(r.id)
                                    else model.queue.searchAgain(r)
                                }) { ok -> model.toast(if (ok == true) "Search started" else "Couldn't start search") }
                            }) { Text("Search again", color = Palette.terracotta) }
                        }
                        if (r.canCancel) TextButton(onClick = {
                            model.bg({ model.queue.cancelRequest(r) }) { ok -> model.toast(if (ok == true) "Request cancelled" else "Couldn't cancel"); if (ok == true) list = list?.filterNot { it.id == r.id } }
                        }) { Text("Cancel", color = Palette.terracotta) }
                    }
                }
            }
        }
    }
}
