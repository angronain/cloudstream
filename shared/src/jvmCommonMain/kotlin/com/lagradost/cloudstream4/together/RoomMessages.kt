package com.lagradost.cloudstream4.together

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.text.Normalizer

/** What the room watches: never a site, an address or anything of a library */
data class RoomTitle(
    val name: String,
    val year: Int? = null,
    val movie: Boolean? = null,
    val tmdbId: Int? = null,
    val imdbId: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
) {
    /** If both are the same movie or show, whichever episode. Names differ from site to site, so either the ids or the name will do. */
    fun isSameTitle(other: RoomTitle): Boolean {
        if (movie != null && other.movie != null && movie != other.movie) return false
        if (imdbId != null && other.imdbId != null) return imdbId == other.imdbId
        if (tmdbId != null && other.tmdbId != null && movie != null && other.movie != null) return tmdbId == other.tmdbId
        val gap = if (year != null && other.year != null) kotlin.math.abs(year - other.year) else 0
        return plain(name) == plain(other.name) && gap <= if (movie == false) 30 else 1
    }

    /** A page that has no seasons counts as its first one */
    fun isSameEpisode(other: RoomTitle) = isSameTitle(other) && episode == other.episode && (season ?: 1) == (other.season ?: 1)

    companion object {
        /** Only its letters and digits, sites write the rest as they like */
        private fun plain(name: String): String {
            val letters = Normalizer.normalize(name.lowercase().replace("&", " and "), Normalizer.Form.NFD).replace(Regex("""\p{M}+"""), "")
            return letters.replace(Regex("""^\s*the\s"""), "").filter(Char::isLetterOrDigit).ifEmpty { name.trim().lowercase() }
        }
    }

    /** With nothing in it that makes no sense */
    fun cleaned() = RoomTitle(
        cleanText(name, MAX_NAME).ifEmpty { "?" }, year?.takeIf { it in 1850..2200 }, movie, tmdbId?.takeIf { it > 0 }, imdbId?.takeIf(IMDB::matches),
        season?.takeIf { it in 0..10_000 }, episode?.takeIf { it in 0..100_000 },
    )
}

private const val MAX_NAME = 200
private const val MAX_NICKNAME = 24
/** No film is longer than two days */
const val MAX_POSITION = 48 * 60 * 60_000L
private val IMDB = Regex("""tt\d{5,10}""")

/** One line of real characters: nothing invisible, nothing that turns the text around it */
fun cleanText(text: String, max: Int): String {
    val clean = text.replace(Regex("""[\p{Cc}\p{Cf}\p{Co}\p{Cn}\p{Zl}\p{Zp}]"""), " ").replace(Regex("""\s+"""), " ").trim()
    if (clean.length <= max) return clean
    // Not through the middle of a character
    return clean.take(if (clean[max - 1].isHighSurrogate()) max - 1 else max).trim()
}

fun cleanNickname(text: String) = cleanText(text, MAX_NICKNAME)

/** What someone's player does */
enum class Doing {
    /** The title is not open there, or no source of it plays */
    Away,
    /** Looking for a source */
    Loading,
    Buffering,
    Paused,
    Playing,
    /** At the end of the video */
    Finished,
}

enum class MoveKind { Play, Pause, Seek, Open, GoOn }

/** What someone did, for everybody. It is sent again until the host has it, and [number] tells that it is the same one. */
data class Move(val number: Long, val kind: MoveKind, val positionMs: Long = 0, val title: RoomTitle? = null)

/** What everybody tells the host, again and again. Each one says everything, so one that is lost is made up for by the next. */
data class MemberStatus(
    val name: String,
    /** When it was sent, by the clock of who sent it */
    val sentAt: Long,
    val doing: Doing = Doing.Away,
    /** In the time of the room, without this person's own [shift][RoomMember.shiftMs] */
    val positionMs: Long = 0,
    val lengthMs: Long = 0,
    /** The last jump of the room, see [RoomState.jump], that this player has done and is ready after */
    val jump: Long = 0,
    /** How long the last message of the host took */
    val delayMs: Long = 0,
    val moves: List<Move> = emptyList(),
    val reaction: Reaction? = null,
    /** Asks for [RoomState.marks] */
    val wantsMarks: Boolean = false,
    val isLeaving: Boolean = false,
    /** Null from versions before 4.16 */
    val word: SourceWord? = null,
)

/** One of [Reaction.ALL]. [number] goes up, so the same one can be sent again */
data class Reaction(val number: Int, val index: Int) {
    companion object {
        /** A choice instead of a text: nobody can write anything to a child, and nothing has to be read while watching */
        val ALL = listOf("😂", "😱", "😢", "❤️", "👏", "🤔")
    }
}

data class PersonState(
    val id: Int,
    val name: String,
    val doing: Doing,
    val lengthMs: Long = 0,
    /** The others wait for them */
    val isWaitedFor: Boolean = false,
    /** Nothing was heard for a moment */
    val isSilent: Boolean = false,
    val reaction: Reaction? = null,
) {
    val isHost: Boolean get() = id == HOST_ID

    companion object {
        const val HOST_ID = 0
    }
}

enum class NewsKind { Joined, Left, Removed, Paused, Played, Sought, Opened, WentOn }

data class News(val number: Long, val kind: NewsKind, val name: String, val positionMs: Long = 0)

enum class RoomEnd { Closed, Removed, Full }

/** Where the video of the room is: at [positionMs] when the clock of the room says [at], and going on from there if [isRunning] */
data class Timeline(val positionMs: Long = 0, val at: Long = 0, val isRunning: Boolean = false) {
    fun positionAt(roomTime: Long): Long = if (isRunning) positionMs + (roomTime - at).coerceAtLeast(0) else positionMs
}

/** What the host tells one person, also everything each time */
data class RoomState(
    /** By the clock of the room, which is the host's */
    val sentAt: Long,
    /** What this person sent last: its time there and when it arrived. Together they tell how the clocks differ. */
    val echoSentAt: Long = 0,
    val echoArrivedAt: Long = 0,
    val ownId: Int = -1,
    /** The last move of this person that counted */
    val acknowledged: Long = 0,
    val title: RoomTitle? = null,
    /** Goes up when another title was opened */
    val opened: Long = 0,
    /** What everybody wants. [timeline] does not run while someone is waited for. */
    val isPlaying: Boolean = false,
    val timeline: Timeline = Timeline(),
    /** Goes up with every jump to another place or title. Nobody goes on before all are there. */
    val jump: Long = 0,
    val people: List<PersonState> = emptyList(),
    val news: List<News> = emptyList(),
    val allFinished: Boolean = false,
    val end: RoomEnd? = null,
    /** The room has another code now, as someone was removed. Only those who are still in it are told. */
    val code: String? = null,
    /** When lines are spoken in the host's video, in tenths of a second, to compare two versions of a film with */
    val marks: List<Int>? = null,
    /** Who asks where the others watch the title from. Null when the host's version is before 4.16 and does not pass it on. */
    val asking: List<Int>? = null,
    /** What was told, only for those who asked */
    val sources: List<ToldSource> = emptyList(),
)

/**
 * Messages as bytes, written and read by hand: nothing but these fields can be in one, and every value that arrives is
 * checked or cut to what makes sense. Null for anything that is not exactly right.
 */
internal object RoomWire {
    private const val STATUS = 1
    private const val STATE = 2
    const val MAX_PEOPLE = 9
    private const val MAX_MOVES = 8
    private const val MAX_NEWS = 6
    const val MAX_MARKS = 1500

    private class Broken : IOException()

    private fun write(kind: Int, block: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also {
        DataOutputStream(it).run {
            writeByte(kind)
            block()
        }
    }.toByteArray()

    /** What follows after the known fields is from a newer version and is skipped */
    private fun <T> read(bytes: ByteArray, kind: Int, block: DataInputStream.() -> T): T? = try {
        DataInputStream(ByteArrayInputStream(bytes)).run { if (readUnsignedByte() == kind) block() else null }
    } catch (_: IOException) {
        null
    }

    private fun DataOutputStream.text(text: String) = text.toByteArray().let {
        writeShort(it.size)
        write(it)
    }

    private fun DataInputStream.text(max: Int): String {
        val size = readUnsignedShort()
        if (size > max * 4) throw Broken()
        return cleanText(String(ByteArray(size).also(::readFully), Charsets.UTF_8), max)
    }

    private fun <T> DataOutputStream.maybe(value: T?, write: (T) -> Unit) {
        writeBoolean(value != null)
        if (value != null) write(value)
    }

    private fun <T> DataInputStream.maybe(read: () -> T): T? = if (readBoolean()) read() else null
    private fun <T> DataOutputStream.list(values: List<T>, max: Int, write: (T) -> Unit) = values.takeLast(max).let { kept ->
        writeByte(kept.size)
        kept.forEach(write)
    }

    private fun <T> DataInputStream.list(max: Int, read: () -> T): List<T> {
        val size = readUnsignedByte()
        if (size > max) throw Broken()
        return List(size) { read() }
    }

    private inline fun <reified E : Enum<E>> DataInputStream.choice(): E = enumValues<E>().getOrNull(readUnsignedByte()) ?: throw Broken()
    private fun DataInputStream.position() = readLong().coerceIn(0, MAX_POSITION)
    private fun DataInputStream.count() = readLong().also { if (it < 0) throw Broken() }
    /** Of some clock. Far from the ends, so that nothing overflows when two are compared. */
    private fun DataInputStream.time() = readLong().also { if (it !in -MAX_TIME..MAX_TIME) throw Broken() }

    private fun DataOutputStream.title(title: RoomTitle) = title.cleaned().run {
        text(name)
        maybe(year, ::writeInt)
        maybe(movie, ::writeBoolean)
        maybe(tmdbId, ::writeInt)
        maybe(imdbId) { text(it) }
        maybe(season, ::writeInt)
        maybe(episode, ::writeInt)
    }

    private fun DataInputStream.title() = RoomTitle(
        text(MAX_NAME), maybe(::readInt), maybe(::readBoolean), maybe(::readInt), maybe { text(12) }, maybe(::readInt), maybe(::readInt),
    ).cleaned()

    private fun DataOutputStream.source(source: TitleSource) {
        text(source.name)
        text(source.repository)
    }

    /** Null for an address nobody should be sent to, whatever the app of the other person thinks of it */
    private fun DataInputStream.source(): TitleSource? {
        val name = text(TitleSource.MAX_NAME)
        // With room for one more, as one that is too long would be cut to another address
        return TitleSource.of(name, text(TitleSource.MAX_ADDRESS + 1))
    }

    private fun DataOutputStream.reaction(reaction: Reaction) {
        writeInt(reaction.number)
        writeByte(reaction.index)
    }

    /** One that only a newer version has is left out */
    private fun DataInputStream.reaction(): Reaction? = Reaction(readInt(), readUnsignedByte()).takeIf { it.index in Reaction.ALL.indices }

    fun write(status: MemberStatus): ByteArray = write(STATUS) {
        text(cleanNickname(status.name))
        writeLong(status.sentAt)
        writeByte(status.doing.ordinal)
        writeLong(status.positionMs)
        writeLong(status.lengthMs)
        writeLong(status.jump)
        writeLong(status.delayMs)
        list(status.moves, MAX_MOVES) { move ->
            writeLong(move.number)
            writeByte(move.kind.ordinal)
            writeLong(move.positionMs)
            maybe(move.title) { title(it) }
        }
        maybe(status.reaction) { reaction(it) }
        writeBoolean(status.wantsMarks)
        writeBoolean(status.isLeaving)
        // From here on since 4.16, versions before do not read this far
        maybe(status.word) { word ->
            writeLong(word.opened)
            writeBoolean(word.asks)
            maybe(word.source) { source(it) }
        }
    }

    fun readStatus(bytes: ByteArray): MemberStatus? = read(bytes, STATUS) {
        MemberStatus(
            text(MAX_NICKNAME), time(), choice(), position(), position(), count(), position(),
            list(MAX_MOVES) { Move(count(), choice(), position(), maybe { title() }) }, maybe { reaction() }, readBoolean(), readBoolean(),
            if (available() > 0) maybe { SourceWord(count(), readBoolean(), maybe { source() }) } else null,
        )
    }

    fun write(state: RoomState): ByteArray = write(STATE) {
        writeLong(state.sentAt)
        writeLong(state.echoSentAt)
        writeLong(state.echoArrivedAt)
        writeInt(state.ownId)
        writeLong(state.acknowledged)
        maybe(state.title) { title(it) }
        writeLong(state.opened)
        writeBoolean(state.isPlaying)
        writeLong(state.timeline.positionMs)
        writeLong(state.timeline.at)
        writeBoolean(state.timeline.isRunning)
        writeLong(state.jump)
        list(state.people, MAX_PEOPLE) { person ->
            writeByte(person.id)
            text(person.name)
            writeByte(person.doing.ordinal)
            writeLong(person.lengthMs)
            writeBoolean(person.isWaitedFor)
            writeBoolean(person.isSilent)
            maybe(person.reaction) { reaction(it) }
        }
        list(state.news, MAX_NEWS) { news ->
            writeLong(news.number)
            writeByte(news.kind.ordinal)
            text(news.name)
            writeLong(news.positionMs)
        }
        writeBoolean(state.allFinished)
        maybe(state.end) { writeByte(it.ordinal) }
        maybe(state.code) { text(it) }
        maybe(state.marks) { marks ->
            // Only how much later each one is, in one byte for all but the long breaks
            val kept = marks.take(MAX_MARKS)
            writeShort(kept.size)
            var last = 0
            kept.forEach { mark ->
                var gap = mark - last
                last = mark
                while (gap >= 255) {
                    writeByte(255)
                    gap -= 255
                }
                writeByte(gap)
            }
        }
        // From here on since 4.16, versions before do not read this far
        maybe(state.asking) { asking -> list(asking, MAX_PEOPLE) { writeByte(it) } }
        list(state.sources, MAX_PEOPLE) {
            writeByte(it.id)
            source(it.source)
        }
    }

    fun readState(bytes: ByteArray): RoomState? = read(bytes, STATE) {
        RoomState(
            time(), time(), time(), readInt(), count(), maybe { title() }, count(), readBoolean(), Timeline(position(), time(), readBoolean()), count(),
            list(MAX_PEOPLE) { PersonState(readUnsignedByte(), text(MAX_NICKNAME + 4), choice(), position(), readBoolean(), readBoolean(), maybe { reaction() }) },
            list(MAX_NEWS) { News(count(), choice(), text(MAX_NICKNAME + 4), position()) },
            readBoolean(), maybe { choice<RoomEnd>() }, maybe { text(20) }?.let(RoomCode::typed),
            maybe {
                val size = readUnsignedShort()
                if (size > MAX_MARKS) throw Broken()
                var last = 0
                List(size) {
                    do {
                        val gap = readUnsignedByte()
                        last += gap
                    } while (gap == 255)
                    if (last > MAX_POSITION / 100) throw Broken()
                    last
                }
            },
            if (available() > 0) maybe { list(MAX_PEOPLE) { readUnsignedByte() } } else null,
            if (available() > 0) list(MAX_PEOPLE) { readUnsignedByte() to source() }.mapNotNull { (id, source) -> source?.let { ToldSource(id, it) } } else emptyList(),
        )
    }

    private const val MAX_TIME = 1L shl 52
}
