package com.lagradost.cloudstream4.desktop.failover

/** What the player shows of the search in other extensions */
data class Elsewhere(
    /** Nothing plays, the other extensions are searched for the title */
    val isLooking: Boolean = false,
    /** The ones that are asked right now */
    val asking: List<String> = emptyList(),
    /** Pages that may have the title, for the person to pick from */
    val candidates: List<OtherMatch> = emptyList(),
    /** The person asked for the list, and it is still being made */
    val isListing: Boolean = false,
    /** The extension they picked had no link that plays */
    val nothingIn: String? = null,
)
