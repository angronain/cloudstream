package com.lagradost.cloudstream4.together

import java.net.URI
import java.net.URISyntaxException

/**
 * Where somebody watches the title of the room from: the public name of an extension and the public address of the
 * repository it is from. Never a page, a video or which other extensions they have. It is only ever told by hand, to
 * people of the room who asked. For whoever gets it, it is a text of somebody else and nothing more.
 */
data class TitleSource(val name: String, val repository: String) {
    companion object {
        const val MAX_NAME = 40
        const val MAX_ADDRESS = 200

        /**
         * Null if it is nothing to tell others or to show: a repository only counts at an ordinary public address. One at
         * home, with a name and password or with something behind a question mark could give away more than which it is.
         * The same goes for what arrives, so an address of the reader's own network is no use either.
         */
        fun of(name: String, repository: String): TitleSource? {
            val clean = cleanText(name, MAX_NAME)
            if (clean.isEmpty() || repository.length > MAX_ADDRESS || repository.any { it !in '!'..'~' }) return null
            val address = try {
                URI(repository)
            } catch (_: URISyntaxException) {
                return null
            }
            val host = address.host?.lowercase() ?: return null
            val isPublic = '.' in host && !host.endsWith(".") && host.substringAfterLast('.').let { end -> end.any(Char::isLetter) && end !in HOME }
            val isPlain = address.scheme.equals("https", ignoreCase = true) && address.rawUserInfo == null && address.rawQuery == null && address.rawFragment == null
            return if (isPublic && isPlain) TitleSource(clean, repository) else null
        }

        private val HOME = setOf("local", "localhost", "lan", "home", "internal", "arpa", "test", "invalid")
    }
}

/** What one person says of where the title is found. Only for the one with this number, see [RoomState.opened], so nothing old is told of the next one. */
data class SourceWord(val opened: Long, val asks: Boolean = false, val source: TitleSource? = null)

/** What the person [id] told those who asked */
data class ToldSource(val id: Int, val source: TitleSource)
