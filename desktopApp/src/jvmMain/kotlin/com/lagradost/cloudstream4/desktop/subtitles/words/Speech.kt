package com.lagradost.cloudstream4.desktop.subtitles.words

import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Says a word with a voice that is on this computer. Only macOS has a command for that which needs nothing else */
object Speech {
    /** "Thomas              fr_FR    # Bonjour !", some names have a language in brackets */
    private val voiceLine = Regex("""^(.+?)\s+([a-z]{2,3})_([A-Z0-9]{2,3})\s+#""")
    private val regions = mapOf(WordLanguage.Chinese to "CN", WordLanguage.English to "US", WordLanguage.French to "FR")

    /** Voices made as a joke or an effect are in English, one of the plain ones is picked where there is one */
    private val plain = setOf("Samantha", "Alex", "Daniel", "Thomas", "Amélie", "Tingting", "Ting-Ting")

    internal fun voices(list: String): Map<WordLanguage, String> = list.lines().mapNotNull { voiceLine.find(it)?.destructured }
        .mapNotNull { (name, language, region) -> WordLanguage.of(language)?.let { Triple(it, region, name) } }
        .groupBy { it.first }
        .mapValues { (language, found) -> found.sortedWith(compareBy({ it.third.substringBefore(" (") !in plain }, { it.second != regions[language] })).first().third }

    private val voices: Map<WordLanguage, String> by lazy {
        if (AppDirs.os != OperatingSystem.MacOS) emptyMap() else runCatching {
            val process = ProcessBuilder("/usr/bin/say", "-v", "?").redirectErrorStream(true).start()
            process.outputStream.close()
            voices(process.inputStream.bufferedReader().readText().also { process.waitFor(5, TimeUnit.SECONDS) })
        }.getOrDefault(emptyMap())
    }

    suspend fun canSay(language: WordLanguage): Boolean = withContext(Dispatchers.IO) { language in voices }

    @Volatile
    private var speaking: Process? = null

    suspend fun say(text: String, language: WordLanguage) = withContext(Dispatchers.IO) {
        val voice = voices[language] ?: return@withContext
        runCatching {
            speaking?.destroy()
            // Read from its input, so no word is taken for an option
            speaking = ProcessBuilder("/usr/bin/say", "-v", voice).redirectErrorStream(true).start().also { process -> process.outputStream.use { it.write(text.toByteArray()) } }
        }
        Unit
    }
}
