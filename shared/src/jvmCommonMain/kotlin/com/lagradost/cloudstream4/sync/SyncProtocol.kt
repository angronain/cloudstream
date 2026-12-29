package com.lagradost.cloudstream4.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.InputStream
import java.io.OutputStream

/** The first message of a connection, the only one in the clear besides the pairing and the keys */
@Serializable
internal data class Knock(
    val version: Int = SyncProtocol.VERSION,
    /** The oldest version this side still speaks */
    val oldest: Int = SyncProtocol.OLDEST,
    /** Of the pairing to sync with, null to pair */
    val id: String? = null,
    val nonce: String? = null,
    val key: String? = null,
    val pairing: PairingRound1? = null,
)

@Serializable
internal data class PairingAnswer(val version: Int = SyncProtocol.VERSION, val oldest: Int = SyncProtocol.OLDEST, val refused: String? = null, val round1: PairingRound1? = null, val round2: PairingRound2? = null)

@Serializable
internal data class PairingReply(val version: Int = SyncProtocol.VERSION, val round2: PairingRound2, val confirmation: String)

@Serializable
internal data class PairingResult(val version: Int = SyncProtocol.VERSION, val refused: String? = null, val confirmation: String? = null)

/** What the phone asks for, over the encrypted connection */
@Serializable
internal data class Hello(
    val version: Int = SyncProtocol.VERSION,
    val name: String,
    /** The account on the phone, so the desktop app can show whose library it is */
    val account: String,
    /** The clock of the phone, so its times can be told in the desktop's */
    val time: Long = 0,
    /** Removals from before this stay where they are, null if this pairing never finished a sync */
    val since: Long? = null,
    /** Forget this pairing instead of syncing */
    val forget: Boolean = false,
    /** Knows what to do with a [StorageGrant], the password in it is not sent to an app that does not */
    val storage: Boolean = false,
    /** Knows what a [SyncProfile] is */
    val profiles: Boolean = false,
    /** A PIN that was typed here and is only to be looked at, instead of syncing. The answer is a [PinAnswer]. */
    val pin: String? = null,
    /** The [SuggestedRows.mark] of the rows it has, empty for none. Null if it does not show any. */
    val rows: String? = null,
    /** Steer the computer instead of syncing, see [RemoteServer]. Only asked of an app that said [Welcome.remote]. */
    val remote: Boolean = false,
)

@Serializable
internal data class Welcome(
    val version: Int = SyncProtocol.VERSION,
    val name: String,
    val profile: String,
    val time: Long,
    val since: Long,
    val storage: StorageGrant? = null,
    /** There is none (anymore). Without either the phone keeps what it has. */
    val noStorage: Boolean = false,
    /** The profile it is paired with */
    val person: SyncProfile? = null,
    /** Further ones this device may have */
    val others: List<OfferedProfile> = emptyList(),
    /** After the last [Done] comes a [Suggested] */
    val rows: Boolean = false,
    /** The computer can be steered from this phone */
    val remote: Boolean = false,
)

@Serializable
internal data class Index(val version: Int = SyncProtocol.VERSION, val entries: List<SyncEntry>)

/** What the phone lacks, and the keys of what the desktop app lacks. [more] if it did not all fit. */
@Serializable
internal data class Difference(val version: Int = SyncProtocol.VERSION, val records: List<SyncRecord>, val wanted: List<String>, val more: Boolean)

@Serializable
internal data class Records(val version: Int = SyncProtocol.VERSION, val records: List<SyncRecord>, val more: Boolean)

@Serializable
internal data class Done(val version: Int = SyncProtocol.VERSION, val taken: Int)

object SyncProtocol {
    /** Goes up with every change. Fields can be added without leaving older apps out, [OLDEST] only goes up when that is not possible. */
    const val VERSION = 1
    const val OLDEST = 1

    /** The desktop app listens here unless something else does, so an address typed by hand rarely needs a port */
    const val PORT = 47218

    /** How the desktop app is found on the network */
    const val SERVICE = "_cloudstream._tcp"

    internal const val MAX_OPENING = 16_000
    internal const val MAX_NAME = 60
    private const val MAX_ENTRIES = 40_000
    /** Records in one message, so nothing gets near the size limit */
    internal const val MAX_RECORDS = 1_000
    private const val MAX_RECORDS_SIZE = 1_500_000
    /** Enough for the largest library, and an end if the two sides never agree */
    internal const val MAX_ROUNDS = 40

    private fun SyncRecord.size() = 200 + key.length + (title?.let { it.url.length + it.name.length + (it.poster?.length ?: 0) } ?: 0) +
        (place?.data?.length ?: 0) + (position?.data?.length ?: 0) + (position?.url?.length ?: 0)

    /** The first of [this] that fit in a message */
    internal fun List<SyncRecord>.batch(): List<SyncRecord> {
        var size = 0
        return take(MAX_RECORDS).takeWhile { record ->
            size += record.size()
            size <= MAX_RECORDS_SIZE
        }
    }

    internal fun <T> List<T>.limited(max: Int = MAX_ENTRIES): List<T> = if (size <= max) this else throw SyncException(SyncFailure.Broken)

    /** Only what is right in every way. A newer app can also have kinds of records that are not known here. */
    internal fun List<SyncRecord>.checked(): List<SyncRecord> = limited(MAX_RECORDS).filter(SyncRecord::isValid)

    internal fun String.asName() = filterNot { it.isISOControl() }.trim().take(MAX_NAME)
}

/** The library of one profile on the desktop app */
interface DesktopSyncLibrary {
    /** Everything that can be sent, by the hash of its key. Without episode data, which the phone does not need. */
    fun records(): Map<String, SyncRecord>

    fun take(records: List<SyncRecord>)
}

/** What the desktop app remembers of pairings */
interface DesktopPairings {
    val deviceName: String
    fun code(): PairingCode?
    fun secret(id: String): ByteArray?

    /** The code was right. The device is only kept once it proved to have the key and said its name. */
    fun paired(key: PairingKey, name: String, account: String)

    /** When it was paired, null until a sync was finished */
    fun since(id: String): Long?
    fun profileName(id: String): String
    fun library(id: String): DesktopSyncLibrary
    fun synced(id: String, name: String, account: String)
    fun forget(id: String)

    /** What the device syncs with away from home, null if that is off. Fails if it cannot be told right now. */
    fun storage(id: String): StorageGrant? = null

    /** The profile it is paired with, and the further ones the user allowed it */
    fun person(id: String): SyncProfile? = null
    fun others(id: String): List<OfferedProfile> = emptyList()

    /** Whether there are suggestions to send at all, and what they are now. Null if there are none yet. */
    val hasSuggestions: Boolean get() = false
    fun suggestions(id: String): SuggestedRows? = null

    /** Whether [pin] is of someone who may open the profile it is paired with, null if this cannot be told */
    fun checkPin(id: String, pin: String): PinAnswer? = null

    /** What this phone can steer here, null if that is off */
    fun remote(id: String): DesktopRemote? = null
}

/** The desktop's side of one connection */
class DesktopSession(private val pairings: DesktopPairings, private val now: () -> Long = System::currentTimeMillis) {
    /**
     * Ends normally or with a [SyncException]. [authenticated] is called once the other side is known, and [lasting] with
     * its pairing before a connection stays open for as long as the phone wants, which it can refuse.
     */
    fun serve(input: InputStream, output: OutputStream, lasting: (String) -> Boolean = { true }, authenticated: () -> Unit = {}) {
        val frames = FrameStream(input, output)
        var bytes = frames.read(SyncProtocol.MAX_OPENING)
        var knock = readKnock(frames, bytes) ?: return
        var fresh: PairingKey? = null
        if (knock.pairing != null) {
            fresh = pair(frames, knock.pairing) ?: return
            bytes = frames.read(SyncProtocol.MAX_OPENING)
            knock = readKnock(frames, bytes) ?: return
        }
        val id = knock.id
        val secret = when {
            id == null || knock.key == null || knock.nonce == null -> throw SyncException(SyncFailure.Broken)
            fresh != null -> fresh.secret.takeIf { id == fresh.id }
            else -> pairings.secret(id)
        } ?: return frames.write(encode(PairingAnswer(refused = NOT_PAIRED)))

        val channel = SecureChannel.answer(frames, bytes, knock.key, secret)
        authenticated()
        val hello = decode<Hello>(channel.receive(SyncProtocol.MAX_OPENING))
        val name = with(SyncProtocol) { hello.name.asName() }
        val account = with(SyncProtocol) { hello.account.asName() }
        if (hello.forget) {
            pairings.forget(id)
            return channel.send(encode(Done(taken = 0)))
        }
        if (hello.pin != null) {
            val answer = if (fresh == null) pairings.checkPin(id, hello.pin.take(MAX_PIN)) else null
            return channel.send(encode(answer ?: PinAnswer(checked = false)))
        }
        if (hello.remote) {
            val remote = if (fresh == null) pairings.remote(id)?.takeIf { it.isOpen } else null
            val refusal = if (remote == null) RemoteRefusal.Off else if (!lasting(id)) RemoteRefusal.Busy else null
            if (remote == null || refusal != null) return channel.send(encode(RemoteMessage(remote = true, refused = refusal?.name)))
            return RemoteServer(channel, remote).serve(cut = input::close)
        }
        if (fresh != null) pairings.paired(fresh, name, account)
        val time = now()
        // The later of the two, the phone's library can have been put back from a backup since
        val since = pairings.since(id)?.let { paired -> hello.since?.let { maxOf(paired, it + time - hello.time) } } ?: time
        val storage = if (hello.storage) runCatching { pairings.storage(id) } else Result.success(null)
        val suggests = hello.rows != null && pairings.hasSuggestions
        channel.send(
            encode(
                Welcome(
                    name = with(SyncProtocol) { pairings.deviceName.asName() }, profile = with(SyncProtocol) { pairings.profileName(id).asName() }, time = time, since = since,
                    storage = storage.getOrNull(), noStorage = storage.isSuccess && storage.getOrNull() == null,
                    person = if (hello.profiles) pairings.person(id)?.checked() else null,
                    others = if (hello.profiles) pairings.others(id).take(SyncProfile.MAX_PROFILES).map { it.copy(profile = it.profile.checked().copy(guardians = emptyList())) } else emptyList(),
                    rows = suggests, remote = pairings.remote(id) != null,
                )
            )
        )
        sync(channel, pairings.library(id), since)
        pairings.synced(id, name, account)
        // Last, so that what the device just watched is not among them, and that nothing is lost if they do not arrive
        if (suggests) channel.send(encode(Suggested(rows = runCatching { pairings.suggestions(id) }.getOrNull()?.takeIf { it.mark != hello.rows })))
    }

    private fun readKnock(frames: FrameStream, bytes: ByteArray): Knock? {
        // Another version may say the rest in another way, so the version is looked at on its own first
        val (version, oldest) = versions(bytes)
        if (version < SyncProtocol.OLDEST || oldest > SyncProtocol.VERSION) {
            frames.write(encode(PairingAnswer(refused = VERSION)))
            return null
        }
        return decode(bytes)
    }

    private fun pair(frames: FrameStream, round1: PairingRound1): PairingKey? {
        val code = pairings.code()?.takeIf { it.startTry() }
        if (code == null) {
            frames.write(encode(PairingAnswer(refused = NOT_PAIRING)))
            return null
        }
        val exchange = PairingExchange(phone = false, code.code)
        val own = exchange.round1()
        exchange.round1Received(round1)
        frames.write(encode(PairingAnswer(round1 = own, round2 = exchange.round2())))
        val reply = decode<PairingReply>(frames.read(SyncProtocol.MAX_OPENING))
        exchange.round2Received(reply.round2)
        // The phone shows it knows the code first, someone guessing gets nothing back to check the guess with
        if (!exchange.confirmed(reply.confirmation)) {
            frames.write(encode(PairingResult(refused = WRONG_CODE)))
            return null
        }
        code.close()
        frames.write(encode(PairingResult(confirmation = exchange.confirmation)))
        return exchange.key()
    }

    private fun sync(channel: SecureChannel, library: DesktopSyncLibrary, since: Long) = with(SyncProtocol) {
        // Something this side could not use is not asked for again until the next sync, or it would keep the rest waiting
        val asked = HashSet<String>()
        repeat(MAX_ROUNDS) {
            val now = now()
            val theirs = decode<Index>(channel.receive()).entries.limited()
                // A clock that was once wrong must not win forever
                .map { it.copy(time = it.time.coerceIn(0, now)) }.associateBy { it.key }
            val records = library.records()
            val toSend = ArrayList<SyncRecord>()
            val wanted = ArrayList<SyncEntry>()
            for (key in records.keys + theirs.keys) {
                val mine = records[key]?.entry()?.let { it.copy(time = it.time.coerceIn(0, now)) }
                val their = theirs[key]
                when (SyncMerge.winner(mine, their, since)) {
                    SyncMerge.Winner.Mine -> toSend += records.getValue(key).copy(time = maxOf(mine!!.time, (their?.time ?: -1) + 1))
                    SyncMerge.Winner.Theirs -> if (key !in asked) wanted += their!!
                    SyncMerge.Winner.Same -> {}
                }
            }
            val newest = toSend.sortedByDescending { it.time }
            val sending = newest.batch()
            val asking = wanted.sortedByDescending { it.time }
            val more = sending.size < newest.size || asking.size > ASK
            val keys = asking.take(ASK).map { it.key }
            channel.send(encode(Difference(records = sending, wanted = keys, more = more)))
            val reply = decode<Records>(channel.receive())
            // What did not fit in the answer is asked for again
            reply.records.mapTo(asked) { it.entry().key }
            val received = reply.records.checked()
            val askedNow = keys.toSet()
            library.take(received.mapNotNull { record ->
                val entry = record.entry()
                // Only what was asked for
                if (entry.key !in askedNow || (record.removed && record.time <= since)) return@mapNotNull null
                record.copy(time = maxOf(record.time.coerceIn(0, now), (records[entry.key]?.time ?: -1) + 1))
            })
            channel.send(encode(Done(taken = received.size)))
            if (!more && !reply.more) return
        }
    }

    internal companion object {
        const val VERSION = "version"
        const val NOT_PAIRED = "not paired"
        const val NOT_PAIRING = "not pairing"
        const val WRONG_CODE = "wrong code"
        /** Records asked for at once. Large ones are sent in part and asked for again. */
        const val ASK = 500
        private const val MAX_PIN = 20

        fun versions(bytes: ByteArray): Pair<Int, Int> {
            val message = decode<JsonObject>(bytes)
            fun number(name: String) = (message[name] as? JsonPrimitive)?.intOrNull
            val version = number("version") ?: throw SyncException(SyncFailure.Broken)
            return version to (number("oldest") ?: version)
        }
    }
}

/** The phone's library while it syncs, in the phone's own time */
interface PhoneSyncLibrary {
    /** By the hash of their key */
    fun records(): Map<String, SyncRecord>
    fun take(records: List<SyncRecord>)
}

/** What the desktop app said about itself, and what to sync with away from home. With [noStorage] an earlier one no longer counts. */
data class DesktopInfo(
    val name: String,
    val profile: String,
    val storage: StorageGrant? = null,
    val noStorage: Boolean = false,
    /** Null from an app that does not say it yet */
    val person: SyncProfile? = null,
    val others: List<OfferedProfile> = emptyList(),
    /** Null if there are no others than the phone has */
    val rows: SuggestedRows? = null,
    /** It can be steered from here */
    val remote: Boolean = false,
)

/** The phone's side of one connection */
class PhoneSession(input: InputStream, output: OutputStream, private val now: () -> Long = System::currentTimeMillis) {
    private val frames = FrameStream(input, output)

    /** Asks to pair with the code that the desktop app shows. The connection goes on with [sync]. */
    fun pair(code: String): PairingKey {
        val exchange = PairingExchange(phone = true, code.filter { it.isDigit() })
        frames.write(encode(Knock(pairing = exchange.round1())))
        val answer = decode<PairingAnswer>(frames.read(SyncProtocol.MAX_OPENING))
        refusal(answer.refused, answer.version)
        exchange.round1Received(answer.round1 ?: throw SyncException(SyncFailure.Broken))
        val round2 = exchange.round2()
        exchange.round2Received(answer.round2 ?: throw SyncException(SyncFailure.Broken))
        frames.write(encode(PairingReply(round2 = round2, confirmation = exchange.confirmation)))
        val result = decode<PairingResult>(frames.read(SyncProtocol.MAX_OPENING))
        refusal(result.refused, result.version)
        // Only the real desktop app knows the code too
        if (result.confirmation?.let(exchange::confirmed) != true) throw SyncException(SyncFailure.WrongCode)
        return exchange.key()
    }

    private fun refusal(refused: String?, desktopVersion: Int) {
        throw SyncException(
            when (refused) {
                null -> return
                DesktopSession.VERSION -> if (desktopVersion >= SyncProtocol.VERSION) SyncFailure.OldPhone else SyncFailure.OldDesktop
                DesktopSession.NOT_PAIRED -> SyncFailure.NotPaired
                DesktopSession.NOT_PAIRING -> SyncFailure.NotPairing
                DesktopSession.WRONG_CODE -> SyncFailure.WrongCode
                else -> SyncFailure.Broken
            }
        )
    }

    private fun connect(key: PairingKey): SecureChannel {
        val offer = SecureChannel.Companion.Offer()
        val knock = encode(Knock(id = key.id, nonce = offer.nonce, key = offer.key))
        frames.write(knock)
        val reply = frames.read(SyncProtocol.MAX_OPENING)
        // Refusals come before any key, so anybody in the network could send one. They are shown to the user, and at most
        // make the app stop asking for PINs that nobody could look at anymore. Nothing is ever removed because of one.
        runCatching { decode<PairingAnswer>(reply) }.getOrNull()?.let { refusal(it.refused, it.version) }
        return offer.finish(frames, knock, key.secret, reply)
    }

    /** Tells the desktop app that this device no longer syncs with it */
    fun forget(key: PairingKey, name: String) {
        val channel = connect(key)
        channel.send(encode(Hello(name = name, account = name, forget = true)))
        decode<Done>(channel.receive())
    }

    /** Has the desktop app look at a PIN that was typed here. Fails if it cannot tell. */
    fun checkPin(key: PairingKey, name: String, pin: String): PinAnswer {
        val channel = connect(key)
        channel.send(encode(Hello(name = name, account = name, pin = pin)))
        return decode<PinAnswer>(channel.receive(SyncProtocol.MAX_OPENING)).takeIf { it.checked } ?: throw SyncException(SyncFailure.OldDesktop)
    }

    /** Opens the connection to steer the computer with, which stays open. Fails with [RemoteRefused] if that is off there. */
    fun remote(key: PairingKey, name: String): Pair<PhoneRemote, RemoteState> {
        val channel = connect(key)
        channel.send(encode(Hello(name = name, account = name, remote = true)))
        val remote = PhoneRemote(channel)
        // An older app would begin to sync, which is not what was asked for
        val state = try {
            remote.receive().state
        } catch (e: SyncException) {
            throw if (e.cause is IllegalArgumentException) SyncException(SyncFailure.OldDesktop, e) else e
        }
        return remote to (state ?: throw SyncException(SyncFailure.Broken))
    }

    /**
     * Syncs [library] both ways. [since] is when it was paired or put back from a backup, null if this was never finished. Nothing received is used before the desktop app confirmed its side of a round, so a
     * connection that is cut leaves both libraries whole, and the next sync does the rest. [rows] is the [SuggestedRows.mark]
     * of what the phone has of those, empty for nothing yet and null if it does not want any.
     */
    fun sync(key: PairingKey, name: String, account: String, since: Long?, library: PhoneSyncLibrary, rows: String? = null, connected: (DesktopInfo) -> Unit = {}): DesktopInfo =
        with(SyncProtocol) {
            val channel = connect(key)
            val asked = now()
            channel.send(encode(Hello(name = name.asName(), account = account.asName(), time = asked, since = since, storage = true, profiles = true, rows = rows)))
            val welcome = decode<Welcome>(channel.receive(MAX_OPENING))
            val info = DesktopInfo(welcome.name.asName(), welcome.profile.asName(), welcome.storage, welcome.noStorage, welcome.person?.checked(), welcome.others.take(SyncProfile.MAX_PROFILES).map { it.copy(profile = it.profile.checked()) }, remote = welcome.remote)
            connected(info)
            // Times are sent in the desktop's time, whatever the clock of this device says
            val offset = welcome.time - (asked + now()) / 2
            repeat(MAX_ROUNDS) {
                // A time ahead of this device's own clock is from before the clock was set right
                val now = now()
                val mine = library.records().mapValues { (_, record) -> record.copy(time = record.time.coerceAtMost(now)) }
                val index = mine.values.sortedByDescending { it.time }.map { it.entry() }
                    .map { it.copy(time = (it.time + offset).coerceAtLeast(0)) }.limited()
                channel.send(encode(Index(entries = index)))
                val difference = decode<Difference>(channel.receive())
                val received = difference.records.checked().filter { !it.removed || it.time > welcome.since }
                val wanted = difference.wanted.limited(MAX_RECORDS).mapNotNull(mine::get)
                val sending = wanted.map { it.copy(time = (it.time + offset).coerceAtLeast(0)) }.batch()
                val more = sending.size < wanted.size
                channel.send(encode(Records(records = sending, more = more)))
                decode<Done>(channel.receive(MAX_OPENING))
                library.take(received.map { it.copy(time = (it.time - offset).coerceAtLeast(1)) })
                if (!difference.more && !more) return info.copy(rows = rows(channel, welcome, offset))
            }
            info.copy(rows = rows(channel, welcome, offset))
        }

    /** The library is synced by now, so without them nothing is wrong */
    private fun rows(channel: SecureChannel, welcome: Welcome, offset: Long): SuggestedRows? =
        if (welcome.rows) runCatching { decode<Suggested>(channel.receive()).rows?.checked()?.let { it.copy(time = (it.time - offset).coerceAtLeast(0)) } }.getOrNull() else null
}
