package com.danielportelabyrne.cinema.vr.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp

/**
 * A field with Cinema's own keyboard: the system keyboard can't reach a panel drawn off-screen, so typing happens here,
 * with keys big enough to point at. [secret] shows dots.
 */
@Composable
fun TextEntry(label: String, value: String, onChange: (String) -> Unit, secret: Boolean = false, url: Boolean = false, onDone: (() -> Unit)? = null) {
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = Palette.ivoryMuted)
        Pressable({ open = !open }, Modifier.fillMaxWidth().padding(top = 4.dp), selected = open) {
            val shown = if (secret) "•".repeat(value.length) else value
            Text(shown.ifEmpty { " " } + if (open) "▏" else "", Modifier.padding(14.dp), style = MaterialTheme.typography.bodyLarge, color = Palette.ivory)
        }
        if (open) Keyboard(value, onChange, url) { open = false; onDone?.invoke() }
    }
}

@Composable
fun Keyboard(value: String, onChange: (String) -> Unit, url: Boolean, onDone: () -> Unit) {
    var layer by remember { mutableStateOf(0) }   // 0 letters, 1 capitals, 2 numbers and symbols
    val rows = when (layer) {
        2 -> listOf("1234567890", "-_/:.@?=&%", "+#~!$*'()", ",;[]")
        else -> listOf("qwertyuiop", "asdfghjkl", "zxcvbnm").map { if (layer == 1) it.uppercase() else it }
    }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(14.dp)).background(Palette.railFill).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (row in rows) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
            for (c in row) Key(c.toString(), Modifier.width(62.dp)) { onChange(value + c) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
            Key(if (layer == 1) "abc" else "ABC", Modifier.width(90.dp)) { layer = if (layer == 1) 0 else 1 }
            Key(if (layer == 2) "abc" else "?123", Modifier.width(90.dp)) { layer = if (layer == 2) 0 else 2 }
            if (url) { Key(".", Modifier.width(62.dp)) { onChange("$value.") }; Key("/", Modifier.width(62.dp)) { onChange("$value/") }; Key(":", Modifier.width(62.dp)) { onChange("$value:") } }
            Key("space", Modifier.width(220.dp)) { onChange("$value ") }
            Key("⌫", Modifier.width(90.dp)) { onChange(value.dropLast(1)) }
            Key("Clear", Modifier.width(90.dp)) { onChange("") }
            Key("Done", Modifier.width(110.dp), primary = true) { onDone() }
        }
    }
}

@Composable
private fun Key(label: String, modifier: Modifier, primary: Boolean = false, onClick: () -> Unit) {
    Pressable(onClick, modifier.height(52.dp), RoundedCornerShape(10.dp), selected = primary) {
        Box(Modifier.fillMaxWidth().height(52.dp), contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.titleMedium, color = if (primary) Palette.butter else Palette.ivory)
        }
    }
}
