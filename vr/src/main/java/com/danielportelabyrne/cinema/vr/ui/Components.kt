package com.danielportelabyrne.cinema.vr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.danielportelabyrne.cinema.data.vr.Experience
import com.danielportelabyrne.cinema.data.vr.Projection
import com.danielportelabyrne.cinema.data.vr.QuestCompatibility
import com.danielportelabyrne.cinema.data.vr.VrActions

/** A press target sized for a pointer at arm's length: it lights up when the ray is on it. */
@Composable
fun Pressable(onClick: () -> Unit, modifier: Modifier = Modifier, shape: RoundedCornerShape = RoundedCornerShape(12.dp),
              selected: Boolean = false, enabled: Boolean = true, content: @Composable (hovered: Boolean) -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val pressed by source.collectIsPressedAsState()
    val ground = when {
        !enabled -> Palette.glass.copy(alpha = 0.04f)
        pressed -> Palette.butter.copy(alpha = 0.35f)
        selected -> Palette.selected
        hovered -> Palette.glassStrong
        else -> Palette.glass
    }
    Box(
        modifier.clip(shape).background(ground)
            .border(if (hovered && enabled) 2.dp else 1.dp, if (hovered && enabled) Palette.butter else Palette.hairline, shape)
            .hoverable(source).clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
    ) { content(hovered) }
}

@Composable
fun CinemaButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = false, enabled: Boolean = true) {
    Pressable(onClick, modifier, RoundedCornerShape(24.dp), selected = primary, enabled = enabled) {
        Text(text, Modifier.padding(horizontal = 22.dp, vertical = 12.dp), style = MaterialTheme.typography.labelLarge,
            color = if (!enabled) Palette.dim else if (primary) Palette.butter else Palette.ivory)
    }
}

@Composable
fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    Pressable(onClick, shape = RoundedCornerShape(18.dp), selected = selected) {
        Text(text, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium,
            color = if (selected) Palette.butter else Palette.ivoryMuted)
    }
}

@Composable
fun SectionTitle(text: String, caption: String? = null) {
    Column(Modifier.padding(top = 18.dp, bottom = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(4.dp).height(20.dp).background(Brush.verticalGradient(Palette.stripes)))
            Spacer(Modifier.width(10.dp))
            Text(text, style = MaterialTheme.typography.titleLarge, color = Palette.ivory)
        }
        caption?.let { Text(it, Modifier.padding(start = 14.dp, top = 2.dp), style = MaterialTheme.typography.bodySmall, color = Palette.dim) }
    }
}

/** Short facts about an experience, only what the provider said: "VR180 3D · 8K · 60 fps · 12 min". */
fun facts(e: Experience): String = listOfNotNull(
    e.format?.let { f -> if (f.projection == Projection.FLAT) (if (f.stereo.stereo) "3D" else "2D") else f.projection.label + if (f.stereo.stereo) " 3D" else "" },
    e.best?.resolutionLabel, e.maxFps?.let { "${it.toInt()} fps" }, VrActions.duration(e.durationSec)
).joinToString(" · ")

@Composable
fun ExperienceCard(e: Experience, onClick: () -> Unit, width: Dp = 232.dp, badge: String? = null, progress: Float? = null) {
    Pressable(onClick, Modifier.width(width)) { hovered ->
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Palette.placeholder)) {
                if (e.artworkUrl != null) AsyncImage(e.artworkUrl, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Text(e.title.take(1), Modifier.align(Alignment.Center), style = MaterialTheme.typography.displaySmall, color = Palette.dim)
                val tag = badge ?: when { e.inLibrary -> "In library"; else -> null }
                tag?.let {
                    Text(it, Modifier.align(Alignment.TopStart).padding(8.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xCC120D0A))
                        .padding(horizontal = 8.dp, vertical = 3.dp), style = MaterialTheme.typography.labelMedium, color = Palette.butter)
                }
                progress?.let { LinearProgressIndicator(progress = { it }, Modifier.fillMaxWidth().align(Alignment.BottomCenter).height(4.dp), color = Palette.butter, trackColor = Color(0x55000000)) }
            }
            Column(Modifier.padding(10.dp)) {
                Text(e.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall, color = if (hovered) Palette.butter else Palette.ivory)
                val line = facts(e)
                if (line.isNotEmpty()) Text(line, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = Palette.dim)
            }
        }
    }
}

@Composable
fun Shelf(title: String, caption: String?, items: List<Experience>, open: (Experience) -> Unit, badge: (Experience) -> String? = { null }) {
    SectionTitle(title, caption)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        items(items, key = { it.id }) { e -> ExperienceCard(e, { open(e) }, badge = badge(e)) }
    }
}

/** A plain-words line for whether it should play on this headset, from the real decoders. */
fun compatLine(e: Experience, decoders: List<com.danielportelabyrne.cinema.data.vr.DecoderCaps>): String? = when (QuestCompatibility.likely(e, decoders)) {
    true -> "Should play on this headset"
    false -> "Too big for this headset's decoder in every version offered"
    null -> null
}

@Composable
fun Note(text: String, color: Color = Palette.ivoryMuted) {
    Text(text, Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Palette.glass).padding(14.dp),
        style = MaterialTheme.typography.bodyMedium, color = color)
}
