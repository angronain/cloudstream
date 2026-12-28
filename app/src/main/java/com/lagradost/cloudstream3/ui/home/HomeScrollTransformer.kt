package com.lagradost.cloudstream3.ui.home

import android.view.View
import android.view.ViewGroup
import androidx.core.view.children
import androidx.viewpager2.widget.ViewPager2

class HomeScrollTransformer : ViewPager2.PageTransformer {
    override fun transformPage(page: View, position: Float) {
        //page.translationX = -position * page.width / 2.0f

        //val params = RecyclerView.LayoutParams(
        //    RecyclerView.LayoutParams.MATCH_PARENT,
        //    0
        //)
        //page.layoutParams = params
        //progressBar?.layoutParams = params

        val padding = (-position * page.width / 2).toInt()
        // Moving the children looks the same as a padding on both sides, but a changed padding
        // asks for a new layout of the whole home screen, and this runs for every frame of the swipe
        (page as? ViewGroup)?.children?.forEach { it.translationX = padding.toFloat() }
    }
}