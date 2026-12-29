package com.lagradost.cloudstream3.together

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lagradost.cloudstream4.compose.CloudStreamThemeAppSettings
import com.lagradost.cloudstream4.together.RoomTitle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Shows [Together] over the screens of the app, which are made of views */
object TogetherHost {
    fun show() {
        Together.dialog.value = TogetherDialog.Main
    }

    /** From the page of a title. A show has to be chosen by playing one of its episodes, so [title] is only for a movie. */
    fun showFor(title: RoomTitle?) {
        Together.suggest(title?.takeIf { it.movie == true })
        show()
    }

    /** The dialog can be called for anywhere in the app, also by a link and by the others in the room */
    fun attach(activity: ComponentActivity) {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                Together.dialog.map { it != null }.distinctUntilChanged().collect { isOpen -> if (isOpen) activity.addDialog() }
            }
        }
    }

    private const val TAG = "together_dialog"

    private fun ComponentActivity.addDialog() {
        val root = findViewById<ViewGroup>(android.R.id.content) ?: return
        if (root.findViewWithTag<View>(TAG) != null) return
        val view = ComposeView(this).apply { tag = TAG }
        view.setContent {
            CloudStreamThemeAppSettings {
                TogetherDialogs {
                    Together.dialog.value = null
                    Together.farewell.value = null
                    // Gone at once, another one may be asked for right away
                    view.tag = null
                    root.post { root.removeView(view) }
                }
            }
        }
        root.addView(view, ViewGroup.LayoutParams(0, 0))
    }

    /** What happens in the room, over the video in [parent]. Nothing in it can be touched or focused. */
    fun addNotices(parent: ViewGroup) {
        if (parent.findViewWithTag<View>("together_notices") != null) return
        val view = ComposeView(parent.context).apply {
            tag = "together_notices"
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { CloudStreamThemeAppSettings { RoomNotices() } }
        }
        parent.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
}
