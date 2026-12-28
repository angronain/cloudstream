package com.lagradost.cloudstream4.desktop.quick

import com.lagradost.cloudstream4.desktop.ui.PinyinInitials
import com.lagradost.cloudstream4.desktop.ui.QuickFit
import com.lagradost.cloudstream4.desktop.ui.QuickText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QuickMatchTest {
    private fun fit(name: String, typed: String, others: String? = null) = QuickText(name).fit(QuickText(typed), others?.let(::QuickText))

    @Test
    fun caseAccentsAndPunctuationDoNotMatter() {
        assertEquals(QuickFit.Exact, fit("Amélie", "amelie"))
        assertEquals(QuickFit.Exact, fit("Les Misérables", "MISERABLES"))
        assertEquals(QuickFit.Exact, fit("Un cœur en hiver", "un coeur en hiver"))
        assertEquals(QuickFit.Exact, fit("The Office", "office"))
        assertEquals(QuickFit.Start, fit("L'Étranger au village", "etranger"))
        assertEquals(QuickFit.Start, fit("Spider-Man: No Way Home", "spiderman"))
        assertEquals(QuickFit.Start, fit("Spiderman Returns", "spider-man"))
        assertEquals(QuickFit.WholeWords, fit("Marvel's Agents of S.H.I.E.L.D.", "shield"))
        assertEquals(QuickFit.WholeWords, fit("You Don't Mess", "dont"))
    }

    @Test
    fun wordsAreFoundByTheirStart() {
        assertEquals(QuickFit.Start, fit("Harry Potter and the Goblet of Fire", "har"))
        assertEquals(QuickFit.WordStarts, fit("Harry Potter and the Goblet of Fire", "gob pot"))
        assertEquals(QuickFit.WholeWords, fit("Harry Potter and the Goblet of Fire", "goblet"))
        assertEquals(null, fit("Harry Potter", "otter"))
        assertEquals(null, fit("Harry Potter", "harry goblet"))
        assertEquals(null, fit("Harry Potter", ""))
        assertEquals(null, fit("Harry Potter", "..."))
        assertEquals(null, fit("", "a"))
    }

    @Test
    fun oneMistakeIsForgivenInLongerWordsOnly() {
        assertEquals(QuickFit.Typo, fit("Interstellar", "interstelar"))
        assertEquals(QuickFit.Typo, fit("Interstellar", "intersetlar"))
        assertEquals(QuickFit.Typo, fit("Breaking Bad", "braeking"))
        assertEquals(QuickFit.Typo, fit("Breaking Bad", "vreaking bad"))
        assertEquals(QuickFit.Typo, fit("Subtitle language", "subtitel"))
        assertEquals(null, fit("Lost", "last"))
        assertEquals(null, fit("Dark", "dork"))
        // Another year is another movie
        assertEquals(null, fit("Blade Runner 2049", "20490"))
        assertEquals(null, fit("Breaking Bad", "speaking up"))
    }

    @Test
    fun chineseIsFoundAnywhereAndByPinyinInitials() {
        assertEquals(QuickFit.Start, fit("流浪地球2", "流浪"))
        assertEquals(QuickFit.WordStarts, fit("星球大战：原力觉醒", "大战"))
        assertEquals(QuickFit.WordStarts, fit("星球大战：原力觉醒", "觉醒 星球"))
        assertEquals(null, fit("星球大战", "战大"))
        assertEquals(QuickFit.Initials, fit("流浪地球2", "lldq"))
        assertEquals(QuickFit.Initials, fit("流浪地球2", "lldq2"))
        assertEquals(QuickFit.Initials, fit("设置", "sz"))
        // The middle one is too rare to be known, the others are enough
        assertEquals(QuickFit.Initials, fit("甄嬛传", "zhc"))
        assertEquals(null, fit("流浪地球2", "llqd"))
        assertEquals(QuickFit.Initials, fit("Game of Thrones", "got"))
        assertEquals(null, fit("Game of Thrones", "go"))
        assertEquals(null, fit("嬛嬛嬛", "abc"))
    }

    @Test
    fun initialsComeFromTheOrderOfTheCharacters() {
        val expected = mapOf('阿' to 'a', '八' to 'b', '擦' to 'c', '搭' to 'd', '鹅' to 'e', '发' to 'f', '噶' to 'g', '哈' to 'h', '击' to 'j',
            '喀' to 'k', '垃' to 'l', '妈' to 'm', '拿' to 'n', '哦' to 'o', '啪' to 'p', '期' to 'q', '然' to 'r', '撒' to 's', '塌' to 't',
            '挖' to 'w', '昔' to 'x', '压' to 'y', '匝' to 'z', '座' to 'z', '中' to 'z', '国' to 'g')
        assertEquals(expected, expected.mapValues { PinyinInitials.of(it.key) })
        assertEquals(null, PinyinInitials.of('a'))
    }

    @Test
    fun otherScriptsWork() {
        assertEquals(QuickFit.Start, fit("Ирония судьбы", "ирон"))
        assertEquals(QuickFit.WholeWords, fit("Ирония судьбы", "судьбы"))
        assertEquals(QuickFit.WordStarts, fit("進撃の巨人", "巨人"))
        assertEquals(QuickFit.Start, fit("기생충", "기생"))
        assertEquals(QuickFit.Start, fit("ワンピース", "ワン"))
        assertEquals(QuickFit.Start, fit("Łódź kocha", "lodz"))
    }

    @Test
    fun otherWordsCountLessThanTheName() {
        assertEquals(QuickFit.OtherWord, fit("Night mode for sound", "volume", "volume loud"))
        assertEquals(QuickFit.OtherWord, fit("Night mode for sound", "sound loud", "volume loud"))
        assertEquals(QuickFit.WholeWords, fit("Night mode for sound", "sound", "sound"))
        assertTrue(QuickFit.OtherWord < QuickFit.WordStarts)
    }

    @Test
    fun mistakesAreCounted() {
        fun almost(word: String, typed: String, mistakes: Int) = QuickText.startsAlmost(word, typed, mistakes)
        assertTrue(almost("interstellar", "interstellar", 0))
        assertTrue(almost("interstellar", "inter", 0))
        assertTrue(almost("interstellar", "itner", 1))
        assertTrue(almost("interstellar", "nter", 1))
        assertTrue(almost("interstellar", "innter", 1))
        assertEquals(false, almost("interstellar", "outer", 1))
        assertEquals(false, almost("int", "inter", 1))
    }
}
