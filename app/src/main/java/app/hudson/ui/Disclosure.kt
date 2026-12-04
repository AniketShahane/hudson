package app.hudson.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hudson.R

/*
 * Progressive disclosure. Every screen leads with what you came for; anything that explains it
 * waits behind a small ⓘ. A tap unfolds a short note in place, the same way everywhere, and a
 * second tap folds it away. No dialogs, no new pages.
 */

/** The small ⓘ. A full 48 dp to tap, drawn small and quiet so it never competes with the content. */
@Composable
internal fun InfoButton(open: Boolean, about: String, onToggle: () -> Unit, tint: Color = SwissTheme.colors.muted, openTint: Color = SwissTheme.colors.ink) {
    Box(
        Modifier.size(40.dp).clip(CircleShape)
            .clickable(role = Role.Button, onClickLabel = if (open) "Hide" else "Explain") { onToggle() }
            .semantics { stateDescription = if (open) "Expanded" else "Collapsed" },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_info), contentDescription = "About $about", tint = if (open) openTint else tint, modifier = Modifier.size(16.dp))
    }
}

/** What an ⓘ unfolds: one or two quiet sentences. */
@Composable
internal fun InfoNote(visible: Boolean, text: String, modifier: Modifier = Modifier, color: Color = SwissTheme.colors.muted) {
    Unfold(visible = visible) {
        Text(text, style = Type.body.copy(fontSize = 13.sp, lineHeight = 18.sp), color = color, modifier = modifier.padding(start = 4.dp, end = 4.dp, bottom = 8.dp))
    }
}

/** A section heading with an ⓘ beside it, and the note it unfolds underneath. */
@Composable
internal fun InfoLabel(text: String, info: String, topPadding: Int = 24) {
    var open by rememberSaveable(text) { mutableStateOf(false) }
    Column(Modifier.padding(top = (topPadding - 12).coerceAtLeast(0).dp, bottom = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = Type.label, color = SwissTheme.colors.muted, modifier = Modifier.padding(start = 4.dp).semantics { heading() })
            InfoButton(open, text.lowercase(), { open = !open })
        }
        InfoNote(open, info)
    }
}
