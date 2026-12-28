package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.Thumb
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.generated.resources.Res
import com.lagradost.cloudstream4.desktop.generated.resources.favorite
import com.lagradost.cloudstream4.desktop.generated.resources.thumb_down
import com.lagradost.cloudstream4.desktop.generated.resources.thumb_up
import org.jetbrains.compose.resources.painterResource

/** Not for me, like or love, next to the other pills of a title. Pressing the chosen one again takes it back. */
@Composable
internal fun Thumbs(chosen: Thumb?, onChoose: (Thumb?) -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.12f))) {
        Thumb.entries.forEach { thumb ->
            val isChosen = thumb == chosen
            val (label, icon) = when (thumb) {
                Thumb.Down -> tr("Not for me") to Res.drawable.thumb_down
                Thumb.Up -> tr("Like") to Res.drawable.thumb_up
                Thumb.Love -> tr("Love it") to Res.drawable.favorite
            }
            Icon(
                painterResource(icon), label,
                tint = if (isChosen) Color.Black else Color.White,
                modifier = Modifier.clip(RoundedCornerShape(50))
                    .background(if (isChosen) Color.White else Color.Transparent)
                    .toggleable(isChosen, role = Role.Checkbox) { onChoose(if (isChosen) null else thumb) }
                    .padding(horizontal = 13.dp, vertical = 11.dp).size(18.dp),
            )
        }
    }
}
