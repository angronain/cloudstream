package com.lagradost.cloudstream3.ui

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.view.animation.Animation
import android.widget.ImageView
import androidx.annotation.MainThread
import androidx.core.view.children
import androidx.core.view.doOnAttach
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import coil3.SingletonImageLoader
import coil3.dispose
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.result
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.utils.ImageLoader
import java.lang.ref.WeakReference

/**
 * The view of a screen while something else is open on top of it. Android throws the view of a fragment away then, and
 * a box with a slow processor needs a long moment to make it again. This one is taken out of the window too, so it does
 * not draw, animate or load anything, but it can be put back as it was.
 *
 * Only one is kept at a time. When a video starts it gives its pictures back, and when Android runs out of memory all of it.
 *
 * @param builtFrom everything that decides how the view looks. If it is not the same later, the view is of no use
 */
class KeptView<T : ViewBinding>(binding: T, private val builtFrom: Any) {
    /** A picture that Coil has loaded into [view]. Lives as a tag there, as Coil forgets it once it is told not to load it again. */
    private class Picture(val view: ImageView, val request: ImageRequest, val bytes: Long) {
        // Weak, or a picture that was given back would still be in memory
        private val drawable = WeakReference(view.drawable)
        val isShown get() = view.drawable != null && view.drawable === drawable.get()
    }

    private var binding: T? = binding
    private val context = binding.root.context.applicationContext
    private var pictures = emptyList<Picture>()
    private val released = mutableListOf<Picture>()

    private val memory = object : ComponentCallbacks2 {
        override fun onConfigurationChanged(newConfig: Configuration) = Unit

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = letGo()

        override fun onTrimMemory(level: Int) = when (whatToFree(level)) {
            Free.PICTURES -> releasePictures()
            Free.ALL -> letGo()
        }
    }

    init {
        latest?.get()?.letGo()
        latest = WeakReference(this)
        context.registerComponentCallbacks(memory)
        safe {
            pictures = picturesIn(binding.root)
            // Coil loads the picture of each view again once the view is back in a window, even if it is still there
            pictures.forEach { it.view.dispose() }
            release(overLimit(pictures, ImageLoader.memoryLimit(context)) { it.bytes })
        }
    }

    private fun picturesIn(view: View): List<Picture> = when (view) {
        is ImageView -> listOfNotNull(pictureOf(view))
        is ViewGroup -> view.children.flatMap(::picturesIn).toList()
        else -> emptyList()
    }

    private fun pictureOf(view: ImageView): Picture? {
        val result = view.result
        val picture = when {
            result is SuccessResult -> Picture(view, result.request, result.image.size)
            // Something is loading or could not be loaded. Coil goes on with it later
            result != null -> null
            // Has been here before
            else -> (view.getTag(R.id.kept_picture) as? Picture)?.takeIf { it.isShown }
        }
        view.setTag(R.id.kept_picture, picture)
        return picture?.takeIf { it.isShown }
    }

    private fun release(which: List<Picture>) {
        which.forEach { it.view.setImageDrawable(null) }
        released += which
        pictures = pictures - which.toSet()
    }

    /** What is left takes little: the cards without their posters */
    @MainThread
    fun releasePictures() {
        val root = binding?.root ?: return
        release(pictures)
        emptyCaches(root)
    }

    /** Lists keep a few cards beside the visible ones, with their pictures */
    private fun emptyCaches(view: View) {
        if (view is RecyclerView) {
            view.setItemViewCacheSize(0)
            view.setItemViewCacheSize(LIST_CACHE)
        }
        (view as? ViewGroup)?.children?.forEach(::emptyCaches)
    }

    @MainThread
    fun letGo() {
        binding = null
        context.unregisterComponentCallbacks(memory)
        pictures = emptyList()
        released.clear()
        if (latest?.get() === this) latest = null
    }

    /** The view as it was, null if it has been let go or if it would look different now. Can be asked only once. */
    @MainThread
    fun takeBack(builtFrom: Any): T? {
        val view = binding?.takeIf { this.builtFrom == builtFrom }
        val again = released.toList()
        letGo()
        if (view == null) return null
        (view.root.parent as? ViewGroup)?.removeView(view.root)
        val loader = SingletonImageLoader.get(context)
        // Coil starts a request again when its view gets into a window, so it is not asked for before
        again.forEach { picture -> picture.view.doOnAttach { loader.enqueue(picture.request) } }
        return view
    }

    enum class Free { PICTURES, ALL }

    companion object {
        /** What a RecyclerView has unless told otherwise */
        private const val LIST_CACHE = 2

        private var latest: WeakReference<KeptView<*>>? = null

        /** A video needs the memory more. Without any left to spare, the view itself goes too. */
        @MainThread
        fun makeRoom(isMemoryLow: Boolean) {
            latest?.get()?.run { if (isMemoryLow) letGo() else releasePictures() }
        }

        /** Android tells how badly it needs memory. Hidden or a little short is no reason to build it all again. */
        @Suppress("DEPRECATION")
        fun whatToFree(level: Int): Free = when (level) {
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> Free.PICTURES

            else -> Free.ALL
        }

        /** Which ones do not fit into [limit]. The largest go first: one background takes as much as 20 posters. */
        fun <P> overLimit(pictures: List<P>, limit: Long, bytes: (P) -> Long): List<P> {
            var sum = 0L
            return pictures.sortedBy(bytes).dropWhile { sum += bytes(it); sum <= limit }
        }
    }
}

/** For a fragment that is to be there, or gone, at once. Null would stand for the animation of the navigation. */
fun noAnimation(): Animation = object : Animation() {}.apply { duration = 0 }
