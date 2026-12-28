package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mapper
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.WinCrypt
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64

/**
 * Keeps passwords and tokens out of the app's own files. Everything can be slow or fail (locked, denied, missing),
 * so it is only used in the background, and failures are exceptions whose messages never hold the secret.
 */
interface SecretStore {
    val name: String
    fun get(key: String): String?
    fun set(key: String, value: String)
    fun remove(key: String)
}

object SecretStores {
    /**
     * Only the installed app uses the system's store. macOS ties a secret to the program that saved it, one saved by
     * the Java of a development build or a test could not be read by the app.
     */
    val isInstalledApp: Boolean get() = !System.getProperty("jpackage.app-path").isNullOrBlank()

    /** [file] is only for this store, two that write the same one would lose each other's changes */
    fun forApp(file: String = "secrets"): SecretStore {
        val system = if (!isInstalledApp) null else try {
            when (AppDirs.os) {
                OperatingSystem.MacOS -> MacKeychain("CloudStream")
                OperatingSystem.Windows -> SecretFile(File(AppDirs.dataDir, "$file-windows.json"), WindowsProtection)
                OperatingSystem.Linux -> LinuxSecretService("CloudStream")
            }
        } catch (t: Throwable) {
            AppLog.log("Accounts: the system has no usable secret store, ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        return FallbackSecretStore(system, SecretFile(File(AppDirs.dataDir, "$file.json")))
    }
}

/**
 * The [system]'s store, or [file] when that is missing or refuses. What is in the file is the latest:
 * it is only written when the system's store could not be, and emptied once that works.
 */
class FallbackSecretStore(private val system: SecretStore?, private val file: SecretStore) : SecretStore {
    override val name get() = system?.name ?: file.name

    override fun get(key: String): String? {
        val kept = file.get(key) ?: return system?.get(key)
        if (system != null) runCatching { if (saveToSystem(key, kept)) file.remove(key) }
        return kept
    }

    override fun set(key: String, value: String) {
        if (saveToSystem(key, value)) {
            if (runCatching { file.remove(key) }.isSuccess) return
        }
        file.set(key, value)
        check(file.get(key) == value) { "${file.name} did not keep the secret" }
    }

    /** Read back before it counts as saved */
    private fun saveToSystem(key: String, value: String): Boolean {
        system ?: return false
        return try {
            system.set(key, value)
            check(system.get(key) == value) { "it gave back something else" }
            true
        } catch (t: Throwable) {
            AppLog.log("Accounts: ${system.name} refused, using a file only this user can read. ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    override fun remove(key: String) {
        val results = listOfNotNull(runCatching { file.remove(key) }, system?.let { runCatching { it.remove(key) } })
        results.forEach { it.getOrThrow() }
    }
}

/** Secrets in a file only the user can read, encrypted with [protection] where the system offers that */
class SecretFile(private val file: File, private val protection: Protection? = null) : SecretStore {
    interface Protection {
        val name: String
        fun protect(bytes: ByteArray): ByteArray
        fun unprotect(bytes: ByteArray): ByteArray
    }

    override val name get() = protection?.name ?: "a file only this user can read"

    private fun read(): Map<String, String> = if (file.isFile) mapper.readValue(file) else emptyMap()

    @Synchronized
    override fun get(key: String): String? {
        val bytes = Base64.getDecoder().decode(read()[key] ?: return null)
        return String(protection?.unprotect(bytes) ?: bytes, Charsets.UTF_8)
    }

    @Synchronized
    override fun set(key: String, value: String) {
        val bytes = value.toByteArray()
        write(read() + (key to Base64.getEncoder().encodeToString(protection?.protect(bytes) ?: bytes)))
    }

    @Synchronized
    override fun remove(key: String) {
        val secrets = read()
        if (key !in secrets) return
        if (secrets.size == 1) Files.delete(file.toPath()) else write(secrets - key)
    }

    private fun write(secrets: Map<String, String>) {
        file.absoluteFile.parentFile.mkdirs()
        val temp = File(file.path + ".tmp").toPath()
        Files.deleteIfExists(temp)
        // Private from the moment it exists. On Windows the user's own folders already are
        if ("posix" in temp.fileSystem.supportedFileAttributeViews()) {
            Files.createFile(temp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        }
        Files.write(temp, mapper.writeValueAsBytes(secrets))
        Files.move(temp, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}

/** Windows encrypts for the signed in user (DPAPI), other users and other computers cannot decrypt it */
object WindowsProtection : SecretFile.Protection {
    override val name = "Windows data protection"
    override fun protect(bytes: ByteArray): ByteArray = Crypt32Util.cryptProtectData(bytes, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN)
    override fun unprotect(bytes: ByteArray): ByteArray = Crypt32Util.cryptUnprotectData(bytes, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN)
}

/**
 * Passwords of [service] in the user's default keychain, through Security.framework. Only ever looks at its own
 * service there, and never lets macOS ask the user for permission: being denied is an error like any other.
 */
class MacKeychain(private val service: String) : SecretStore {
    override val name = "the macOS keychain"

    private val foundation = NativeLibrary.getInstance("CoreFoundation")
    private val security = NativeLibrary.getInstance("Security")

    /** A constant of one of the frameworks, a pointer to a CFString or CFBoolean */
    private fun NativeLibrary.constant(name: String): Pointer = getGlobalVariableAddress(name).getPointer(0)

    /** Core Foundation objects made for one call, released after it */
    private inner class Scope : AutoCloseable {
        private val owned = mutableListOf<Pointer>()

        fun own(pointer: Pointer?): Pointer = (pointer ?: error("Out of memory")).also { owned += it }

        fun string(text: String): Pointer {
            val bytes = text.toByteArray()
            // 0x08000100 is UTF-8
            return own(foundation.getFunction("CFStringCreateWithBytes").invokePointer(arrayOf(null, bytes, bytes.size.toLong(), 0x08000100, 0.toByte())))
        }

        fun data(bytes: ByteArray): Pointer = own(foundation.getFunction("CFDataCreate").invokePointer(arrayOf(null, bytes, bytes.size.toLong())))

        fun array(item: Pointer): Pointer = own(
            foundation.getFunction("CFArrayCreate")
                .invokePointer(arrayOf(null, PointerByReference(item), 1L, foundation.getGlobalVariableAddress("kCFTypeArrayCallBacks")))
        )

        fun dictionary(vararg entries: Pair<String, Pointer>): Pointer {
            val dictionary = own(
                foundation.getFunction("CFDictionaryCreateMutable").invokePointer(
                    arrayOf(
                        null, 0L, foundation.getGlobalVariableAddress("kCFTypeDictionaryKeyCallBacks"),
                        foundation.getGlobalVariableAddress("kCFTypeDictionaryValueCallBacks"),
                    )
                )
            )
            val set = foundation.getFunction("CFDictionarySetValue")
            entries.forEach { (key, value) -> set.invokeVoid(arrayOf(dictionary, security.constant(key), value)) }
            return dictionary
        }

        /** The default keychain, others the user has are left alone */
        val keychain: Pointer by lazy {
            val result = PointerByReference()
            check(security.getFunction("SecKeychainCopyDefault").invokeInt(arrayOf(result)), "No default keychain")
            own(result.value)
        }

        fun query(key: String, vararg more: Pair<String, Pointer>): Pointer = dictionary(
            "kSecClass" to security.constant("kSecClassGenericPassword"),
            "kSecAttrService" to string(service),
            "kSecAttrAccount" to string(key),
            "kSecMatchSearchList" to array(keychain),
            *more,
        )

        override fun close() {
            val release = foundation.getFunction("CFRelease")
            owned.asReversed().forEach { release.invokeVoid(arrayOf(it)) }
        }
    }

    private fun check(status: Int, what: String) {
        if (status != 0) error("$what (keychain error $status)")
    }

    /** Runs [block] with the system's permission and unlock windows turned off for this app */
    private fun <T> quietly(block: Scope.() -> T): T = synchronized(MacKeychain) {
        val allowed = com.sun.jna.ptr.ByteByReference(1)
        security.getFunction("SecKeychainGetUserInteractionAllowed").invokeInt(arrayOf(allowed))
        val setAllowed = security.getFunction("SecKeychainSetUserInteractionAllowed")
        check(setAllowed.invokeInt(arrayOf(0.toByte())), "Could not turn off the keychain's windows")
        try {
            Scope().use(block)
        } finally {
            setAllowed.invokeInt(arrayOf(allowed.value))
        }
    }

    override fun get(key: String): String? = quietly {
        val result = PointerByReference()
        val yes = foundation.constant("kCFBooleanTrue")
        val query = query(key, "kSecReturnData" to yes, "kSecMatchLimit" to security.constant("kSecMatchLimitOne"))
        val status = security.getFunction("SecItemCopyMatching").invokeInt(arrayOf(query, result))
        if (status == NOT_FOUND) return@quietly null
        check(status, "Could not read")
        val data = own(result.value)
        val length = foundation.getFunction("CFDataGetLength").invokeLong(arrayOf(data)).toInt()
        if (length == 0) "" else String(foundation.getFunction("CFDataGetBytePtr").invokePointer(arrayOf(data)).getByteArray(0, length), Charsets.UTF_8)
    }

    override fun set(key: String, value: String) = quietly {
        val data = data(value.toByteArray())
        // Fails for a secret saved by a build of the app with another signature, only the user can remove that one
        var status = security.getFunction("SecItemUpdate").invokeInt(arrayOf(query(key), dictionary("kSecValueData" to data)))
        if (status == NOT_FOUND) {
            val item = dictionary(
                "kSecClass" to security.constant("kSecClassGenericPassword"),
                "kSecAttrService" to string(service),
                "kSecAttrAccount" to string(key),
                "kSecAttrLabel" to string(service),
                "kSecValueData" to data,
                "kSecUseKeychain" to keychain,
            )
            status = security.getFunction("SecItemAdd").invokeInt(arrayOf(item, null))
        }
        check(status, "Could not save")
    }

    override fun remove(key: String) = quietly {
        val status = security.getFunction("SecItemDelete").invokeInt(arrayOf(query(key)))
        if (status != NOT_FOUND) check(status, "Could not remove")
    }

    private companion object {
        const val NOT_FOUND = -25300
    }
}

/**
 * The Secret Service (GNOME Keyring, KWallet) through libsecret. A locked keyring counts as missing: unlocking it
 * would ask for a password.
 */
class LinuxSecretService(private val service: String) : SecretStore {
    override val name = "the Secret Service"

    private val glib = NativeLibrary.getInstance("libglib-2.0.so.0")
    private val gobject = NativeLibrary.getInstance("libgobject-2.0.so.0")
    private val secret = NativeLibrary.getInstance("libsecret-1.so.0")

    // Kept for as long as the app runs, the library holds on to them
    private val strings = HashMap<String, Memory>()
    private fun string(text: String): Memory = strings.getOrPut(text) { Memory(text.toByteArray().size + 1L).apply { setString(0, text, "UTF-8") } }

    private fun table(vararg entries: Pair<String, Pointer?>): Pointer {
        val table = glib.getFunction("g_hash_table_new").invokePointer(arrayOf(glib.getFunction("g_str_hash"), glib.getFunction("g_str_equal")))
        val insert = glib.getFunction("g_hash_table_insert")
        entries.forEach { (key, value) -> insert.invokeVoid(arrayOf(table, string(key), value)) }
        return table
    }

    private val schema: Pointer by lazy {
        // Both attributes are strings (0)
        secret.getFunction("secret_schema_newv").invokePointer(arrayOf("com.lagradost.cloudstream4", 0, table("service" to null, "account" to null)))
    }

    /** Calls [function] with [arguments] and a place for its error, which becomes an exception */
    private fun <T> call(function: String, vararg arguments: Any?, run: Function.(Array<Any?>) -> T): T {
        val error = PointerByReference()
        val result = secret.getFunction(function).run(arrayOf(*arguments, error))
        error.value?.let { problem ->
            // GError: domain, code, message
            val message = problem.getPointer(8)?.getString(0, "UTF-8")
            glib.getFunction("g_error_free").invokeVoid(arrayOf(problem))
            error("$function: $message")
        }
        return result
    }

    private fun requireUnlocked() {
        val connection = call("secret_service_get_sync", 0, null) { invokePointer(it) } ?: error("No secret service")
        try {
            val collection = call("secret_collection_for_alias_sync", connection, "default", 0, null) { invokePointer(it) } ?: error("No default keyring")
            val locked = secret.getFunction("secret_collection_get_locked").invokeInt(arrayOf(collection))
            gobject.getFunction("g_object_unref").invokeVoid(arrayOf(collection))
            check(locked == 0) { "The keyring is locked" }
        } finally {
            gobject.getFunction("g_object_unref").invokeVoid(arrayOf(connection))
        }
    }

    private fun <T> withAttributes(key: String, block: (Pointer) -> T): T {
        val account = Memory(key.toByteArray().size + 1L).apply { setString(0, key, "UTF-8") }
        val attributes = table("service" to string(service), "account" to account)
        try {
            return block(attributes)
        } finally {
            glib.getFunction("g_hash_table_unref").invokeVoid(arrayOf(attributes))
        }
    }

    @Synchronized
    override fun get(key: String): String? {
        requireUnlocked()
        return withAttributes(key) { attributes ->
            val password = call("secret_password_lookupv_sync", schema, attributes, null) { invokePointer(it) } ?: return@withAttributes null
            password.getString(0, "UTF-8").also { secret.getFunction("secret_password_free").invokeVoid(arrayOf(password)) }
        }
    }

    @Synchronized
    override fun set(key: String, value: String) {
        requireUnlocked()
        val password = Memory(value.toByteArray().size + 1L).apply { setString(0, value, "UTF-8") }
        val stored = withAttributes(key) { attributes ->
            call("secret_password_storev_sync", schema, attributes, "default", service, password, null) { invokeInt(it) }
        }
        password.clear()
        check(stored != 0) { "It was not stored" }
    }

    @Synchronized
    override fun remove(key: String) {
        requireUnlocked()
        withAttributes(key) { attributes -> call("secret_password_clearv_sync", schema, attributes, null) { invokeInt(it) } }
    }
}
