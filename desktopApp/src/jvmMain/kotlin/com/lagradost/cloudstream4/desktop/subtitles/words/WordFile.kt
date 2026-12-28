package com.lagradost.cloudstream4.desktop.subtitles.words

import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * A dictionary the way the app keeps it. The words are sorted in blocks, and only the first word of each block is in
 * memory: that is less than a megabyte for the largest dictionary, and finding a word reads a few kilobytes.
 *
 * The file is: [START], the entries, the blocks of words with where their entries are, the list of blocks, and at the very
 * end where that list is. A file that was not written to its end is refused.
 */
class WordFile(val file: File) : Closeable {
    private val access = RandomAccessFile(file, "r")
    private val firstWords: Array<String>
    private val blockAt: IntArray
    val entryCount: Int

    init {
        try {
            val length = access.length()
            if (length < START.length + END_BYTES) throw IOException("${file.name} is no dictionary")
            fun textAt(at: Long, size: Int) = String(ByteArray(size).also { access.seek(at); access.readFully(it) }, Charsets.US_ASCII)
            if (textAt(0, START.length) != START || textAt(length - END.length, END.length) != END) throw IOException("${file.name} is no dictionary")
            access.seek(length - END_BYTES)
            val listAt = access.readInt()
            val blocks = access.readInt()
            entryCount = access.readInt()
            val list = ByteArray((length - END_BYTES - listAt).toInt()).also { access.seek(listAt.toLong()); access.readFully(it) }
            val input = DataInputStream(ByteArrayInputStream(list))
            blockAt = IntArray(blocks + 1)
            firstWords = Array(blocks) { i ->
                blockAt[i] = input.readInt()
                input.readUTF()
            }
            blockAt[blocks] = listAt
        } catch (e: Exception) {
            access.close()
            throw e as? IOException ?: IOException(e)
        }
    }

    /** Where the entries of a word are, those it is only another form of are below zero */
    private val recent = object : LinkedHashMap<Int, Map<String, IntArray>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Int, Map<String, IntArray>>) = size > 48
    }

    private fun entriesAt(key: String): IntArray? {
        var low = 0
        var high = firstWords.size
        while (low < high) {
            val middle = (low + high) / 2
            if (firstWords[middle] <= key) low = middle + 1 else high = middle
        }
        val block = low - 1
        if (block < 0) return null
        return recent.getOrPut(block) {
            val bytes = ByteArray(blockAt[block + 1] - blockAt[block])
            access.seek(blockAt[block].toLong())
            access.readFully(bytes)
            val input = DataInputStream(ByteArrayInputStream(bytes))
            val words = HashMap<String, IntArray>()
            while (input.available() > 0) words[input.readUTF()] = IntArray(input.readUnsignedByte()) { input.readInt() }
            words
        }[key]
    }

    /** If [key] is a word here, or a form of one */
    @Synchronized
    fun has(key: String): Boolean = entriesAt(key) != null

    /** The entries of [key], and with [forms] those it is a form of */
    @Synchronized
    fun find(key: String, forms: Boolean = false): List<DictionaryEntry> =
        entriesAt(key).orEmpty().filter { it > 0 || forms }.map { entry(if (it > 0) it else -it) }

    private fun IntArray?.orEmpty() = this ?: IntArray(0)

    private fun entry(at: Int): DictionaryEntry {
        access.seek(at.toLong())
        val bytes = ByteArray(access.readInt()).also { access.readFully(it) }
        val input = DataInputStream(ByteArrayInputStream(bytes))
        fun text() = input.readUTF().ifEmpty { null }
        val word = input.readUTF()
        val traditional = text()
        val reading = text()
        val kind = text()
        val gender = text()
        return DictionaryEntry(word, List(input.readUnsignedByte()) { Meaning(input.readUTF(), text()) }, reading, traditional, kind, gender)
    }

    @Synchronized
    override fun close() = access.close()

    /** Writes a dictionary into [file], which is only complete after [finish] */
    class Writer(file: File) : Closeable {
        private val out = DataOutputStream(BufferedOutputStream(file.outputStream(), 1 shl 16))
        /** Sorted at the end. Numbers next to the words, a hundred thousand objects would take several times as much */
        private val words = ArrayList<String>()
        private var places = IntArray(1 shl 16)
        private var entries = 0

        init {
            out.writeBytes(START)
        }

        private fun put(word: String, at: Int) {
            val key = WordText.key(word)
            if (key.isEmpty() || key.length > MAX_WORD) return
            if (words.size == places.size) places = places.copyOf(places.size * 2)
            places[words.size] = at
            words += key
        }

        fun add(entry: DictionaryEntry, forms: List<String>) {
            val at = out.size()
            val bytes = java.io.ByteArrayOutputStream()
            DataOutputStream(bytes).run {
                fun text(text: String?) = writeUTF(text.orEmpty().let { if (it.length > MAX_TEXT) it.take(MAX_TEXT) + "…" else it })
                text(entry.word)
                text(entry.traditional)
                text(entry.reading)
                text(entry.kind)
                text(entry.gender)
                val meanings = entry.meanings.take(MAX_MEANINGS)
                writeByte(meanings.size)
                meanings.forEach { text(it.text); text(it.note) }
            }
            out.writeInt(bytes.size())
            bytes.writeTo(out)
            entries++
            put(entry.word, at)
            entry.traditional?.let { put(it, at) }
            val own = WordText.key(entry.word)
            forms.mapTo(LinkedHashSet()) { WordText.key(it) }.forEach { if (it != own) put(it, -at) }
        }

        fun finish() {
            // Stable, so the entries of a word stay in the order of the dictionary
            val order = words.indices.sortedWith { a, b -> words[a].compareTo(words[b]) }
            val list = ArrayList<Pair<Int, String>>()
            var i = 0
            var inBlock = 0
            while (i < order.size) {
                val word = words[order[i]]
                if (inBlock == 0) list += out.size() to word
                var end = i
                while (end < order.size && words[order[end]] == word) end++
                // Its own entries before those it is a form of
                val at = (i until end).map { places[order[it]] }.sortedBy { it < 0 }.take(MAX_ENTRIES)
                out.writeUTF(word)
                out.writeByte(at.size)
                at.forEach(out::writeInt)
                inBlock = (inBlock + 1) % BLOCK
                i = end
            }
            val listAt = out.size()
            list.forEach { (at, word) -> out.writeInt(at); out.writeUTF(word) }
            // DataOutputStream stops counting at two gigabytes
            if (listAt == Int.MAX_VALUE) throw IOException("too large")
            out.writeInt(listAt)
            out.writeInt(list.size)
            out.writeInt(entries)
            out.writeBytes(END)
            out.flush()
        }

        override fun close() = out.close()
    }

    companion object {
        /** The number goes up when the file or what is taken from the published ones changes */
        private const val START = "CSWORDS1"
        private const val END = "DONE"
        private const val END_BYTES = 3 * 4 + 4
        private const val BLOCK = 64
        private const val MAX_WORD = 80
        private const val MAX_ENTRIES = 12
        private const val MAX_MEANINGS = 12
        private const val MAX_TEXT = 300
    }
}
