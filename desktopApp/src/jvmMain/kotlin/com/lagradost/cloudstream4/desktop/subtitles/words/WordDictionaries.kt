package com.lagradost.cloudstream4.desktop.subtitles.words

import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppDns
import com.lagradost.cloudstream4.desktop.data.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException
import java.util.zip.ZipFile
import javax.xml.stream.XMLStreamException

/** A dictionary that can be downloaded, with what its licence asks to be named */
data class DictionarySource(
    val id: String,
    /** What is learned, and the language it is explained in */
    val language: WordLanguage,
    val meanings: String,
    val name: String,
    val licence: String,
    val licenceUrl: String,
    /** Its page, for people */
    val page: String,
    val url: String,
    val bytes: Long,
    /** Null for the ones that are published anew under the same address */
    val sha256: String? = null,
    /** The file in the archive that [url] is */
    val inArchive: String? = null,
    val isTei: Boolean = false,
    /** Less than this and it is not the dictionary. Far below what it has, a file that was cut off is noticed by other means */
    val minEntries: Int,
)

/** The dictionaries on offer. The sizes and addresses were looked up on 2026-12-28 */
object DictionarySources {
    private const val BY_SA_4 = "https://creativecommons.org/licenses/by-sa/4.0/"

    private fun wikDict(language: WordLanguage, meanings: String, file: String, bytes: Long, minEntries: Int) = DictionarySource(
        "wikdict-${language.code}-$meanings", language, meanings, "WikDict", "CC BY-SA 4.0", BY_SA_4, "https://www.wikdict.com/",
        "https://download.wikdict.com/dictionaries/tei/recommended/$file.tei", bytes, isTei = true, minEntries = minEntries,
    )

    val all = listOf(
        // MDBG, which publishes it, does not want programs to download it from there. This copy is in a Python package, whose
        // files are there to be downloaded by programs and never change.
        DictionarySource(
            "cedict", WordLanguage.Chinese, "en", "CC-CEDICT", "CC BY-SA 4.0", BY_SA_4, "https://cc-cedict.org/",
            "https://files.pythonhosted.org/packages/ff/a2/0a1284e7dde410620f341dffc53a5f6f40f1aa188418fe096fe1411403e8/pycccedict-1.2.0-py3-none-any.whl",
            3_828_790, "a810ca3255516a090f5f9059d6cdb156f86842f579f658a7ae7a84273bcd6326", "pycccedict/data/cedict_1_0_ts_utf-8_mdbg.txt.gz", minEntries = 100_000,
        ),
        DictionarySource(
            "cfdict", WordLanguage.Chinese, "fr", "CFDICT", "CC BY-SA 3.0", "https://creativecommons.org/licenses/by-sa/3.0/", "https://chine.in/mandarin/dictionnaire/CFDICT/",
            "https://chine.in/assets/cfdict/cfdict.u8", 3_522_011, minEntries = 30_000,
        ),
        wikDict(WordLanguage.English, "fr", "eng-fra", 35_338_585, 5_000),
        wikDict(WordLanguage.English, "zh", "eng-zho", 12_961_616, 2_000),
        wikDict(WordLanguage.French, "en", "fra-eng", 57_415_005, 5_000),
        wikDict(WordLanguage.French, "zh", "fra-zho", 5_241_943, 1_000),
    )
}

sealed interface DictionaryState {
    data class Downloading(val done: Long, val total: Long) : DictionaryState
    /** Being turned into what can be searched */
    data object Preparing : DictionaryState
    data class Failed(val reason: Reason) : DictionaryState

    enum class Reason { NoConnection, WrongFile, Other }
}

/** The file is not the dictionary, or not all of it */
class WrongDictionaryException(message: String) : IOException(message)

/** The dictionaries in [dir] on this computer. Nothing is downloaded unless [download] is called */
class DictionaryStore(private val dir: File, private val sources: List<DictionarySource> = DictionarySources.all, private val client: () -> OkHttpClient = { safeClient }) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val open = ConcurrentHashMap<String, WordFile>()
    private val jobs = HashMap<String, Job>()

    private val _installed = MutableStateFlow(look())
    /** The ones that can be used */
    val installed: StateFlow<Set<String>> = _installed.asStateFlow()

    private val _states = MutableStateFlow(emptyMap<String, DictionaryState>())
    /** What goes on with the others, by id */
    val states: StateFlow<Map<String, DictionaryState>> = _states.asStateFlow()

    private fun fileOf(id: String) = File(dir, "$id.words")
    private fun look(): Set<String> = sources.map { it.id }.filterTo(LinkedHashSet()) { fileOf(it).isFile }

    fun bytes(id: String): Long = fileOf(id).length()

    /** The installed dictionaries of [language], those that explain in [preferred] first */
    fun of(language: WordLanguage, preferred: String): List<DictionarySource> =
        sources.filter { it.language == language && it.id in _installed.value }.sortedByDescending { it.meanings == preferred }

    /** Null when it was deleted or cannot be read, which counts as not being there from then on */
    fun words(id: String): WordFile? = try {
        synchronized(open) { if (id in _installed.value) open.getOrPut(id) { WordFile(fileOf(id)) } else null }
    } catch (e: IOException) {
        AppLog.log("Words: $id cannot be read, ${e.message}")
        _installed.update { it - id }
        null
    }

    fun download(source: DictionarySource) = synchronized(jobs) {
        if (jobs[source.id]?.isActive == true) return@synchronized
        jobs[source.id] = scope.launch {
            try {
                install(source)
                _states.update { it - source.id }
            } catch (e: CancellationException) {
                _states.update { it - source.id }
                throw e
            } catch (t: Throwable) {
                logError(t)
                val reason = when (t) {
                    is WrongDictionaryException -> DictionaryState.Reason.WrongFile
                    is NoConnectionException -> DictionaryState.Reason.NoConnection
                    else -> DictionaryState.Reason.Other
                }
                _states.update { it + (source.id to DictionaryState.Failed(reason)) }
            }
        }
    }

    fun cancel(id: String) {
        synchronized(jobs) { jobs[id] }?.cancel()
        _states.update { it - id }
    }

    fun delete(id: String) {
        synchronized(open) {
            _installed.update { it - id }
            open.remove(id)?.close()
            fileOf(id).delete()
        }
        AppLog.log("Words: $id deleted")
    }

    private class NoConnectionException(cause: IOException) : IOException(cause)

    internal suspend fun install(source: DictionarySource) = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val download = File(dir, "${source.id}.part")
        val unfinished = File(dir, "${source.id}.tmp")
        try {
            _states.update { it + (source.id to DictionaryState.Downloading(0, source.bytes)) }
            try {
                fetch(source, download)
            } catch (e: WrongDictionaryException) {
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw NoConnectionException(e)
            }
            _states.update { it + (source.id to DictionaryState.Preparing) }
            check(source, download)
            val context = currentCoroutineContext()
            val count = convert(source, download, unfinished) { context.ensureActive() }
            synchronized(open) {
                open.remove(source.id)?.close()
                Files.move(unfinished.toPath(), fileOf(source.id).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                _installed.update { it + source.id }
            }
            AppLog.log("Words: ${source.id} is ready, $count entries")
        } finally {
            download.delete()
            unfinished.delete()
        }
    }

    private suspend fun fetch(source: DictionarySource, to: File) = coroutineScope {
        val call = client().newCall(Request.Builder().url(source.url).header("Accept-Encoding", "identity").build())
        // Reading blocks, only closing the connection ends it
        val watcher = launch { try { awaitCancellation() } finally { call.cancel() } }
        try {
            call.execute().use { response ->
                if (response.code != 200) throw IOException("the server answered ${response.code}")
                val length = response.body.contentLength()
                // They grow and shrink a little with each edition. A page that says sorry is much smaller.
                if (length >= 0 && !fits(source, length)) throw WrongDictionaryException("${source.id} has $length bytes")
                val total = if (length > 0) length else source.bytes
                to.outputStream().use { out ->
                    val input = response.body.byteStream()
                    val buffer = ByteArray(128 * 1024)
                    var done = 0L
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        done += read
                        if (done > source.bytes * MAX_GROWTH) throw WrongDictionaryException("${source.id} does not end")
                        out.write(buffer, 0, read)
                        _states.update { it + (source.id to DictionaryState.Downloading(done, total)) }
                    }
                    if (length >= 0 && done != length) throw IOException("the connection ended")
                }
            }
        } catch (e: IOException) {
            if (!isActive) throw CancellationException("cancelled", e)
            throw e
        } finally {
            watcher.cancel()
        }
    }

    private fun fits(source: DictionarySource, length: Long): Boolean =
        if (source.sha256 != null) length == source.bytes else length in source.bytes / MAX_GROWTH..source.bytes * MAX_GROWTH

    private fun check(source: DictionarySource, file: File) {
        if (source.sha256 == null) return
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) digest.update(buffer, 0, input.read(buffer).takeIf { it >= 0 } ?: break)
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (sha256 != source.sha256) throw WrongDictionaryException("${source.id} has the checksum $sha256")
    }

    companion object {
        private const val MAX_GROWTH = 3

        /** Not the app's own client: this one refuses wrong certificates and never leaves HTTPS */
        private val safeClient: OkHttpClient by lazy {
            OkHttpClient.Builder().dns(AppDns).followSslRedirects(false).connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
        }

        /** Turns the published [file] into a [WordFile], and says how many entries it has */
        internal fun convert(source: DictionarySource, file: File, to: File, stillWanted: () -> Unit = {}): Int {
            val read = try {
                WordFile.Writer(to).use { writer ->
                    val add = { entry: DictionaryEntry, forms: List<String> -> stillWanted(); writer.add(entry, forms) }
                    fun read(input: InputStream) = if (source.isTei) DictionaryFiles.tei(input, add) else DictionaryFiles.cedict(input, add)
                    val result = if (source.inArchive == null) file.inputStream().buffered().use(::read) else ZipFile(file).use { zip ->
                        val part = zip.getEntry(source.inArchive) ?: throw WrongDictionaryException("${source.id} has no ${source.inArchive}")
                        GZIPInputStream(zip.getInputStream(part), 1 shl 16).use(::read)
                    }
                    writer.finish()
                    result
                }
            } catch (e: XMLStreamException) {
                throw WrongDictionaryException("${source.id} cannot be read: ${e.message}")
            } catch (e: ZipException) {
                throw WrongDictionaryException("${source.id} cannot be read: ${e.message}")
            } catch (e: EOFException) {
                throw WrongDictionaryException("${source.id} cannot be read: ${e.message}")
            }
            val expected = read.declared
            // Most of these files say how many entries they have, so one that was cut off does not pass
            if (read.read < source.minEntries || expected != null && read.read < expected * 0.99) {
                throw WrongDictionaryException("${source.id} has ${read.read} entries of ${expected ?: "at least ${source.minEntries}"}")
            }
            return read.read
        }
    }
}

/** The app's dictionaries, shared by all profiles */
val wordDictionaries: DictionaryStore by lazy { DictionaryStore(File(AppDirs.dataDir, "dictionaries")) }
