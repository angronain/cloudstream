package com.lagradost.cloudstream3.ui.result

import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream4.sync.SyncThumb

/** Shows which of the thumbs is chosen: it is filled in, and selected, which screen readers say as well */
fun Map<SyncThumb, MaterialButton>.show(chosen: SyncThumb?) = forEach { (thumb, button) ->
    val isChosen = thumb == chosen
    button.isSelected = isChosen
    button.setIconResource(
        when (thumb) {
            SyncThumb.Down -> if (isChosen) R.drawable.ic_baseline_thumb_down_24 else R.drawable.ic_outline_thumb_down_24
            SyncThumb.Up -> if (isChosen) R.drawable.ic_baseline_thumb_up_24 else R.drawable.ic_outline_thumb_up_24
            SyncThumb.Love -> if (isChosen) R.drawable.ic_baseline_favorite_24 else R.drawable.ic_baseline_favorite_border_24
        }
    )
}
