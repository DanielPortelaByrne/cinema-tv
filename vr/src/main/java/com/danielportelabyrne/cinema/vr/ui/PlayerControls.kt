package com.danielportelabyrne.cinema.vr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.danielportelabyrne.cinema.data.vr.FormatOverride
import com.danielportelabyrne.cinema.data.vr.Projection
import com.danielportelabyrne.cinema.data.vr.StereoLayout
import com.danielportelabyrne.cinema.vr.data.VrModel
import com.danielportelabyrne.cinema.vr.player.Scene
import com.danielportelabyrne.cinema.vr.player.VrPlayer

/** The panel over a playing film: where it plays from, transport, the format (kept per experience), diagnostics. */
@Composable
fun PlayerControls(model: VrModel, player: VrPlayer, scene: Scene) {
    val e = player.current ?: return
    val f = player.format
    Column(Modifier.fillMaxSize().padding(28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(e.title, style = MaterialTheme.typography.headlineMedium, color = Palette.ivory)
                // Always say which copy is playing: the library's, or the provider's stream.
                Text(listOfNotNull(player.source?.label, player.sourceDetail).joinToString(" · "), style = MaterialTheme.typography.labelLarge,
                    color = if (player.source == VrPlayer.Source.LIBRARY) Palette.teal else Palette.butter)
            }
            if (player.loading) CircularProgressIndicator(color = Palette.butter)
        }
        player.error?.let { Note(it, Palette.danger) }
        if (f == null) Note("This video doesn't say how it was filmed, so it's shown flat. If it looks like two pictures or a stretched circle, choose its format below; Cinema remembers it.")

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(time(player.positionMs), color = Palette.ivoryMuted)
            Slider(value = if (player.durationMs > 0) player.positionMs.toFloat() / player.durationMs else 0f,
                onValueChange = { player.seekTo((it * player.durationMs).toLong()) }, modifier = Modifier.weight(1f),
                colors = SliderDefaults.colors(thumbColor = Palette.butter, activeTrackColor = Palette.butter, inactiveTrackColor = Palette.hairline))
            Text(time(player.durationMs), color = Palette.ivoryMuted)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CinemaButton("−30 s", { player.seekBy(-30_000) })
            CinemaButton("−10 s", { player.seekBy(-10_000) })
            CinemaButton(if (player.playing) "Pause" else "Play", { player.togglePause() }, primary = true)
            CinemaButton("+10 s", { player.seekBy(10_000) })
            CinemaButton("+30 s", { player.seekBy(30_000) })
            CinemaButton("Recenter", { scene.recenterRequested = true })
            CinemaButton("Hide", { scene.controlsVisible = false })
            CinemaButton("Stop", { player.stop() })
        }

        val o = model.local.override(e.id) ?: FormatOverride(null, null, null, null)
        Text("Format" + (f?.let { " · now ${it.projection.label}, ${it.stereo.label}" + if (it.swapEyes) ", eyes swapped" else "" } ?: ""),
            style = MaterialTheme.typography.titleMedium, color = Palette.ivory)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (p in Projection.entries) Chip(p.label, f?.projection == p) { player.override(o.copy(projection = p)) }
            Chip("190° fisheye", f?.projection == Projection.FISHEYE && f.fovDegrees == 190) { player.override(o.copy(projection = Projection.FISHEYE, fovDegrees = 190)) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (s in StereoLayout.entries) Chip(s.label, f?.stereo == s) { player.override(o.copy(stereo = s, projection = o.projection ?: f?.projection ?: Projection.FLAT)) }
            Chip("Swap eyes", f?.swapEyes == true) { player.override(o.copy(swapEyes = !(f?.swapEyes ?: false), projection = o.projection ?: f?.projection ?: Projection.FLAT)) }
            if (!scene.immersive) {
                Chip("Smaller", false) { player.override(o.copy(zoom = ((o.zoom ?: 1f) - 0.15f).coerceAtLeast(0.4f), projection = o.projection ?: f?.projection ?: Projection.FLAT)) }
                Chip("Bigger", false) { player.override(o.copy(zoom = ((o.zoom ?: 1f) + 0.15f).coerceAtMost(2.5f), projection = o.projection ?: f?.projection ?: Projection.FLAT)) }
            }
            Chip("As the file says", false) { player.override(null) }
            Chip(if (player.showDiagnostics) "Hide details" else "Playback details", player.showDiagnostics) { player.showDiagnostics = !player.showDiagnostics }
        }
        if (player.showDiagnostics) {
            val d = player.diagnostics
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Palette.glass).padding(14.dp)) {
                listOf(
                    "Playback" to d.method, "Picture" to d.resolution, "Codec" to d.codec, "Decoder" to d.decoder, "Bitrate" to d.bitrate,
                    "Frame rate" to d.fps, "Dropped frames" to "${d.dropped} of ${d.rendered}", "Buffer" to (if (d.buffering) "buffering" else "${d.bufferedSec} s ahead"),
                    "Headset frame rate" to "${d.renderFps} fps",
                    "Projection" to (f?.let { it.projection.label + (it.fovDegrees?.let { v -> " $v°" } ?: "") } ?: "unknown, shown flat"),
                    "Stereo" to (f?.stereo?.label ?: "unknown"), "Format from" to (f?.source?.name?.lowercase() ?: "nothing")
                ).filter { it.second.isNotBlank() }.chunked(2).forEach { row ->
                    Row { row.forEach { (k, v) -> Text("$k: $v", Modifier.width(460.dp), style = MaterialTheme.typography.bodySmall, color = Palette.ivoryMuted) } }
                }
            }
        }
        Text("A play/pause · stick left/right ±10 s with the controls hidden · B hides the controls, then stops · X recenters",
            style = MaterialTheme.typography.bodySmall, color = Palette.dim)
    }
}

private fun time(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
