package com.lagradost.cloudstream3.desktopsync

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import com.lagradost.cloudstream4.sync.SyncThumb
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * What the account thinks of a title: not for me, like or love. This has nothing to do with the favorites, and is only
 * for the desktop app, which suggests titles with it. Nobody else gets it.
 */
@Serializable
data class TitleThumb(
    @JsonProperty("id") @SerialName("id") val id: Int,
    @JsonProperty("url") @SerialName("url") val url: String,
    @JsonProperty("apiName") @SerialName("apiName") val apiName: String,
    @JsonProperty("name") @SerialName("name") val name: String,
    @JsonProperty("type") @SerialName("type") val type: String?,
    @JsonProperty("posterUrl") @SerialName("posterUrl") val posterUrl: String?,
    @JsonProperty("year") @SerialName("year") val year: Int?,
    @JsonProperty("thumb") @SerialName("thumb") val thumb: SyncThumb,
    @JsonProperty("time") @SerialName("time") val time: Long,
)

object TitleThumbs {
    const val FOLDER = "result_thumb"

    fun get(id: Int): SyncThumb? = getKey<TitleThumb>("$currentAccount/$FOLDER", id.toString())?.thumb

    /** Null takes it back */
    fun set(id: Int, title: LoadResponse, thumb: SyncThumb?) {
        val folder = "$currentAccount/$FOLDER"
        if (thumb == null) {
            removeKey(folder, id.toString())
            LibraryTimes.changed(LibraryTimes.THUMB_REMOVED, id)
            return
        }
        setKey(
            folder, id.toString(),
            TitleThumb(id, title.url, title.apiName, title.name, title.type.name, title.posterUrl, title.year, thumb, System.currentTimeMillis())
        )
        DesktopSync.libraryChanged()
    }
}
