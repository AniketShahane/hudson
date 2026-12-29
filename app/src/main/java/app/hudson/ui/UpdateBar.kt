package app.hudson.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hudson.update.UpdateState

/** What to say about an update: a line, a quieter line, and the word on the button (null: nothing to press). */
internal data class UpdateWords(val title: String, val note: String, val action: String?)

internal fun UpdateState.words(): UpdateWords? = when (this) {
    UpdateState.None -> null
    is UpdateState.Available -> UpdateWords("Update to ${release.versionName}", release.notes.ifEmpty { "A new version is ready" }, "UPDATE")
    is UpdateState.NeedsPermission -> UpdateWords("Allow Hudson to update itself", "Turn on the switch, come back, tap Update", "UPDATE")
    is UpdateState.Downloading -> UpdateWords("Getting ${release.versionName}", "$percent%", null)
    is UpdateState.Installing -> UpdateWords("Installing ${release.versionName}", "Hudson will close; open it again after", null)
    is UpdateState.Failed -> UpdateWords("Update did not finish", reason, "TRY AGAIN")
}

/** One line above the tabs, only while there is an update to offer. */
@Composable
internal fun UpdateBar(state: UpdateState, onUpdate: () -> Unit) {
    val s = SwissTheme.colors
    val words = state.words()
    Unfold(visible = words != null) {
        if (words == null) return@Unfold
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).clip(RoundedCornerShape(16.dp)).background(s.block)
                .clickable(enabled = words.action != null, role = Role.Button, onClick = onUpdate)
                .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(words.title, style = Type.bodyBold.copy(fontSize = 15.sp), color = s.ink)
                Text(words.note, style = Type.body.copy(fontSize = 13.sp, lineHeight = 18.sp), color = s.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            words.action?.let { Text(it, style = Type.label, color = s.ink, modifier = Modifier.padding(start = 12.dp)) }
        }
    }
}
