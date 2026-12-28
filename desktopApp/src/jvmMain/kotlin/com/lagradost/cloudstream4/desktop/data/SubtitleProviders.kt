package com.lagradost.cloudstream4.desktop.data

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.subtitles.SubtitleEncoding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.zip.ZipInputStream

/** What to look for: [language] is a code of the Subtitle language setting, like en, fr or pt-br */
data class SubtitleQuery(
    val title: String,
    val language: String,
    val season: Int? = null,
    val episode: Int? = null,
    /** The year a movie came out or a show started, never an episode's */
    val year: Int? = null,
    val imdbId: String? = null,
    /** Where a show is from, like US, for shows of the same name */
    val country: String? = null,
) {
    val isEpisode: Boolean get() = season != null || episode != null
}

/** A subtitle file found on a subtitle site */
data class OnlineSubtitle(
    val provider: String,
    val id: String,
    val release: String,
    val language: String,
    val downloads: Int? = null,
    val hearingImpaired: Boolean = false,
)

/** A signed in subtitle site account, kept out of backups and sync */
data class SubtitleAccount(
    val username: String,
    /** Kept to sign in again when the session ends, OpenSubtitles sessions last a day */
    val password: String? = null,
    val token: String? = null,
    val expiresAt: Long = 0,
)

abstract class SubtitleProvider(val name: String) {
    /** Whether signing in is possible, and needed before searching */
    open val signIn: SignIn = SignIn.None
    enum class SignIn { None, Optional, Required }

    val account: SubtitleAccount? get() = AppData.subtitleAccounts[name]
    val usable: Boolean get() = signIn != SignIn.Required || account != null

    abstract suspend fun search(query: SubtitleQuery): List<OnlineSubtitle>
    /** The subtitle's text, the episode's file when it comes in a season pack */
    abstract suspend fun text(subtitle: OnlineSubtitle, query: SubtitleQuery): String

    /** Checks the account and keeps it, an error says why it was refused */
    open suspend fun signIn(username: String, password: String): SubtitleAccount = error("No accounts")

    fun signOut() = AppData.setSubtitleAccount(name, null)
}

object SubtitleProviders {
    val all: List<SubtitleProvider> = listOf(OpenSubtitles, SubDl, SubSource, Addic7ed)

    /** Every usable site at once, the ones that fail are left out */
    suspend fun search(query: SubtitleQuery): List<OnlineSubtitle> = coroutineScope {
        // Passwords and keys are read from the system's store in the background when the app starts
        AppData.accountsReady()
        all.filter { it.usable }.map { provider ->
            async {
                try {
                    withTimeoutOrNull(20_000) { provider.search(query) }.orEmpty()
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    AppLog.log("Subtitles: ${provider.name} search failed, ${t.message}")
                    emptyList()
                }
            }
        }.awaitAll().flatten()
    }

    /** Downloads [subtitle] to the cache */
    suspend fun download(subtitle: OnlineSubtitle, query: SubtitleQuery): File = withContext(Dispatchers.IO) {
        val provider = all.first { it.name == subtitle.provider }
        val dir = File(AppDirs.cacheDir, "subtitles").also { it.mkdirs() }
        // The 2 leaves the files of older versions alone, which had Chinese and other encodings read wrong
        val file = File(dir, "${provider.name.lowercase()}-${subtitle.id.hashCode()}-${query.episode ?: 0}-2.srt")
        if (file.isFile && file.length() > 0) return@withContext file
        val text = provider.text(subtitle, query)
        // Kept as .srt for VLC unless it says otherwise
        val extension = when {
            text.trimStart().startsWith("WEBVTT") -> "vtt"
            text.contains("[Script Info]", true) -> "ass"
            else -> "srt"
        }
        File(dir, "${file.nameWithoutExtension}.$extension").apply { writeText(text) }
    }

    /** Names read as Latin-1 that were something else are turned back, episodes can be numbered with accents or in Chinese */
    private fun zipNames(names: List<String>, language: String?): List<String> {
        val bytes = names.map { name -> if (name.all { it.code <= 0xFF }) name.toByteArray(Charsets.ISO_8859_1) else null }
        fun isUtf8(name: ByteArray) = '\uFFFD' !in name.toString(Charsets.UTF_8)
        // One name is too short to tell
        val others = bytes.filterNotNull().filterNot(::isUtf8).fold(ByteArray(0)) { all, name -> all + name + '\n'.code.toByte() }
        val charset = SubtitleEncoding.of(others, language)
        return names.zip(bytes) { name, read -> if (read == null) name else read.toString(if (isUtf8(read)) Charsets.UTF_8 else charset) }
    }

    /** The subtitle files of a zip, the one for [episode] when it holds a whole season */
    fun fromZip(bytes: ByteArray, season: Int?, episode: Int?, language: String? = null): String {
        val files = mutableListOf<Pair<String, ByteArray>>()
        // Names in another encoding than UTF-8 would stop the reading, this one takes any byte
        ZipInputStream(bytes.inputStream(), Charsets.ISO_8859_1).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory && entry.name.substringAfterLast('.').lowercase() in setOf("srt", "vtt", "ass", "ssa")) {
                    files += entry.name to zip.readBytes()
                }
            }
        }
        if (files.isEmpty()) error(tr("The download has no subtitle file"))
        val chosen = SubtitleZip.pick(zipNames(files.map { it.first }, language), files.map { it.second.size }, season, episode)?.let(files::get)
            ?: error(tr("The download has no subtitle for this episode"))
        return subtitleText(chosen.second, language)
    }

    /** English names of a language code, how SubSource and Addic7ed label languages */
    fun englishName(code: String): String = when (code.lowercase()) {
        "pt-br" -> "Portuguese (Brazilian)"
        "zh-cn" -> "Chinese (Simplified)"
        else -> Locale.forLanguageTag(code.substringBefore('-')).getDisplayLanguage(Locale.ENGLISH)
    }
}

/** OpenSubtitles.com, with the Android app's key. Without an account only a few downloads a day are allowed */
object OpenSubtitles : SubtitleProvider("OpenSubtitles") {
    private const val HOST = "https://api.opensubtitles.com/api/v1"
    private val headers = mapOf("Api-Key" to "uyBLgFD17MgrYmA0gSXoKllMJBelOYj2", "User-Agent" to "Cloudstream3 v0.2")
    override val signIn = SignIn.Optional

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class FileInfo(@JsonProperty("file_id") val fileId: Int, @JsonProperty("file_name") val fileName: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Attributes(
        val language: String? = null,
        val release: String? = null,
        @JsonProperty("download_count") val downloadCount: Int = 0,
        @JsonProperty("hearing_impaired") val hearingImpaired: Boolean = false,
        val files: List<FileInfo> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Item(val attributes: Attributes)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Results(val data: List<Item> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Download(val link: String? = null, val message: String? = null, val remaining: Int? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Login(val token: String? = null, val message: String? = null)

    override suspend fun signIn(username: String, password: String): SubtitleAccount {
        val response = app.post("$HOST/login", headers = headers + mapOf("Accept" to "application/json"), json = mapOf("username" to username, "password" to password))
        val login = runCatching { mapper.readValue<Login>(response.text) }.getOrNull()
        val token = login?.token ?: error(login?.message ?: tr("Wrong username or password"))
        // Sessions last a day
        return SubtitleAccount(username, password, token, System.currentTimeMillis() + 23 * 3_600_000L).also { AppData.setSubtitleAccount(name, it) }
    }

    /** The session token, renewed when a day has passed */
    private suspend fun token(): String? {
        val account = account ?: return null
        if (account.token != null && account.expiresAt > System.currentTimeMillis()) return account.token
        return runCatching { signIn(account.username, account.password ?: return null).token }.getOrNull()
    }

    override suspend fun search(query: SubtitleQuery): List<OnlineSubtitle> {
        // The api redirects unless the parameters are sorted and lowercase
        val params = sortedMapOf("languages" to query.language.lowercase())
        if (query.imdbId != null) params["imdb_id"] = query.imdbId.removePrefix("tt").trimStart('0')
        else {
            params["query"] = query.title.lowercase()
            if (!query.isEpisode) query.year?.let { params["year"] = "$it" }
        }
        query.episode?.let { params["episode_number"] = "$it" }
        query.season?.let { params["season_number"] = "$it" }
        val text = app.get("$HOST/subtitles", headers = headers, params = params).text
        return mapper.readValue<Results>(text).data.mapNotNull { item ->
            val a = item.attributes
            val file = a.files.firstOrNull() ?: return@mapNotNull null
            OnlineSubtitle(name, "${file.fileId}", a.release ?: file.fileName ?: "", a.language ?: query.language, a.downloadCount, a.hearingImpaired)
        }.sortedByDescending { it.downloads }
    }

    override suspend fun text(subtitle: OnlineSubtitle, query: SubtitleQuery): String {
        val auth = token()?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty()
        val response = app.post(
            "$HOST/download",
            headers = headers + auth + mapOf("Accept" to "application/json"),
            json = mapOf("file_id" to subtitle.id.toInt()),
        )
        val download = runCatching { mapper.readValue<Download>(response.text) }.getOrNull()
        val link = download?.link ?: error(download?.message ?: tr("OpenSubtitles did not answer"))
        return subtitleText(app.get(link).okhttpResponse.body.bytes(), query.language)
    }
}

/** SubDL, searched with the API key of the user's account */
object SubDl : SubtitleProvider("SubDL") {
    private const val API = "https://api.subdl.com"
    override val signIn = SignIn.Required

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Token(val token: String? = null, val message: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Key(@JsonProperty("api_key") val apiKey: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Subtitle(
        @JsonProperty("release_name") val releaseName: String = "",
        val lang: String = "",
        val url: String? = null,
        val season: Int? = null,
        val episode: Int? = null,
        @JsonProperty("hi") val hearingImpaired: Boolean? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Response(val status: Boolean? = null, val subtitles: List<Subtitle> = emptyList(), val error: String? = null)

    private fun code(language: String) = when (language.lowercase()) {
        "pt-br" -> "BR_PT"
        else -> language.substringBefore('-').uppercase()
    }

    /** Only the API key is kept, not the password */
    override suspend fun signIn(username: String, password: String): SubtitleAccount {
        val login = runCatching {
            mapper.readValue<Token>(app.post("$API/login", json = mapOf("email" to username, "password" to password)).text)
        }.getOrNull()
        val token = login?.token ?: error(login?.message ?: tr("Wrong email or password"))
        val key = runCatching {
            mapper.readValue<Key>(app.get("$API/user/userApi", headers = mapOf("Authorization" to "Bearer $token")).text)
        }.getOrNull()?.apiKey ?: error(tr("SubDL did not give an API key"))
        return SubtitleAccount(username, token = key).also { AppData.setSubtitleAccount(name, it) }
    }

    override suspend fun search(query: SubtitleQuery): List<OnlineSubtitle> {
        val key = account?.token ?: return emptyList()
        val params = mutableMapOf("api_key" to key, "languages" to code(query.language), "subs_per_page" to "30")
        if (query.imdbId != null) params["imdb_id"] = query.imdbId
        else {
            params["film_name"] = query.title
            // The id already says which title it is, and the year of a show could be compared with an episode's
            if (!query.isEpisode) query.year?.let { params["year"] = "$it" }
        }
        query.season?.let { params["season_number"] = "$it" }
        query.episode?.let { params["episode_number"] = "$it" }
        val response = mapper.readValue<Response>(app.get("$API/api/v1/subtitles", params = params).text)
        return response.subtitles.mapNotNull { subtitle ->
            OnlineSubtitle(name, subtitle.url ?: return@mapNotNull null, subtitle.releaseName, subtitle.lang, hearingImpaired = subtitle.hearingImpaired == true)
        }
    }

    override suspend fun text(subtitle: OnlineSubtitle, query: SubtitleQuery): String =
        SubtitleProviders.fromZip(app.get("https://dl.subdl.com${subtitle.id}").okhttpResponse.body.bytes(), query.season, query.episode, query.language)
}

/** SubSource, found by the IMDb id, or by name when there is none */
object SubSource : SubtitleProvider("SubSource") {
    private const val API = "https://api.subsource.net/v1"

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Found(val link: String = "", val title: String = "", val type: String = "", val releaseYear: Int? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Search(val results: List<Found> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Item(
        val language: String = "",
        @JsonProperty("release_type") val releaseType: String? = null,
        @JsonProperty("release_info") val releaseInfo: String = "",
        @JsonProperty("hearing_impaired") val hearingImpaired: Int? = null,
        val link: String = "",
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Listing(val subtitles: List<Item> = emptyList())

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Token(@JsonProperty("download_token") val downloadToken: String = "")

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Details(val subtitle: Token = Token())

    override suspend fun search(query: SubtitleQuery): List<OnlineSubtitle> {
        val search = mapper.readValue<Search>(
            app.post("$API/movie/search", json = mapOf("includeSeasons" to false, "limit" to 15, "query" to (query.imdbId ?: query.title), "signal" to "{}")).text
        )
        val found = if (query.imdbId != null) search.results.firstOrNull() else {
            val results = search.results.filter { (it.type == "movie") != query.isEpisode }
            // Names are not unique, without a year only one title can be meant
            val candidates = results.mapIndexed { i, it -> TitleCandidate(i, it.type == "movie", listOf(it.title), it.releaseYear) }
            TitleMatch.pick(candidates, query.title, query.year)
                ?.takeIf { query.year != null || candidates.count { other -> TitleMatch.sameName(other.names.first(), query.title) } == 1 }
                ?.let { results[it.id] }
        }
        val slug = found?.link?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: return emptyList()
        val path = if (query.season != null) "$slug/season-${query.season}" else slug
        val language = SubtitleProviders.englishName(query.language)
        val items = mapper.readValue<Listing>(app.get("$API/subtitles/$path").text).subtitles.filter {
            it.releaseType != "trailer" && it.language.replace('_', ' ').equals(language, true)
        }
        // The episode's own files first, then whole seasons, whose episode is taken from the zip
        val episode = query.episode?.let { Regex("""(?i)e0*$it(?!\d)""") }
        val forEpisode = if (episode == null) items else items.filter { episode.containsMatchIn(it.releaseInfo) } +
            items.filter { !Regex("""(?i)e\d{1,3}""").containsMatchIn(it.releaseInfo) }
        return forEpisode.map { OnlineSubtitle(name, it.link, it.releaseInfo, it.language.replaceFirstChar(Char::uppercase), hearingImpaired = it.hearingImpaired == 1) }
    }

    override suspend fun text(subtitle: OnlineSubtitle, query: SubtitleQuery): String {
        val token = mapper.readValue<Details>(app.get("$API/subtitle/${subtitle.id}").text).subtitle.downloadToken
        return SubtitleProviders.fromZip(app.get("$API/subtitle/download/$token").okhttpResponse.body.bytes(), query.season, query.episode, query.language)
    }
}

/** Addic7ed, strong for TV shows, read from its web pages */
object Addic7ed : SubtitleProvider("Addic7ed") {
    private const val HOST = "https://www.addic7ed.com"

    /** Addic7ed's own language numbers and names */
    private val languages = mapOf(
        "en" to ("1" to "English"), "fr" to ("8" to "French"), "zh-cn" to ("41" to "Chinese (Simplified)"),
        "es" to ("4" to "Spanish"), "de" to ("11" to "German"), "it" to ("7" to "Italian"),
        "pt-br" to ("10" to "Portuguese (Brazilian)"), "pt" to ("9" to "Portuguese"), "ja" to ("32" to "Japanese"),
        "ko" to ("42" to "Korean"), "ar" to ("38" to "Arabic"), "ru" to ("19" to "Russian"), "nl" to ("17" to "Dutch"),
        "pl" to ("21" to "Polish"), "tr" to ("16" to "Turkish"), "sv" to ("18" to "Swedish"), "hi" to ("55" to "Hindi"),
    )

    /** The show or movie of "The Office (US) - 01x02 - Diversity day" */
    private fun titleOf(text: String) = text.replace(Regex("""\s+-\s+\d+x\d+.*"""), "").trim()

    private fun absolute(url: String) = when {
        url.startsWith("http") -> url
        url.startsWith("/") -> HOST + url
        else -> "$HOST/$url"
    }

    override suspend fun search(query: SubtitleQuery): List<OnlineSubtitle> {
        val (number, languageName) = languages[query.language.lowercase()] ?: return emptyList()
        val season = query.season ?: 0
        val episode = query.episode ?: 0
        val title = TitleMatch.split(query.title).name
        val words = if (season > 0) "$title $season $episode" else title
        val response = app.get("$HOST/search.php", params = mapOf("search" to words, "Submit" to "Search"))
        // It allows few searches in a row, that is not the same as finding nothing
        if (!response.isSuccessful) error("HTTP ${response.code}")
        var page = response.url
        if (!page.contains("/movie/") && !page.contains("/serie/")) {
            val selector = if (season > 0) "a[href~=serie/[^/]+/$season/$episode/]" else "a[href~=movie/]"
            // "The Office (UK) - 01x02 - Work experience", or "Dune (2021)"
            val listed = response.document.select("table.tabel a").select(selector).map { titleOf(it.text()) to it.attr("href") }
            val chosen = TitleMatch.pickListed(listed.map { it.first }, query.title, query.year, query.country) ?: return emptyList()
            page = absolute(listed.first { it.first == chosen }.second)
        }
        // Episode pages can be filtered by language
        if (page.contains("/serie/")) page = page.substringBeforeLast("/") + "/$number"
        val document = app.get(page).document
        val found = document.selectFirst("span.titulo")?.text()?.substringBefore(" Subtitle").orEmpty()
        // A search with one result opens it right away, it can be another show too
        if (found.isNotBlank() && TitleMatch.pickListed(listOf(titleOf(found)), query.title, query.year, query.country) == null) return emptyList()
        return document.select(".tabel95 .tabel95 tr:has(.language)").filter { it.selectFirst(".language")?.text()?.trim() == languageName }.mapNotNull { row ->
            val table = row.parent() ?: return@mapNotNull null
            val link = row.selectFirst("a[href~=updated/|original/]")?.attr("href") ?: return@mapNotNull null
            val version = table.select(".NewsTitle").text().substringAfter("Version ").substringBefore(", Duration")
            OnlineSubtitle(
                name, absolute(link), listOf(found, version).filter { it.isNotBlank() }.joinToString(" · "), languageName,
                hearingImpaired = table.select("[title=\"Hearing Impaired\"]").isNotEmpty(),
            )
        }.distinctBy { it.id }
    }

    override suspend fun text(subtitle: OnlineSubtitle, query: SubtitleQuery): String {
        val response = app.get(subtitle.id, referer = "$HOST/")
        if (!response.isSuccessful) error(tr("Addic7ed refused the download, it allows a few a day"))
        return subtitleText(response.okhttpResponse.body.bytes(), query.language)
    }
}

/** Subtitle bytes as text: the right encoding, and garbled characters repaired. [language] is a code like "zh-cn" if it is known. */
fun subtitleText(bytes: ByteArray, language: String? = null): String = repairMojibake(SubtitleEncoding.decode(bytes, language)).removePrefix("\uFEFF")

private val mojibake = Regex("[ÂÃâ][\u0080-\u00BF\u0152\u0153\u0160\u0161\u0178\u017D\u017E\u0192\u02C6\u02DC\u2013-\u203A\u20AC\u2122]")
private val cp1252 = charset("windows-1252")

/**
 * Text that was UTF-8 read as Windows-1252 and saved again, "â™ª" for "♪" and "Ã©" for "é", is turned back.
 * Line by line, files often mix both.
 */
private fun repairMojibake(text: String): String {
    if (!mojibake.containsMatchIn(text)) return text
    return text.lines().joinToString("\n") { line ->
        if (!mojibake.containsMatchIn(line)) return@joinToString line
        val bytes = java.io.ByteArrayOutputStream()
        for (char in line) {
            val encoded = char.toString().toByteArray(cp1252)
            // A character Windows-1252 cannot hold means the line was not mojibake
            if (encoded.size != 1 || (encoded[0] == '?'.code.toByte() && char != '?')) {
                if (char.code in 0x80..0xFF) bytes.write(char.code) else return@joinToString line
            } else bytes.write(encoded[0].toInt())
        }
        try {
            Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            line
        }
    }
}

