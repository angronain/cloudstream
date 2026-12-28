package com.lagradost.cloudstream4.desktop.sync

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.convertValue
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.SavedSource
import com.lagradost.cloudstream4.desktop.data.SyncFile
import com.lagradost.cloudstream4.desktop.data.SyncSnapshot
import com.lagradost.cloudstream4.sync.StorageClock
import com.lagradost.cloudstream4.sync.SyncRecord

/**
 * What a computer leaves in the storage for the other computers: the same as in a sync folder, and what they have to
 * agree on about phones. Phones cannot read it, they get [DesktopLibrary.records] of their profile instead.
 */
data class AwayFile(
    val file: SyncFile,
    /** The number of each profile's key, see StorageRoot.profile. The highest one counts. */
    val keys: Map<String, Int> = emptyMap(),
    /** The profiles that phones of this computer sync with */
    val phones: Set<String> = emptySet(),
) {
    fun write(): ByteArray {
        val root = file.toJson()
        root.set<JsonNode>("keys", mapper.valueToTree(keys))
        root.set<JsonNode>("phones", mapper.valueToTree(phones))
        return mapper.writeValueAsBytes(root)
    }

    companion object {
        fun read(bytes: ByteArray): AwayFile {
            val root = mapper.readTree(bytes)
            return AwayFile(
                SyncFile.read(root),
                root.get("keys")?.let { mapper.convertValue<Map<String, Int>?>(it) }.orEmpty().filterValues { it in 1..MAX_KEYS },
                root.get("phones")?.let { mapper.convertValue<Set<String>?>(it) }.orEmpty(),
            )
        }

        /** More devices than anybody removes. A broken number must not keep the others busy. */
        const val MAX_KEYS = 10_000
    }
}

/** With all times changed by [time] */
internal fun SyncFile.atTime(time: (Long) -> Long): SyncFile = SyncFile(
    main.atTime(time), profile?.let { it.copy(updatedAt = time(it.updatedAt)) },
    profiles.map { it.copy(profile = it.profile.copy(updatedAt = time(it.profile.updatedAt)), library = it.library.atTime(time)) },
    deleted.mapValues { time(it.value) },
)

private fun SyncSnapshot.atTime(time: (Long) -> Long) = copy(
    ratings = ratings.mapValues { it.value.copy(updatedAt = time(it.value.updatedAt)) },
    history = history.map { it.copy(updatedAt = time(it.updatedAt)) },
    positions = positions.mapValues { it.value.copy(updatedAt = time(it.value.updatedAt)) },
    changes = changes.mapValues { time(it.value) },
    ownLists = ownLists.atTime(time),
    savedWords = savedWords.mapValues { it.value.copy(updatedAt = time(it.value.updatedAt)) },
)

internal fun SyncFile.toStorage(ahead: Long) = atTime { StorageClock.toStorage(it, ahead) }
internal fun SyncFile.fromStorage(ahead: Long, now: Long) = atTime { StorageClock.fromStorage(it, ahead, now) }

/**
 * Without what holds a password, token or cookie of some site, by the same rules as for phones: a title or episode with
 * one in its address is left out, together with what is known about when it changed, or that would read as a removal.
 */
internal fun SyncFile.cleaned() = copy(main = main.cleaned(), profiles = profiles.map { it.copy(library = it.library.cleaned()) })

private fun SyncSnapshot.cleaned(): SyncSnapshot {
    fun clean(text: String) = SyncRecord.isClean(text)
    fun clean(headers: Map<String, String>?) = headers.orEmpty().none { (name, value) -> !clean("$name: $value") }
    fun MediaEntry.cleaned() = copy(posterUrl = posterUrl?.takeIf(::clean), posterHeaders = posterHeaders?.takeIf(::clean))
    // Links to the videos have a key in them more often than not, the app looks for them again
    fun SavedSource?.cleaned() = this?.takeIf { clean(it.url) && clean(it.referer) && clean(it.headers) }
    return copy(
        savedAt = 0,
        bookmarks = bookmarks.filter { clean(it.url) }.map { it.cleaned() },
        watchLists = watchLists.filterKeys(::clean),
        ratings = ratings.filterKeys(::clean).mapValues { it.value.copy(media = it.value.media.cleaned()) },
        history = history.filter { clean(it.media.url) && clean(it.episodeData.orEmpty()) }.map { it.copy(media = it.media.cleaned(), source = it.source.cleaned()) },
        positions = positions.filterKeys(::clean).mapValues { it.value.copy(source = it.value.source.cleaned(), mediaUrl = it.value.mediaUrl?.takeIf(::clean)) },
        changes = changes.filterKeys { clean(it.substringAfter(':')) },
        // A title that is missing in a list is no removal, that is only what the list says was removed
        ownLists = ownLists.copy(lists = ownLists.lists.map { list ->
            list.copy(titles = list.titles.filter { clean(it.media.url) }.map { it.copy(media = it.media.cleaned()) }, removed = list.removed.filterKeys(::clean))
        }),
        // The word is worth keeping without the title it is from
        savedWords = savedWords.mapValues { (_, word) -> word.copy(title = word.title?.takeIf { clean(it.url) }?.let { it.copy(posterUrl = it.posterUrl?.takeIf(::clean)) }) },
    )
}
