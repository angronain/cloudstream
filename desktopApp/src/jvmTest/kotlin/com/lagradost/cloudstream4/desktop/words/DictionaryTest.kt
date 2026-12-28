package com.lagradost.cloudstream4.desktop.words

import com.lagradost.cloudstream4.desktop.subtitles.words.DictionaryEntry
import com.lagradost.cloudstream4.desktop.subtitles.words.DictionaryFiles
import com.lagradost.cloudstream4.desktop.subtitles.words.DictionarySource
import com.lagradost.cloudstream4.desktop.subtitles.words.DictionarySources
import com.lagradost.cloudstream4.desktop.subtitles.words.DictionaryState
import com.lagradost.cloudstream4.desktop.subtitles.words.DictionaryStore
import com.lagradost.cloudstream4.desktop.subtitles.words.Meaning
import com.lagradost.cloudstream4.desktop.subtitles.words.WordFile
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLanguage
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLookup
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** With a few lines written by hand in the formats of the dictionaries, the real files are never downloaded here */
class DictionaryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val cedict = """
        # CC-CEDICT
        #! version=1
        #! entries=11
        中國人 中国人 [Zhong1 guo2 ren2] /Chinese person/
        中國 中国 [Zhong1 guo2] /China/
        你好 你好 [ni3 hao3] /hello/hi/
        行 行 [hang2] /row; line/profession/CL:個|个[ge4]/
        行 行 [xing2] /to walk/OK!/
        電影院 电影院 [dian4 ying3 yuan4] /cinema/movie theater/CL:家[jia1],座[zuo4]/
        王 王 [Wang2] /surname Wang/
        王 王 [wang2] /king/
        綠 绿 [lu:4] /green/Taiwan pr. [lu:4]/
        甭 甭 [beng2] /contraction of 不用[bu4 yong4]/see 電影|电影[dian4 ying3]/
        二次方程 二次方程 [[er4ci4 fang1cheng2]] /quadratic equation/
    """.trimIndent()

    private fun tei(entries: String, count: Int, language: String = "fr", to: String = "en") = """<?xml version="1.0" encoding="UTF-8"?>
<?xml-stylesheet type="text/css" href="freedict-dictionary.css"?>
<!DOCTYPE TEI SYSTEM "freedict-P5.dtd">
<TEI xmlns="http://www.tei-c.org/ns/1.0" xmlns:wikdict="http://www.wikdict.com/ns/1.0">
  <teiHeader><fileDesc><extent>$count headwords</extent></fileDesc></teiHeader>
  <text><body xml:lang="$language">$entries</body></text>
</TEI>"""

    private val french = tei(
        """
        <entry><form><orth>cheval</orth><pron>ʃəval</pron><pron>ʃval</pron><form type="infl"><orth wikdict:show="true">chevaux</orth></form></form>
          <gramGrp><pos>n</pos><gen>masc</gen></gramGrp>
          <sense><cit type="trans" xml:lang="en"><quote>horse</quote></cit><sense><def>Animal &amp; monture</def></sense><sense><def>Viande</def></sense></sense>
          <sense><cit type="trans" xml:lang="en"><quote>horsepower</quote><gramGrp><pos>n</pos></gramGrp></cit><cit type="trans" xml:lang="en"><quote>hp</quote></cit></sense></entry>
        <entry><form><orth>manger</orth></form><gramGrp><pos>v</pos></gramGrp><sense><cit type="trans" xml:lang="en"><quote>eat</quote></cit></sense></entry>
        <entry><form><orth>être</orth></form><gramGrp><pos>v</pos></gramGrp><sense><cit type="trans" xml:lang="en"><quote>be</quote></cit></sense></entry>
        <entry><form><orth>est</orth></form><gramGrp><pos>n</pos><gen>masc</gen></gramGrp><sense><cit type="trans" xml:lang="en"><quote>east</quote></cit></sense></entry>
        <entry><form><orth>eur</orth></form><gramGrp><pos>suffix</pos></gramGrp><sense><cit type="trans" xml:lang="en"><quote>er</quote></cit></sense></entry>
        """, 5,
    )

    private fun source(id: String, language: WordLanguage, meanings: String, isTei: Boolean, url: String = "", bytes: Long = 1000, sha256: String? = null, inArchive: String? = null, minEntries: Int = 3) =
        DictionarySource(id, language, meanings, "Test", "CC", "", "", url, bytes, sha256, inArchive, isTei, minEntries)

    private val zhEn = source("zh-en", WordLanguage.Chinese, "en", false)
    private val frEn = source("fr-en", WordLanguage.French, "en", true)

    private fun lookup(vararg files: Pair<DictionarySource, String>): WordLookup {
        val dir = temp.newFolder()
        files.forEach { (source, text) ->
            val published = temp.newFile().apply { writeText(text) }
            DictionaryStore.convert(source, published, File(dir, "${source.id}.words"))
        }
        return WordLookup(DictionaryStore(dir, files.map { it.first })) { "en" }
    }

    @Test
    fun `reads the lines of cedict`() {
        val entries = ArrayList<DictionaryEntry>()
        val read = DictionaryFiles.cedict(cedict.byteInputStream()) { entry, _ -> entries += entry }
        assertEquals(11, read.declared)
        assertEquals(11, read.read)
        assertEquals(DictionaryEntry("中国人", listOf(Meaning("Chinese person")), "Zhōng guó rén", "中國人"), entries[0])
        // Words to count with are left out, and there is no traditional form where it is the same
        assertEquals(DictionaryEntry("行", listOf(Meaning("row; line"), Meaning("profession")), "háng"), entries[3])
        assertEquals(DictionaryEntry("绿", listOf(Meaning("green")), "lǜ", "綠"), entries[8])
        assertEquals(listOf(Meaning("contraction of 不用 (bù yòng)"), Meaning("see 电影 (diàn yǐng)")), entries[9].meanings)
        assertEquals("èrcì fāngchéng", entries[10].reading)
    }

    @Test
    fun `reads the entries of wikdict`() {
        val entries = ArrayList<Pair<DictionaryEntry, List<String>>>()
        val read = DictionaryFiles.tei(french.byteInputStream()) { entry, forms -> entries += entry to forms }
        assertEquals(5, read.declared)
        assertEquals(5, read.read)
        // The suffix is left out
        assertEquals(listOf("cheval", "manger", "être", "est"), entries.map { it.first.word })
        val (horse, forms) = entries[0]
        assertEquals(DictionaryEntry("cheval", listOf(Meaning("horse", "Animal & monture"), Meaning("horsepower, hp")), "ʃəval", kind = "n", gender = "masc"), horse)
        assertEquals(listOf("chevaux"), forms)
    }

    @Test
    fun `finds words by themselves and by their forms`() {
        val lookup = lookup(zhEn to cedict, frEn to french)
        fun find(word: String, language: WordLanguage) = lookup.find(word, language)?.entries?.map { it.word to it.meanings.first().text }
        assertEquals(listOf("电影院" to "cinema"), find("电影院", WordLanguage.Chinese))
        assertEquals(listOf("电影院" to "cinema"), find("電影院", WordLanguage.Chinese))
        assertEquals(listOf("行" to "row; line", "行" to "to walk"), find("行", WordLanguage.Chinese))
        // The name comes after the word
        assertEquals(listOf("王" to "king", "王" to "surname Wang"), find("王", WordLanguage.Chinese))
        assertEquals(listOf("cheval" to "horse"), find("Chevaux", WordLanguage.French))
        assertEquals(listOf("manger" to "eat"), find("mangeait", WordLanguage.French))
        assertEquals(listOf("être" to "be", "est" to "east"), find("est", WordLanguage.French))
        assertNull(find("xyz", WordLanguage.French))
        assertNull(find("horse", WordLanguage.English))

        assertEquals(setOf(WordLanguage.Chinese, WordLanguage.French), lookup.languages())
        val line = "中国人的電影院"
        val words = lookup.words(line, null)
        assertEquals(listOf("中国人", "的", "電影院"), words.map { it.span.of(line) })
        assertEquals(listOf("中国人", "中国"), lookup.choices(line, words[0], words).map { it.of(line) })
    }

    @Test
    fun `the dictionary in the language of the app comes first`() {
        val zhFr = source("zh-fr", WordLanguage.Chinese, "fr", false)
        val lookup = lookup(zhFr to "中國 中国 [Zhong1 guo2] /Chine/\n你 你 [ni3] /tu/\n他 他 [ta1] /il/", zhEn to cedict)
        assertEquals("China", lookup.find("中国", WordLanguage.Chinese)?.entries?.first()?.meanings?.first()?.text)
        // What it does not have is in the other one
        assertEquals("il", lookup.find("他", WordLanguage.Chinese)?.entries?.first()?.meanings?.first()?.text)
    }

    @Test
    fun `finds every word of a large file, and none that is not there`() {
        val file = temp.newFile()
        WordFile.Writer(file).use { writer ->
            // Not in order, as in the published ones
            (0 until 5_000).shuffled(java.util.Random(1)).forEach { writer.add(DictionaryEntry("w$it", listOf(Meaning("m$it"))), listOf("f$it")) }
            writer.finish()
        }
        WordFile(file).use { words ->
            assertEquals(5_000, words.entryCount)
            for (i in 0 until 5_000) {
                assertEquals("m$i", words.find("w$i").single().meanings.single().text)
                assertEquals(emptyList(), words.find("f$i"))
                assertEquals("w$i", words.find("f$i", forms = true).single().word)
            }
            listOf("", "a", "w", "w5000", "zzz", "f").forEach { assertFalse(words.has(it), it) }
        }
    }

    @Test
    fun `refuses files that are not whole`() {
        val whole = temp.newFile()
        WordFile.Writer(whole).use { it.add(DictionaryEntry("a", listOf(Meaning("b"))), emptyList()); it.finish() }
        val cut = temp.newFile().apply { writeBytes(whole.readBytes().dropLast(3).toByteArray()) }
        assertFailsWith<IOException> { WordFile(cut) }
        assertFailsWith<IOException> { WordFile(temp.newFile()) }

        fun convert(source: DictionarySource, text: String) = DictionaryStore.convert(source, temp.newFile().apply { writeText(text) }, temp.newFile())
        assertFailsWith<IOException> { convert(frEn, french.dropLast(200)) }
        assertFailsWith<IOException> { convert(frEn, french.replace("5 headwords", "9 headwords")) }
        assertFailsWith<IOException> { convert(zhEn, cedict.lines().take(8).joinToString("\n")) }
        assertFailsWith<IOException> { convert(zhEn, "<html>Not found</html>") }
    }

    @Test
    fun `nothing outside of the xml is read`() {
        val secret = temp.newFile().apply { writeText("secret") }
        val text = french.replace("\"freedict-P5.dtd\">", "\"freedict-P5.dtd\" [<!ENTITY x SYSTEM \"${secret.toURI()}\">]>").replace("<quote>eat</quote>", "<quote>eat&x;</quote>")
        val meanings = ArrayList<String>()
        runCatching { DictionaryFiles.tei(text.byteInputStream()) { entry, _ -> entry.meanings.mapTo(meanings) { it.text } } }
        assertTrue(meanings.none { "secret" in it })
    }

    // Downloading, from this computer

    private var server: HttpServer? = null

    @After
    fun stop() {
        server?.stop(0)
    }

    private fun serve(body: ByteArray, status: Int = 200): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { this.server = it }
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        return "http://127.0.0.1:${server.address.port}/file"
    }

    private fun archive(text: String): ByteArray {
        val packed = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()
        return ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("data/words.txt.gz"))
                zip.write(packed)
            }
        }.toByteArray()
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun DictionaryStore.settled(id: String) = runBlocking {
        withTimeout(20_000) { states.first { it[id].let { state -> state is DictionaryState.Failed || state == null && id in installed.value } } }[id]
    }

    @Test
    fun `downloads, uses and deletes a dictionary`() {
        val body = archive(cedict)
        val source = source("test", WordLanguage.Chinese, "en", false, serve(body), body.size.toLong(), sha256(body), "data/words.txt.gz")
        val dir = temp.newFolder()
        val store = DictionaryStore(dir, listOf(source)) { OkHttpClient() }
        assertEquals(emptySet(), store.installed.value)
        assertNull(store.words("test"))
        store.download(source)
        assertNull(store.settled("test"))
        assertEquals(listOf("test.words"), dir.list()!!.toList())
        assertEquals("hello", store.words("test")!!.find("你好").single().meanings.first().text)
        // Still there the next time
        assertEquals(setOf("test"), DictionaryStore(dir, listOf(source)).installed.value)

        store.delete("test")
        assertEquals(emptyList(), dir.list()!!.toList())
        assertEquals(emptySet(), store.installed.value)
        assertNull(store.words("test"))
    }

    @Test
    fun `a wrong file leaves nothing behind`() {
        val body = archive(cedict)
        val dir = temp.newFolder()
        fun failure(source: DictionarySource): DictionaryState.Reason {
            val store = DictionaryStore(dir, listOf(source)) { OkHttpClient() }
            store.download(source)
            val state = assertIs<DictionaryState.Failed>(store.settled("test"))
            assertEquals(emptyList(), dir.list()!!.toList())
            assertEquals(emptySet(), store.installed.value)
            return state.reason
        }
        val url = serve(body)
        val right = source("test", WordLanguage.Chinese, "en", false, url, body.size.toLong(), sha256(body), "data/words.txt.gz")
        assertEquals(DictionaryState.Reason.WrongFile, failure(right.copy(sha256 = "00")))
        assertEquals(DictionaryState.Reason.WrongFile, failure(right.copy(bytes = right.bytes + 1)))
        assertEquals(DictionaryState.Reason.WrongFile, failure(right.copy(sha256 = null, minEntries = 100)))
        assertEquals(DictionaryState.Reason.WrongFile, failure(right.copy(sha256 = null, bytes = 100_000)))
        server?.stop(0)
        assertEquals(DictionaryState.Reason.NoConnection, failure(right.copy(url = serve(body, 404))))
        server?.stop(0)
        assertEquals(DictionaryState.Reason.NoConnection, failure(right))
    }

    @Test
    fun `what is on offer says where it is from`() {
        assertEquals(DictionarySources.all.size, DictionarySources.all.map { it.id }.toSet().size)
        DictionarySources.all.forEach { source ->
            assertTrue(source.url.startsWith("https://") && source.page.startsWith("https://") && source.licenceUrl.startsWith("https://"), source.id)
            assertTrue(source.licence.startsWith("CC BY-SA"), source.id)
            assertTrue(source.language.code != source.meanings, source.id)
        }
    }
}
