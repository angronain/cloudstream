package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.subtitleText
import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleTextTest {
    @Test
    fun readsUtf8AndDropsTheByteOrderMark() = assertEquals("Ça va ?", subtitleText("\uFEFFÇa va ?".toByteArray()))

    @Test
    fun fallsBackToWindows1252() = assertEquals("Ça va ?", subtitleText("Ça va ?".toByteArray(charset("windows-1252"))))

    @Test
    fun repairsDoubleEncodedText() =
        assertEquals("♪ La la ♪", subtitleText(String("♪ La la ♪".toByteArray(), charset("windows-1252")).toByteArray()))
}
