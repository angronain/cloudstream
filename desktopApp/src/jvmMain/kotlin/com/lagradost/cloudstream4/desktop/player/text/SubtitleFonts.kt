package com.lagradost.cloudstream4.desktop.player.text

import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.impl.use
import org.jetbrains.skia.paragraph.FontCollection

/** The writing of a subtitle, as far as it needs another font or other places to break its lines */
internal enum class Writing(val locale: String) {
    Western("en"), Simplified("zh-Hans"), Traditional("zh-Hant"), Japanese("ja"), Korean("ko");

    companion object {
        /** Common characters that only one of the two has */
        private const val SIMPLE = "们这说对没么会来时过还样个为开问间现让经给请谁应该吗两钱东车马见觉听话认识谢爱妈亲儿长门关头实"
        private const val FULL = "們這說對沒麼會來時過還樣個為開問間現讓經給請誰應該嗎兩錢東車馬見覺聽話認識謝愛媽親兒長門關頭實"

        /** Chinese and Japanese share characters that look a little different in each, so all lines of a file are asked */
        fun of(texts: Sequence<String>): Writing {
            var han = 0
            var kana = 0
            var hangul = 0
            var simple = 0
            var full = 0
            for (text in texts) {
                for (char in text) when {
                    isHan(char) -> {
                        han++
                        if (char in SIMPLE) simple++ else if (char in FULL) full++
                    }
                    char in '\u3041'..'\u30FA' -> kana++
                    char in '\uAC00'..'\uD7A3' -> hangul++
                }
                if (han + kana + hangul > 3_000) break
            }
            return when {
                han + kana + hangul == 0 -> Western
                hangul > han + kana -> Korean
                // A Japanese name now and then in a Chinese file
                kana * 20 >= han -> Japanese
                full > simple -> Traditional
                else -> Simplified
            }
        }
    }
}

internal fun isHan(char: Char) = char in '\u4E00'..'\u9FFF' || char in '\u3400'..'\u4DBF' || char in '\uF900'..'\uFAFF'

/** Written without spaces between the words */
internal fun isEastAsian(char: Char) = isHan(char) || char in '\u3000'..'\u30FF' || char in '\uAC00'..'\uD7A3' || char in '\uFF00'..'\uFFEF'

/** The fonts each system comes with that read well over a picture. For writings that are not here Skia finds one that has the characters. */
internal object SubtitleFonts {
    private val western = mapOf(
        OperatingSystem.MacOS to listOf("Helvetica Neue", "Arial"),
        OperatingSystem.Windows to listOf("Segoe UI", "Arial"),
        OperatingSystem.Linux to listOf("Noto Sans", "Open Sans", "Ubuntu", "Cantarell", "Liberation Sans", "DejaVu Sans"),
    )
    private val simplified = listOf("PingFang SC", "Hiragino Sans GB", "Microsoft YaHei UI", "Microsoft YaHei", "Noto Sans CJK SC", "Noto Sans SC", "Source Han Sans SC", "Source Han Sans CN", "WenQuanYi Micro Hei", "WenQuanYi Zen Hei", "Droid Sans Fallback")
    private val traditional = listOf("PingFang TC", "Microsoft JhengHei UI", "Microsoft JhengHei", "Noto Sans CJK TC", "Noto Sans TC", "Source Han Sans TC", "Source Han Sans TW")
    private val japanese = listOf("Hiragino Sans", "Yu Gothic UI", "Meiryo", "Noto Sans CJK JP", "Noto Sans JP", "Source Han Sans JP", "IPAexGothic", "TakaoPGothic", "VL PGothic")
    private val korean = listOf("Apple SD Gothic Neo", "Malgun Gothic", "Noto Sans CJK KR", "Noto Sans KR", "NanumGothic")

    /** All that a file in this writing asks for, best first. Each system has only its own. */
    fun wanted(writing: Writing, os: OperatingSystem): List<String> = when (writing) {
        Writing.Western -> emptyList()
        Writing.Simplified -> simplified + traditional
        Writing.Traditional -> traditional + simplified
        Writing.Japanese -> japanese
        Writing.Korean -> korean
    } + western.getValue(os)

    val collection: FontCollection by lazy { FontCollection().setDefaultFontManager(FontMgr.default) }

    private val installed = HashMap<Writing, List<String>>()

    /** The fonts of a line of a file in [writing], the ones that are there. A line without its characters gets the western one. */
    @Synchronized
    fun of(writing: Writing, line: String): Array<String> {
        val all = installed.getOrPut(writing) {
            wanted(writing, AppDirs.os).filter { name -> FontMgr.default.matchFamily(name).use { it.count() > 0 } }
        }
        val own = western.getValue(AppDirs.os)
        return (if (line.any(::isEastAsian)) all else all.filter { it in own } + all.filterNot { it in own }).toTypedArray()
    }
}
