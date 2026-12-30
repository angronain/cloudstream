package com.lagradost.cloudstream3.ui.home

import android.view.View
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.SearchResponse

/** A card of a row. [index] is only where it was, the row may have others in front of it by now. */
data class CardPlace(val url: String, val name: String, val index: Int) {
    /** Where the card is now. If it is gone, the one that took its place. Null if there is none. */
    fun findIn(cards: List<SearchResponse>): Int? {
        if (cards.isEmpty()) return null
        val same = cards.indexOfFirst { it.url == url && it.name == name }
        return if (same >= 0) same else index.coerceIn(cards.indices)
    }

    companion object {
        /** The card that has the focus in this row */
        fun focusedIn(row: RecyclerView): CardPlace? {
            val index = row.focusedChild?.let(row::getChildAdapterPosition) ?: return null
            val card = (row.adapter as? HomeChildItemAdapter)?.getItemOrNull(index) ?: return null
            return CardPlace(card.url, card.name, index)
        }
    }
}

/** How many frames a row gets to show a card that it has to scroll to first */
private const val TRIES = 12

/** Calls [attempt] once in each frame until it says that it is done, or [otherwise] when it never does */
internal fun View.eachFrameUntil(tries: Int = TRIES, otherwise: () -> Unit = {}, attempt: () -> Boolean) {
    if (attempt()) return
    if (tries <= 0) return otherwise()
    postOnAnimation { eachFrameUntil(tries - 1, otherwise, attempt) }
}

/** False if the row has to scroll to the card first, ask again in the next frame */
internal fun RecyclerView.tryToFocus(card: CardPlace): Boolean {
    // The place of a card is only right once the last change of the list is on the screen
    if (hasPendingAdapterUpdates()) return false
    val index = (adapter as? HomeChildItemAdapter)?.immutableCurrentList?.let(card::findIn) ?: return false
    val view = findViewHolderForAdapterPosition(index)?.itemView
    if (view == null || !view.isVisible) {
        scrollToPosition(index)
        return false
    }
    return view.hasFocus() || view.requestFocus()
}

/** Shows [cards] in a row, and the focus stays on the card that has it, wherever that one is now */
internal fun RecyclerView.submitAndKeepFocus(cards: List<SearchResponse>) {
    val adapter = adapter as? HomeChildItemAdapter ?: return
    val focused = CardPlace.focusedIn(this)
    adapter.submitList(cards) {
        if (focused != null && cards.isNotEmpty()) eachFrameUntil { tryToFocus(focused) }
    }
}
