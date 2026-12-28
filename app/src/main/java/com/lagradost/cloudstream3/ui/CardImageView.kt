package com.lagradost.cloudstream3.ui

import android.content.Context
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView

/**
 * The poster of a card. A normal ImageView asks for a new layout of the whole screen each time its picture is
 * swapped for one with other dimensions: once when the old poster is cleared and once when the new one arrives,
 * for every card. Here the card decides the size and never the poster, so drawing it again is enough.
 */
class CardImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {
    private var isSwappingPicture = false

    /** False until the parent has given this view an exact size, then the picture has no say in it */
    private var hasExactSize = false

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        hasExactSize = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY &&
                MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun setImageDrawable(drawable: Drawable?) {
        isSwappingPicture = true
        super.setImageDrawable(drawable)
        isSwappingPicture = false
    }

    override fun requestLayout() {
        if (isSwappingPicture && hasExactSize) return
        super.requestLayout()
    }
}
