package com.lagradost.cloudstream4.desktop.data

/** Finds an episode among the files of a season pack, whose names follow no standard */
object SubtitleZip {
    /** What a path says about the episode. [explicit] ones are named as such, [numbers] may be anything */
    private class Numbering(val season: Int?, val explicit: Set<Int>, val numbers: List<Int>, val certain: Int?)

    private val seasonAndEpisode = Regex("""(?i)(?<![\p{L}\d])s(\d{1,4})[\s._-]*ep?[\s._-]*(\d{1,4})(?!\d)""")
    private val nextEpisode = Regex("""(?i)^([\s._]*-?[\s._]*)ep?(\d{1,4})(?!\d)""")
    private val lastOfRange = Regex("""^-(\d{1,3})(?![\d\p{L}])""")
    private val crossed = Regex("""(?i)(?<![\p{L}\d])(\d{1,2})x(\d{1,3})(?!\d)""")
    /** "[1.02] Diversity Day", not the 5.1 of the sound */
    private val dotted = Regex("""[\[(](\d{1,2})\.(\d{2})[\])]|^(\d{1,2})\.(\d{2})(?=[\s_-])""")
    // The accent is a character of its own in names zipped on a Mac
    private val episodeOnly = Regex("""(?i)(?<!\p{L})(?:(?:[eé]\u0301?pisode|ep)[\s._#-]*|e)(\d{1,4})(?!\d)|第\s*(\d{1,4})\s*[集话話回]""")
    private val seasonOnly = Regex(
        """(?i)(?<![\p{L}\d])(?:season|saison|series|temporada|staffel)[\s._-]*(\d{1,2})(?!\d)|(?<![\p{L}\d'’])s(\d{1,2})(?!\d)|(?<!\d)(\d{1,2})(?:st|nd|rd|th)[\s._-]+season|第\s*(\d{1,2})\s*季""",
    )
    private val noise = Regex(
        """(?i)\d{3,4}x\d{3,4}|(?<!\d)\d{3,4}[pi](?![a-z])|[xh][ ._]?26[45]|(?<!\d)\d{1,2}[ ._-]?bits?|""" +
            """(?:ddp?|e?ac3|aac|dts|truehd|flac|opus)[ ._-]?\d(?:[ ._]\d)?|(?<!\d)[257]\.1(?!\d)|\d{2}[.,]\d+ ?fps|""" +
            """\[[0-9a-f]{8}]|(?<!\d)(?:19|20)\d{2}(?!\d)|(?<=\d)v\d(?!\d)|mp[34]|(?<!\d)4k""",
    )
    private val number = Regex("""(?<![\p{L}\d]|\d\.)\d{1,4}(?![\p{L}\d]|\.\d)""")
    /** " - 05" in "Show 2 - 05 [Group]", or the 05 "05 - Pilot" starts with */
    private val afterDash = Regex("""[\s_]-[\s_]*(\d{1,4})(?=\s*$|[\s_]*(?:[-\[(]|\.(?!\d)))""")
    private val leading = Regex("""^\s*(\d{1,4})(?![\p{L}\d]|\.\d)""")

    private val forced = Regex("""(?i)(?<![a-z])(?:forced|signs|songs)(?![a-z])""")
    private val hearingImpaired = Regex("""(?i)(?<![a-z])(?:sdh|hi|cc)(?![a-z])""")

    private fun MatchResult.number(): Int = groupValues.drop(1).first { it.isNotEmpty() }.toInt()

    /** The season and episodes [name] states together, S01E01, S01E01E02, S01E01-03, 1x01 */
    private fun stated(name: String): Pair<Int, Set<Int>>? {
        val match = seasonAndEpisode.find(name) ?: crossed.findAll(name).firstOrNull { it.groupValues[2] !in setOf("264", "265") }
            ?: dotted.find(name) ?: return null
        val (season, first) = match.groupValues.drop(1).filter { it.isNotEmpty() }.map { it.toInt() }
        val episodes = sortedSetOf(first)
        var rest = name.substring(match.range.last + 1)
        while (true) {
            val next = nextEpisode.find(rest) ?: break
            val episode = next.groupValues[2].toInt()
            if ('-' in next.groupValues[1] && episode in episodes.last()..episodes.last() + 30) episodes += episodes.last()..episode else episodes += episode
            rest = rest.substring(next.range.last + 1)
        }
        // Only a short range, "S01E01-720" is not one
        lastOfRange.find(rest)?.groupValues?.get(1)?.toInt()?.takeIf { it in first + 1..first + 4 }?.let { episodes += first..it }
        return season to episodes
    }

    private fun numbering(path: String): Numbering {
        val folders = path.split('/').dropLast(1).asReversed()
        val name = path.substringAfterLast('/').substringBeforeLast('.')
        // An episode can have a folder of its own, "S01E05/English.srt"
        (listOf(name) + folders).firstNotNullOfOrNull(::stated)?.let { (season, episodes) -> return Numbering(season, episodes, emptyList(), null) }

        val inName = seasonOnly.find(name)
        val season = (inName ?: folders.firstNotNullOfOrNull { seasonOnly.find(it) })?.number()
        val rest = (if (inName == null) name else name.removeRange(inName.range)).replace(noise, " ")
        val explicit = episodeOnly.find(rest) ?: folders.firstNotNullOfOrNull { episodeOnly.find(it) }
        if (explicit != null) return Numbering(season, setOf(explicit.number()), emptyList(), null)
        val certain = afterDash.find(rest) ?: leading.find(rest)
        return Numbering(season, emptySet(), number.findAll(rest).map { it.value.toInt() }.toList(), certain?.number())
    }

    /** How sure it is that a file is the episode, lower is better, null when it is not */
    private fun rank(file: Numbering, numbers: List<Int>, season: Int?, episode: Int): Int? {
        if (season != null && file.season != null && file.season != season) return null
        if (file.explicit.isNotEmpty()) {
            if (episode !in file.explicit) return null
            return (if (file.explicit.size == 1) 0 else 1) + if (season != null && file.season == null) 2 else 0
        }
        return when {
            file.certain == episode && episode in numbers -> 4
            // The numbers of a name that has a clear one are part of the title
            file.certain == null && episode in numbers -> 5
            // 105 for season 1 episode 5
            season != null && season > 0 && episode < 100 && season * 100 + episode in numbers -> 6
            else -> null
        }
    }

    /**
     * The index in [names] (paths in the zip) of the subtitle for [episode], or of the main one when it is null.
     * Null when the episode is not there: the file of another one is worse than none.
     */
    fun pick(names: List<String>, sizes: List<Int>, season: Int?, episode: Int?): Int? {
        // Macs add a hidden file with the same name for each one
        val files = names.indices.filter { !names[it].startsWith("__MACOSX") && !names[it].substringAfterLast('/').startsWith(".") }
        val best = compareBy<Int>({ forced.containsMatchIn(names[it]) }, { hearingImpaired.containsMatchIn(names[it]) }, { -sizes[it] })
        if (episode == null) return files.minWithOrNull(compareBy<Int> { forced.containsMatchIn(names[it]) }.thenBy { -sizes[it] })

        val numberings = files.associateWith { numbering(names[it]) }
        // A number every file has is part of the show's name, unless some have no other
        val unnamed = numberings.values.filter { it.explicit.isEmpty() }
        val common = unnamed.map { it.numbers.toSet() }.reduceOrNull { a, b -> a intersect b }.orEmpty()
            .takeIf { common -> unnamed.size > 1 && unnamed.all { file -> file.numbers.any { it !in common } } }.orEmpty()
        val ranks = numberings.mapValues { (_, file) -> rank(file, file.numbers.filter { it !in common }, season, episode) }
        files.filter { ranks[it] != null }.minWithOrNull(compareBy<Int> { ranks.getValue(it)!! }.then(best))?.let { return it }

        // A file on its own is the episode that was asked for, unless its name says otherwise
        return files.singleOrNull()?.takeIf { index ->
            val file = numberings.getValue(index)
            file.explicit.isEmpty() && (season == null || file.season == null || file.season == season)
        }
    }
}
