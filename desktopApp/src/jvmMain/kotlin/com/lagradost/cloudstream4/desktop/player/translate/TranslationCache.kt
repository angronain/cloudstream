package com.lagradost.cloudstream4.desktop.player.translate

import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppDirs
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Translations that were made, by what the subtitle says: another link to the same file, or the file moved to fit the
 * video, finds them again. Also the ones that are not finished, so watching on tomorrow goes on where it stopped.
 */
internal class TranslationCache(private val dir: File, private val maxBytes: Long = MAX_BYTES) {
    /** Answers by the number of the sentence. An empty one could not be translated, the original is shown for it. */
    private data class Kept(val sentences: Int = 0, val answers: Map<Int, String> = emptyMap())

    private fun file(key: String) = File(dir, "$key.json.gz")

    fun read(key: String, sentences: Int): Map<Int, String> {
        val file = file(key)
        if (!file.isFile) return emptyMap()
        return try {
            val kept = GZIPInputStream(file.inputStream().buffered()).use { mapper.readValue<Kept>(it.readBytes().toString(Charsets.UTF_8)) }
            // The oldest are deleted first, this one was just used
            file.setLastModified(System.currentTimeMillis())
            if (kept.sentences == sentences) kept.answers.filterKeys { it in 0 until sentences } else emptyMap()
        } catch (t: Exception) {
            logError(t)
            file.delete()
            emptyMap()
        }
    }

    @Synchronized
    fun write(key: String, sentences: Int, answers: Map<Int, String>) {
        if (answers.isEmpty()) return
        try {
            dir.mkdirs()
            val temp = File.createTempFile("translation", ".tmp", dir)
            GZIPOutputStream(temp.outputStream()).use { it.write(mapper.writeValueAsBytes(Kept(sentences, answers))) }
            Files.move(temp.toPath(), file(key).toPath(), StandardCopyOption.REPLACE_EXISTING)
            trim()
        } catch (t: Exception) {
            logError(t)
        }
    }

    private fun trim() {
        // Left by an app that ended while it wrote
        dir.listFiles { file -> file.name.endsWith(".tmp") && file.lastModified() < System.currentTimeMillis() - 60_000 }.orEmpty().forEach { it.delete() }
        var room = maxBytes
        dir.listFiles { file -> file.name.endsWith(".json.gz") }.orEmpty().sortedByDescending { it.lastModified() }.forEach { file ->
            room -= file.length()
            if (room < 0) file.delete()
        }
    }

    fun clear() {
        dir.listFiles().orEmpty().forEach { it.delete() }
    }

    companion object {
        /** A film takes about 50 KB, so this is many hundred of them */
        private const val MAX_BYTES = 40L * 1024 * 1024

        val ofApp: TranslationCache by lazy { TranslationCache(File(AppDirs.cacheDir, "translations")) }

        fun key(sentences: List<String>, target: TargetLanguage, model: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update("$model ${TranslationPrompt.VERSION} ${target.code}\n".toByteArray())
            sentences.forEach { digest.update("$it\n".toByteArray()) }
            return digest.digest().take(20).joinToString("") { "%02x".format(it) }
        }
    }
}
