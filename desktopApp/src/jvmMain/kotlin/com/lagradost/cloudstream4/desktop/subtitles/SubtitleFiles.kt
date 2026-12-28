package com.lagradost.cloudstream4.desktop.subtitles

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.subtitleText
import com.lagradost.cloudstream4.desktop.player.SubtitleLanguage
import java.io.File

/** The language this is labelled with, as a hint for [SubtitleEncoding]. Also ones the app has no subtitles in. */
internal fun SubtitleFile.languageHint(): String? =
    SubtitleLanguage.codeOf(lang, langTag) ?: SubtitleEncoding.languages.firstOrNull { SubtitleLanguage.matches(it, lang) }

/** Subtitle files that are on this computer already */
internal object SubtitleFiles {
    private val extensions = setOf("srt", "vtt", "ass", "ssa")

    /** Longer than any subtitle, the text of a whole film is a tenth of a megabyte */
    private const val MOST_BYTES = 30L shl 20

    /** VLC takes everything for UTF-8 or Western text, so it gets other files as a copy, as does all that reads them after it */
    fun isReadByAll(file: File, language: String?): Boolean =
        file.length() > MOST_BYTES || SubtitleEncoding.of(file.readBytes(), language) == Charsets.UTF_8

    /** [file], or a copy of it in UTF-8 when it is in another encoding */
    fun readable(file: File, language: String?): File {
        if (isReadByAll(file, language)) return file
        val bytes = file.readBytes()
        AppLog.log("Subtitles: a file in ${SubtitleEncoding.of(bytes, language).name()}")
        val dir = File(AppDirs.cacheDir, "subtitles").also { it.mkdirs() }
        return File(dir, "own-${Integer.toHexString(file.path.hashCode())}.${file.extension.lowercase()}").apply { writeText(subtitleText(bytes, language)) }
    }

    /** What someone put next to a downloaded [video], named like it, with what the name says after that. VLC finds these by itself too. */
    fun nextTo(video: File): List<Pair<String, File>> = video.parentFile?.listFiles().orEmpty()
        .filter { it.isFile && it.extension.lowercase() in extensions && it.name.startsWith("${video.nameWithoutExtension}.") }
        .sortedBy { it.name }
        .map { file -> file.nameWithoutExtension.removePrefix(video.nameWithoutExtension).trim('.').ifEmpty { file.name } to file }
}
