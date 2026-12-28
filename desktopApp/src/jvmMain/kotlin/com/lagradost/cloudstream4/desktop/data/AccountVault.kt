package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.lagradost.cloudstream3.mapper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** [store] with the names of its secrets starting with [prefix], so each profile has its own */
internal class PrefixedSecretStore(private val store: SecretStore, private val prefix: String) : SecretStore {
    override val name get() = store.name
    override fun get(key: String) = store.get(prefix + key)
    override fun set(key: String, value: String) = store.set(prefix + key, value)
    override fun remove(key: String) = store.remove(prefix + key)
}

/**
 * The signed in accounts. Their names stay in [store], their passwords and tokens go to the system's secret store,
 * which can be slow, so a thread of its own does that work and everything else sees a copy in memory.
 *
 * Accounts are named by where they are in [store]: "trakt", "anilist", or "subtitleAccounts/OpenSubtitles".
 *
 * @param migrate moves what earlier versions saved as plain text. It is removed from [store] only after it was read back
 * @param onLost an account whose secrets could not be read is hidden, as signed out, but kept for the next launch
 */
class AccountVault(
    private val store: JsonFileStore,
    secretStore: () -> SecretStore,
    private val migrate: Boolean,
    private val onLost: () -> Unit = {},
) {
    private val secrets by lazy(secretStore)
    private val memory = LinkedHashMap<String, ObjectNode>()
    private val loaded = CompletableDeferred<Unit>()
    // One thread, so changes are saved in the order they were made
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Accounts").apply { isDaemon = true } }

    init {
        SINGLE.forEach { id -> (store.node(id) as? ObjectNode)?.let { memory[id] = it.deepCopy() } }
        (store.node(SUBTITLES) as? ObjectNode)?.fields()?.forEach { (site, account) ->
            if (account is ObjectNode) memory["$SUBTITLES/$site"] = account.deepCopy()
        }
        // Without accounts the system's store is never opened
        if (memory.isEmpty()) loaded.complete(Unit) else {
            val initial = LinkedHashMap(memory)
            worker.execute {
                try {
                    initial.forEach(::load)
                } finally {
                    loaded.complete(Unit)
                }
            }
        }
    }

    operator fun get(id: String): JsonNode? = synchronized(memory) { memory[id] }

    /** The accounts under [group], by the rest of their name */
    fun all(group: String): Map<String, JsonNode> = synchronized(memory) {
        memory.filterKeys { it.startsWith("$group/") }.mapKeys { it.key.removePrefix("$group/") }
    }

    /** Signs in, or out when [account] is null. Saved in the background */
    fun set(id: String, account: ObjectNode?) {
        synchronized(memory) { if (account == null) memory.remove(id) else memory[id] = account }
        worker.execute { save(id, account) }
    }

    /** Never waits long, a search without the accounts is better than none */
    suspend fun awaitLoaded() {
        withTimeoutOrNull(10_000) { loaded.await() }
    }

    /** Waits for the changes made so far to be saved, for a moment */
    fun flush() {
        runCatching { worker.submit {}.get(3, TimeUnit.SECONDS) }
    }

    private fun secretsOf(account: ObjectNode): ObjectNode = mapper.createObjectNode().also { secret ->
        SECRET_FIELDS.forEach { field -> account.get(field)?.takeUnless { it.isNull || it.asText().isEmpty() }?.let { secret.set<JsonNode>(field, it) } }
    }

    private fun withoutSecrets(account: ObjectNode): ObjectNode = account.deepCopy().apply { remove(SECRET_FIELDS) }

    private fun load(id: String, account: ObjectNode) {
        val plain = secretsOf(account)
        if (!plain.isEmpty) {
            // They work as they are, moving them can wait for the next launch if it fails
            if (migrate) save(id, account)
            return
        }
        val secret = try {
            secrets.get(id)?.let { mapper.readTree(it) as? ObjectNode }
        } catch (t: Throwable) {
            AppLog.log("Accounts: could not read $id from ${storeName()}, ${reason(t)}")
            null
        }
        synchronized(memory) {
            // The user may have signed in or out meanwhile
            if (memory[id] !== account) return
            if (secret != null) memory[id] = account.deepCopy().apply { setAll<JsonNode>(secret) } else memory.remove(id)
        }
        if (secret == null) {
            AppLog.log("Accounts: $id has to be signed in again")
            onLost()
        }
    }

    private fun save(id: String, account: ObjectNode?) {
        if (account == null) {
            write(id, null)
            try {
                secrets.remove(id)
            } catch (t: Throwable) {
                AppLog.log("Accounts: could not remove $id from ${storeName()}, ${reason(t)}")
            }
            return
        }
        try {
            // Throws unless it can be read back
            secrets.set(id, mapper.writeValueAsString(secretsOf(account)))
            write(id, withoutSecrets(account))
        } catch (t: Throwable) {
            AppLog.log("Accounts: could not move $id to ${storeName()}, it stays in the app's file. ${reason(t)}")
            write(id, account)
        }
    }

    /** Only called from [worker] */
    private fun write(id: String, account: ObjectNode?) {
        if ('/' !in id) return store.set(id, account)
        val group = id.substringBefore('/')
        val accounts = (store.node(group) as? ObjectNode)?.deepCopy() ?: mapper.createObjectNode()
        if (account == null) accounts.remove(id.substringAfter('/')) else accounts.set<JsonNode>(id.substringAfter('/'), account)
        store.set(group, accounts)
    }

    private fun storeName() = runCatching { secrets.name }.getOrDefault("the secret store")

    /** Parsing errors can quote what they read, only their type is safe to log */
    private fun reason(t: Throwable) = if (t is com.fasterxml.jackson.core.JacksonException) t.javaClass.simpleName else "${t.javaClass.simpleName}: ${t.message}"

    private companion object {
        val SINGLE = listOf("trakt", "anilist")
        const val SUBTITLES = "subtitleAccounts"
        val SECRET_FIELDS = listOf("password", "token", "accessToken", "refreshToken")
    }
}
