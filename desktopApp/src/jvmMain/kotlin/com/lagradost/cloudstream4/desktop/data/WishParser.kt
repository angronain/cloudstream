package com.lagradost.cloudstream4.desktop.data

import java.text.Normalizer

/**
 * Reads wishes like "a short funny film from the 90s", "un thriller pas trop long" or "像《盗梦空间》一样的科幻片", with the word lists of
 * [WishWords] and nothing else. What it does not know ends up in [Wish.words], it never makes a guess.
 */
object WishParser {
    /** A word, a number, a sign or a Chinese character. [plain] is without capitals and accents */
    data class Token(val text: String, val plain: String, val start: Int) {
        val number: Int? get() = plain.toIntOrNull()
    }

    // Chinese is read one character at a time, there are no spaces to go by
    private val pattern = Regex("""\p{IsHan}|\d+|[\p{L}\p{M}&&[^\p{IsHan}]]+|[^\s\p{L}\p{M}\d'’\-]""")

    internal fun tokens(text: String): List<Token> = pattern.findAll(text).map { match ->
        Token(match.value, Normalizer.normalize(match.value.lowercase(), Normalizer.Form.NFD).replace(Regex("""\p{Mn}+"""), "").replace("œ", "oe"), match.range.first)
    }.toList()

    private fun isHan(token: Token) = token.text.first().let { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }

    fun parse(text: String, thisYear: Int): Wish = Reader(text, tokens(text), thisYear).read()

    private val endings = setOf(",", ".", ";", "!", "?", "，", "。", "；", "！", "？", ":", "：")

    private class Reader(val text: String, val tokens: List<Token>, val thisYear: Int) {
        var at = 0
        var wish = Wish()
        var negated = false
        /** The word that says so */
        var negatedAt = 0
        /** What was just read was not wanted, and "or" goes on with that. After "without" so does "and" */
        var wasNegated = false
        var without = false
        val unknown = ArrayList<Token>()

        fun plain(index: Int): String? = tokens.getOrNull(index)?.plain

        fun read(): Wish {
            while (at < tokens.size) {
                if (tokens[at].text in endings) {
                    flush()
                    end()
                    at++
                    continue
                }
                if (example() || time() || years() || word()) continue
                unknown += tokens[at++]
            }
            flush()
            return wish
        }

        fun end() {
            negated = false
            wasNegated = false
            without = false
        }

        private val movies = setOf("film", "films", "movie", "movies")
        /** 片 is a movie, but not in the words for a cartoon and a documentary */
        private val anyKind = setOf("动画片", "纪录片", "记录片")

        fun add(words: List<String>, means: WishWords.Means) {
            val change = if (!negated) means.wish(thisYear) else means.without?.invoke(thisYear)
            wish += change ?: Wish(ignored = listOf(text.substring(tokens[negatedAt].start, tokens[at - 1].let { it.start + it.text.length })))
            if (!negated && change?.movie == null && (words.any(movies::contains) || words.last() == "片" && words.joinToString("") !in anyKind)) wish += Wish(movie = true)
            wasNegated = negated
            negated = false
        }

        /** Words nobody knows that follow each other are most likely one thing, like "bounty hunters" */
        fun flush() {
            if (unknown.isEmpty()) return
            val from = unknown.first().start
            val to = unknown.last().let { it.start + it.text.length }
            val phrase = text.substring(from, to).trim()
            // Single letters and signs are left over from something else
            if (phrase.any(Char::isLetterOrDigit) && (phrase.length > 1 || isHan(unknown.first()))) {
                // Looked up it would find just what was not wanted
                wish += if (negated) Wish(ignored = listOf(text.substring(tokens[negatedAt].start, to))) else Wish(words = listOf(phrase))
                wasNegated = negated
            }
            unknown.clear()
            negated = false
        }

        fun word(): Boolean {
            val (words, meaning) = longest(at) ?: return false
            // The rest of an unknown Chinese word can look like a word of its own
            if (meaning == WishWords.Filler && unknown.isNotEmpty() && isHan(tokens[at]) && words.size == 1 && words[0] !in setOf("的", "了")) {
                unknown += tokens[at++]
                return true
            }
            flush()
            if (meaning == WishWords.Not || meaning == WishWords.Without || !negated) negatedAt = at
            at += words.size
            when (meaning) {
                is WishWords.Means -> add(words, meaning)
                WishWords.Not -> negated = true
                WishWords.Without -> { negated = true; without = true }
                WishWords.Or -> if (wasNegated) negated = true
                WishWords.And -> if (wasNegated && without) negated = true else end()
                WishWords.But -> end()
                WishWords.Filler, WishWords.Like -> Unit
            }
            return true
        }

        fun longest(index: Int): Pair<List<String>, WishWords.Meaning>? =
            WishWords.byStart[plain(index)]?.firstOrNull { (words, _) -> words.indices.all { plain(index + it) == words[it] } }

        // "like NAME"

        fun example(): Boolean {
            val (words, meaning) = longest(at) ?: return false
            val rest = at + words.size
            if (meaning == WishWords.And && words.size == 1 && words[0] in setOf("和", "跟")) {
                // Only 和《活着》一样 is a comparison
                if ((rest until tokens.size).none { isSame(it) }) return false
            } else if (meaning != WishWords.Like) return false
            if (negated || rest >= tokens.size) return false
            val (name, next) = name(rest) ?: return false
            flush()
            wish += Wish(like = name)
            at = next
            return true
        }

        private val same = listOf("一样", "那样", "这样", "差不多", "类似", "那种", "这种", "之类")

        /** The length of 一样 and the like at [index], 0 when there is none */
        fun same(index: Int): Int = same.firstOrNull { word -> word.indices.all { word[it].toString() == plain(index + it) } }?.length ?: 0
        fun isSame(index: Int) = same(index) > 0

        /** The name that starts at [from] and where it ends, null when it is not a name, as in "something like a comedy" */
        fun name(from: Int): Pair<String, Int>? {
            val quotes = mapOf("《" to "》", "\"" to "\"", "“" to "”", "«" to "»", "「" to "」")
            quotes[tokens[from].text]?.let { close ->
                val end = (from + 1 until tokens.size).firstOrNull { tokens[it].text == close } ?: tokens.size
                if (end > from + 1) {
                    var next = end + 1
                    while (isSame(next)) next += same(next)
                    return textOf(from + 1, end) to next
                }
            }
            val end = if (isHan(tokens[from])) endOfChinese(from) else endOfName(from)
            if (end <= from) return null
            val part = tokens.subList(from, end)
            if (part.first().plain in articles && Reader(text, part, thisYear).read().let { it.words.isEmpty() && !it.copy(like = null).isEmpty }) return null
            // "like that", "comme ca"
            if (part.all { it.plain in nothing }) return null
            var next = end
            while (isSame(next)) next += same(next)
            return textOf(from, end) to next
        }

        private val articles = setOf("a", "an", "some", "un", "une", "des")
        private val nothing = setOf("that", "this", "it", "those", "ca", "cela", "celui", "la")
        /** What can start a further wish after a name: "like Alien from the 80s", "comme Amélie mais triste" */
        private val connectors = setOf("from", "of", "in", "under", "less", "not", "without", "more", "before", "after", "since", "but", "or", "mais", "des", "de", "du", "moins", "pas", "sans", "plus", "avant", "apres", "depuis", "en", "et", "and")

        fun textOf(from: Int, to: Int) = tokens[to - 1].let { text.substring(tokens[from].start, it.start + it.text.length) }.trim()

        fun endOfName(from: Int): Int {
            var end = (from until tokens.size).firstOrNull { tokens[it].text in setOf(",", ";", "!", "?", "，", "。") } ?: tokens.size
            if (end == tokens.size && tokens[end - 1].text == ".") end--
            for (index in from + 1 until end) {
                val word = plain(index)
                if (word !in connectors) continue
                if (word == "but" || word == "mais") return index
                val rest = Reader(text, tokens.subList(index, end), thisYear).read()
                val isClear = rest.years != null || rest.minutes != null || rest.length != null ||
                    word in setOf("not", "without", "pas", "sans") && (rest.withoutMoods + rest.withoutGenres + rest.withoutTopics).isNotEmpty()
                if (isClear && rest.words.isEmpty() && rest.like == null) return index
            }
            return end
        }

        /** Up to 一样 and the like, or to what is wanted: 像盗梦空间的电影 */
        fun endOfChinese(from: Int): Int {
            val end = (from until tokens.size).firstOrNull { tokens[it].text in endings } ?: tokens.size
            (from + 1 until end).firstOrNull { isSame(it) }?.let { return it }
            for (index in from + 1 until end) {
                if (plain(index) != "的") continue
                val rest = Reader(text, tokens.subList(index + 1, end), thisYear).read()
                if (rest.words.isEmpty() && !rest.isEmpty) return index
            }
            return if (plain(end - 1) == "的") end - 1 else end
        }

        // Numbers

        private val numbers = mapOf(
            "one" to 1, "two" to 2, "three" to 3, "four" to 4, "an" to 1, "a" to 1, "un" to 1, "une" to 1, "deux" to 2, "trois" to 3, "quatre" to 4,
            "一" to 1, "两" to 2, "二" to 2, "三" to 3, "四" to 4,
        )
        private val hours = setOf("h", "hour", "hours", "hr", "hrs", "heure", "heures")
        private val minutes = setOf("min", "mins", "mn", "minute", "minutes")

        fun isAt(index: Int, words: String): Boolean = words.split(" ").withIndex().all { (i, word) -> plain(index + i) == word }

        /** The first of [phrases] at [index], its length in words */
        fun match(index: Int, phrases: List<String>): Int? = phrases.firstOrNull { isAt(index, it) }?.split(" ")?.size

        /** A length of time at [index] in minutes, and where it ends */
        fun duration(index: Int): Pair<Int, Int>? {
            var next = index
            val number = tokens.getOrNull(index)?.number ?: numbers[plain(index)] ?: (if (plain(index) == "半") 0 else return null)
            if (plain(index) != "半") next++
            // 一个半小时, 两小时
            if (plain(next) == "个") next++
            var extra = 0
            if (plain(next) == "半") { extra = 30; next++ }
            else match(next, listOf("and a half", "et demie", "et demi"))?.let { extra = 30; next += it }
            if (plain(next) in hours || isAt(next, "小 时") || isAt(next, "钟 头")) {
                next += if (plain(next) in hours) 1 else 2
                match(next, listOf("and a half", "et demie", "et demi", "半"))?.let { extra = 30; next += it }
                // 1h30, 1 h 30 min
                val more = tokens.getOrNull(next)?.number
                if (extra == 0 && more != null && more < 60) {
                    extra = more
                    next++
                    if (plain(next) in minutes) next++
                    else if (isAt(next, "分 钟")) next += 2 else if (plain(next) == "分") next++
                }
                return number * 60 + extra to next
            }
            if (extra == 30 && number == 0) return null
            if (number < 5) return null
            if (plain(next) in minutes) return number to next + 1
            if (isAt(next, "分 钟")) return number to next + 2
            return null
        }

        private val most = listOf(
            "no more than", "not more than", "no longer than", "not longer than", "less than", "shorter than", "at most", "up to", "under", "below", "within", "max", "maximum",
            "pas plus de", "moins de", "moins d", "au plus", "au maximum", "maximum de", "en moins de", "不 超 过", "不 到", "少 于", "低 于", "最 多", "小 于",
        )
        private val least = listOf("more than", "longer than", "at least", "over", "above", "min", "minimum", "plus de", "plus d", "au moins", "au minimum", "超 过", "至 少", "多 于", "大 于", "最 少")
        private val mostAfter = listOf("or less", "or shorter", "max", "maximum", "at most", "ou moins", "maxi", "au plus", "以 内", "之 内", "以 下", "内")
        private val leastAfter = listOf("or more", "or longer", "minimum", "at least", "ou plus", "au moins", "以 上")

        fun time(): Boolean {
            val before = match(at, most)
            val after = if (before == null) match(at, least) else null
            val (length, end) = duration(at + (before ?: after ?: 0)) ?: return false
            val afterMost = match(end, mostAfter)
            val afterLeast = if (afterMost == null) match(end, leastAfter) else null
            var isMost = before != null || afterMost != null
            var isLeast = after != null || afterLeast != null
            // "not over two hours"
            if (negated && (isMost || isLeast)) isMost = !isMost.also { isLeast = it }
            flush()
            wish += Wish(minutes = if (isMost) Wish.atMost(length) else if (isLeast) Wish.atLeast(length) else maxOf(1, length - 15)..length + 15)
            at = end + (afterMost ?: afterLeast ?: 0)
            if (isAt(at, "long")) at++
            wasNegated = false
            negated = false
            return true
        }

        private val decades = mapOf(
            "twenties" to 20, "thirties" to 30, "forties" to 40, "fifties" to 50, "sixties" to 60, "seventies" to 70, "eighties" to 80, "nineties" to 90,
            "vingt" to 20, "trente" to 30, "quarante" to 40, "cinquante" to 50, "soixante" to 60, "soixante dix" to 70, "quatre vingt" to 80, "quatre vingts" to 80,
            "quatre vingt dix" to 90, "五 十" to 50, "六 十" to 60, "七 十" to 70, "八 十" to 80, "九 十" to 90,
        ).entries.sortedByDescending { it.key.length }

        /** 90 is the nineties and 10 the 2010s */
        fun century(decade: Int) = if (decade >= 100) decade else if (decade in 30..99) 1900 + decade else 2000 + decade

        /** A year or a decade at [index], and where it ends */
        fun period(index: Int): Pair<IntRange, Int>? {
            var next = index
            if (plain(next) == "the" || plain(next) == "les" || plain(next) == "early" || plain(next) == "late") next++
            val isFrench = plain(next) in setOf("annee", "annees")
            if (isFrench) next++
            val number = tokens.getOrNull(next)?.number
            if (number != null) {
                val isDecade = number % 10 == 0 && (number in 1900..2090 || number in 0..90)
                if (isDecade && (plain(next + 1) == "s" || isFrench)) return (century(number).let { it..it + 9 }) to next + if (isFrench) 1 else 2
                if (isDecade && isAt(next + 1, "年 代")) return (century(number).let { it..it + 9 }) to next + 3
                if (number in 1900..thisYear + 1) return number..number to next + if (plain(next + 1) == "年") 2 else 1
                return null
            }
            val name = decades.firstOrNull { isAt(next, it.key) } ?: return null
            val end = next + name.key.split(" ").size
            if (isAt(end, "年 代")) return century(name.value).let { it..it + 9 } to end + 2
            return if (isFrench || name.key.endsWith("ties")) century(name.value).let { it..it + 9 } to end else null
        }

        private val beforeYear = listOf("before", "older than", "avant", "d avant", "早 于")
        private val sinceYear = listOf("since", "newer than", "depuis", "a partir de", "a partir des", "from", "自", "从")
        private val afterYear = listOf("after", "apres", "d apres", "晚 于")
        private val between = listOf("between", "from", "entre", "de", "des", "从")
        private val to = listOf("to", "and", "until", "a", "et", "jusqu a", "到", "至", "和")

        fun years(): Boolean {
            fun found(range: IntRange, end: Int): Boolean {
                flush()
                // The opposite of a period would be two, only one side of it can be left out
                if (!negated) wish += Wish(years = range) else if (range.first <= 1900) wish += Wish(years = Wish.since(range.last + 1))
                at = end
                wasNegated = negated
                negated = false
                return true
            }
            match(at, between)?.let { length ->
                val (first, middle) = period(at + length) ?: return@let
                val (last, end) = match(middle, to)?.let { period(middle + it) } ?: return@let
                if (last.last > first.first) return found(first.first..last.last, end)
            }
            match(at, beforeYear)?.let { period(at + it) }?.let { (range, end) -> return found(Wish.before(range.first), end) }
            match(at, afterYear)?.let { period(at + it) }?.let { (range, end) -> return found(Wish.since(range.last + 1), end) }
            // "from 1994" is that year, "from the 90s" that decade
            match(at, sinceYear.filter { it != "from" })?.let { period(at + it) }?.let { (range, end) -> return found(Wish.since(range.first), end + (match(end, listOf("以 来", "以 后", "开 始", "之 后", "起")) ?: 0)) }
            val (range, end) = period(at) ?: return false
            match(end, listOf("到", "至", "a", "to"))?.let { period(end + it) }?.let { (last, next) -> if (last.last > range.first) return found(range.first..last.last, next) }
            match(end, listOf("以 前", "之 前", "前"))?.let { return found(Wish.before(range.first), end + it) }
            match(end, listOf("以 后", "之 后", "后", "以 来", "起"))?.let { return found(Wish.since(range.first), end + it) }
            match(end, listOf("or later", "or newer", "ou plus recent"))?.let { return found(Wish.since(range.first), end + it) }
            return found(range, end)
        }
    }
}
