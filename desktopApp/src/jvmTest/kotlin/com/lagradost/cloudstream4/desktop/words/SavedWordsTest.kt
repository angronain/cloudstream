package com.lagradost.cloudstream4.desktop.words

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.data.AppStore
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.LoggedTitle
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.SecretStore
import com.lagradost.cloudstream4.desktop.data.SyncFile
import com.lagradost.cloudstream4.desktop.data.SyncSnapshot
import com.lagradost.cloudstream4.desktop.subtitles.words.Leitner
import com.lagradost.cloudstream4.desktop.subtitles.words.SavedWord
import com.lagradost.cloudstream4.desktop.subtitles.words.SavedWords
import com.lagradost.cloudstream4.desktop.sync.cleaned
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class SavedWordsTest {
    init {
        TestHome.use()
    }

    @get:Rule
    val temp = TemporaryFolder()

    private val title = LoggedTitle("A \"film\"", "https://example.com/a", "Site", TvType.Movie)

    private fun word(word: String, savedAt: Long = 1, language: String = "zh", box: Int = 0, due: Long = 0) =
        SavedWord(word, language, "en", listOf("one", "two"), "wàn", null, "a, $word", word, title, null, savedAt, box, due)

    private fun words(vararg words: SavedWord) = words.associateBy { it.key }

    @Test
    fun `a known word waits twice as long each time, a forgotten one starts over`() {
        var word = word("万")
        val waits = (1..10).map {
            word = Leitner.answered(word, knewIt = true, today = 100, now = 5)
            word.due - 100
        }
        assertEquals(listOf<Long>(1, 2, 4, 8, 16, 32, 64, 128, 128, 128), waits)
        val forgotten = Leitner.answered(word, knewIt = false, today = 200, now = 6)
        assertEquals(0, forgotten.box)
        assertEquals(200, forgotten.due)
        assertEquals(201, Leitner.answered(forgotten, knewIt = true, today = 200, now = 7).due)
    }

    @Test
    fun `asks what is due, longest waiting first`() {
        val all = listOf(word("a", due = 5), word("b", due = 3), word("c", due = 6), word("d", savedAt = 0, due = 5))
        assertEquals(listOf("b", "d", "a"), Leitner.due(all, 5).map { it.word })
    }

    @Test
    fun `the newer side of a word wins, also when it was deleted`() {
        val old = word("万").copy(updatedAt = 10)
        val new = old.copy(box = 3, updatedAt = 20)
        assertEquals(new, SavedWords.merge(words(old), words(new)) { 0 }.values.single())
        assertEquals(new, SavedWords.merge(words(new), words(old)) { 0 }.values.single())
        assertEquals(emptyMap(), SavedWords.merge(words(new), words(old)) { if (it == "word:zh:万") 30 else 0 })
        // Saved again after it was deleted
        assertEquals(new, SavedWords.merge(emptyMap(), words(new)) { 15 }.values.single())
        val both = words(old, word("人"))
        assertSame(both, SavedWords.merge(both, words(old)) { 0 })
    }

    @Test
    fun `the list does not grow forever, the best known go first`() {
        val many = (0 until SavedWords.MAX).associate { word("w$it", savedAt = it.toLong(), box = if (it == 7) 5 else 1).let { word -> word.key to word } }
        val more = SavedWords.add(many, word("new", savedAt = 99_999))
        assertEquals(SavedWords.MAX, more.size)
        assertNull(more["zh:w7"])
    }

    @Test
    fun `the list is searched by word, pinyin and meaning`() {
        val all = listOf(word("电影", 1).copy(reading = "diàn yǐng", traditional = "電影"), word("Été", 2, "fr").copy(reading = null, meanings = listOf("summer")))
        fun found(query: String) = SavedWords.search(all, query).map { it.word }
        assertEquals(listOf("Été", "电影"), found(""))
        listOf("电", "電影", "dianying", "dian y", "diàn").forEach { assertEquals(listOf("电影"), found(it), it) }
        listOf("ete", "Summer").forEach { assertEquals(listOf("Été"), found(it), it) }
        assertEquals(emptyList(), found("xyz"))
    }

    @Test
    fun `writes what anki reads`() {
        val all = listOf(word("万").copy(line = "He said \"万\", twice", traditional = "萬", episode = "S1 E2"), word("b", 2))
        assertEquals(
            """
            #separator:Comma
            #html:false
            #tags column:6
            #columns:Word,Reading,Meaning,Line,Title,Tags
            "万 (萬)","wàn","one; two","He said ""万"", twice","A ""film"" S1 E2","cloudstream zh"
            "b","wàn","one; two","","","cloudstream zh"

            """.trimIndent(),
            // A title that is not for the profile is not in it, nor its line
            SavedWords.csv(all) { it.word == "万" },
        )
    }

    private object NoSecrets : SecretStore {
        override val name = "none"
        override fun get(key: String): String? = null
        override fun set(key: String, value: String) = Unit
        override fun remove(key: String) = Unit
    }

    private fun computer(name: String) = AppStore(File(temp.root, name).apply { mkdirs() }, { NoSecrets }, true, pinRounds = 10)

    @Test
    fun `words stay with their profile, over restarts, computers and backups`() {
        val now = System.currentTimeMillis()
        val home = computer("home")
        val child = home.profiles.create(Profile("", "Child"))
        home.active.saveWord(word("万", now))
        home.data(child.id)!!.saveWord(word("人", now))
        home.data(child.id)!!.updateSettings { it.copy(wordLookup = false) }

        JsonFileStore.flushAll()
        val again = computer("home")
        assertEquals(listOf("万"), again.active.savedWords.value.values.map { it.word })
        assertEquals(words(word("人", now)), again.data(child.id)!!.savedWords.value)
        assertEquals(true, again.active.settings.value.wordLookup)
        assertEquals(false, again.data(child.id)!!.settings.value.wordLookup)

        val other = computer("other")
        val file = File(temp.root, "sync.json").also { again.syncFile("home").write(it) }
        other.merge(SyncFile.read(file))
        assertEquals(listOf("万"), other.active.savedWords.value.values.map { it.word })
        assertEquals(listOf("人"), other.data(child.id)!!.savedWords.value.values.map { it.word })

        // Deleted there, it goes here too
        Thread.sleep(5)
        other.active.removeWord("zh:万")
        again.merge(other.syncFile("other"))
        assertEquals(emptyMap(), again.active.savedWords.value)

        val backup = File(temp.root, "backup.json").also { again.exportBackup(it) }
        val restored = computer("restored")
        restored.restoreBackup(backup)
        assertEquals(listOf("人"), restored.data(child.id)!!.savedWords.value.values.map { it.word })
    }

    @Test
    fun `addresses with a password do not leave the computer`() {
        val unclean = word("万").copy(title = title.copy(url = "https://user:hunter2@test/a"))
        val clean = word("人").copy(title = title.copy(posterUrl = "https://user:hunter2@test/b"))
        val file = SyncFile(SyncSnapshot("a", "a", 5, savedWords = words(unclean, clean))).cleaned()
        assertNull(file.main.savedWords.getValue("zh:万").title)
        assertEquals(title, file.main.savedWords.getValue("zh:人").title)
        assertEquals(false, "hunter2" in file.toJson().toString())
    }
}
