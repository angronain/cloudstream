@file:Suppress("unused", "UNUSED_PARAMETER")

package android.view

import android.content.Context
import android.graphics.Paint
import android.os.Handler

/** Nothing of Android is drawn on desktop, this is only what extensions set on the hidden WebView they work with */
open class View(private val context: Context?) {
    private var visibility = VISIBLE
    private var layoutParams: ViewGroup.LayoutParams? = null
    private var tag: Any? = null
    private var id = NO_ID
    private val handler = Handler()

    fun getContext(): Context? = context
    open fun getVisibility(): Int = visibility
    open fun setVisibility(visibility: Int) {
        this.visibility = visibility
    }

    open fun getLayoutParams(): ViewGroup.LayoutParams? = layoutParams
    open fun setLayoutParams(params: ViewGroup.LayoutParams?) {
        layoutParams = params
    }

    open fun getTag(): Any? = tag
    open fun setTag(tag: Any?) {
        this.tag = tag
    }

    open fun getId(): Int = id
    open fun setId(id: Int) {
        this.id = id
    }

    /** It is in no other view */
    fun getParent(): ViewParent? = null
    open fun getHandler(): Handler? = handler
    open fun post(action: Runnable): Boolean = handler.post(action)
    open fun postDelayed(action: Runnable, delayMillis: Long): Boolean = handler.postDelayed(action, delayMillis)
    open fun removeCallbacks(action: Runnable): Boolean {
        handler.removeCallbacks(action)
        return true
    }

    open fun setLayerType(layerType: Int, paint: Paint?) = Unit
    open fun setBackgroundColor(color: Int) = Unit
    open fun setAlpha(alpha: Float) = Unit
    open fun setEnabled(enabled: Boolean) = Unit
    open fun setFocusable(focusable: Boolean) = Unit
    open fun setFocusableInTouchMode(focusableInTouchMode: Boolean) = Unit
    open fun setVerticalScrollBarEnabled(verticalScrollBarEnabled: Boolean) = Unit
    open fun setHorizontalScrollBarEnabled(horizontalScrollBarEnabled: Boolean) = Unit
    fun requestFocus(): Boolean = false
    open fun clearFocus() = Unit
    open fun invalidate() = Unit
    open fun requestLayout() = Unit
    fun measure(widthMeasureSpec: Int, heightMeasureSpec: Int) = Unit
    open fun layout(l: Int, t: Int, r: Int, b: Int) = Unit

    companion object {
        const val VISIBLE = 0
        const val INVISIBLE = 4
        const val GONE = 8
        const val NO_ID = -1
        const val LAYER_TYPE_NONE = 0
        const val LAYER_TYPE_SOFTWARE = 1
        const val LAYER_TYPE_HARDWARE = 2
    }
}

interface ViewParent

abstract class ViewGroup(context: Context?) : View(context), ViewParent {
    open fun addView(child: View?) = Unit
    open fun removeView(view: View?) = Unit
    open fun removeAllViews() = Unit

    open class LayoutParams(@JvmField var width: Int, @JvmField var height: Int) {
        companion object {
            const val MATCH_PARENT = -1
            const val WRAP_CONTENT = -2
        }
    }
}
