package com.lagradost.cloudstream4.desktop.cast

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class WebVttTest {
    @Test
    fun convertsSubRip() = assertEquals(
        """
        WEBVTT

        00:00:01.500 --> 00:00:03.000
        <i>Hello</i> &amp; welcome
        5 &lt; 6

        01:02:03.040 --> 01:02:04.000 line:0
        On top

        01:02:05.000 --> 01:02:06.000
        One
        Two

        """.trimIndent(),
        WebVtt.convert(
            "\uFEFF1\r\n00:00:01,500 --> 00:00:03,000\r\n<I>Hello</I> & <font color=\"#ff0000\">welcome</font>\r\n5 < 6\r\n\r\n" +
                "2\r\n01:02:03,040 --> 01:02:04,000\r\n{\\an8}On top\r\n\r\n" +
                "3\r\n01:02:05,000 --> 01:02:06,000\r\nOne\r\n\r\nTwo\r\n"
        ),
    )

    @Test
    fun keepsLinesThatAreOnlyANumber() = assertEquals(
        "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n42\n\n00:00:03.000 --> 00:00:04.000\n43\n",
        WebVtt.convert("1\n00:00:01,000 --> 00:00:02,000\n42\n\n2\n00:00:03,000 --> 00:00:04,000\n43\n"),
    )

    @Test
    fun appliesTheDelay() {
        val srt = "1\n00:00:01,000 --> 00:00:02,000\nA\n\n2\n00:00:03,000 --> 00:00:04,500\nB\n"
        assertEquals("WEBVTT\n\n00:00:02.250 --> 00:00:03.250\nA\n\n00:00:04.250 --> 00:00:05.750\nB\n", WebVtt.convert(srt, 1_250))
        // The first line ends before the video starts, the second one is cut
        assertEquals("WEBVTT\n\n00:00:00.000 --> 00:00:00.500\nB\n", WebVtt.convert(srt, -4_000))
    }

    @Test
    fun cleansWebVtt() = assertEquals(
        "WEBVTT\n\n00:00:01.000 --> 00:00:02.000 align:start line:90%\n<c.yellow>Hi</c> &amp; there\n\n00:00:03.000 --> 00:00:04.000\nBye\n",
        WebVtt.convert(
            """
            WEBVTT - some title
            X-TIMESTAMP-MAP=LOCAL:00:00:00.000,MPEGTS:900000

            STYLE
            ::cue { color: red }

            intro
            00:01.000 --> 00:02.000 region:fred align:start line:90%
            <c.yellow>Hi</c> &amp; <00:00:01.500>there

            NOTE nothing to see

            00:03.000 --> 00:04.000
            Bye
            """.trimIndent()
        ),
    )

    @Test
    fun convertsAss() = assertEquals(
        "WEBVTT\n\n00:00:01.000 --> 00:00:02.500\nFirst, with commas\nand a second line\n\n00:00:05.120 --> 00:00:06.000 line:0\nLater\n",
        WebVtt.convert(
            """
            [Script Info]
            Title: Test

            [V4+ Styles]
            Format: Name, Fontname
            Style: Default,Arial

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:05.12,0:00:06.00,Default,,0,0,0,,{\an8\fad(100,100)}Later
            Comment: 0,0:00:00.00,0:00:09.00,Default,,0,0,0,,Not shown
            Dialogue: 1,0:00:01.00,0:00:02.50,Default,,0,0,0,,{\b1}First, with commas\Nand a second line
            Dialogue: 0,0:00:01.00,0:00:02.50,Default,,0,0,0,,{\blur3}First, with commas\Nand a second line
            Dialogue: 0,0:00:01.00,0:00:02.50,Default,,0,0,0,,{\p1}m 0 0 l 100 0 100 100{\p0}
            """.trimIndent()
        ),
    )

    @Test
    fun readsOldEncodings() {
        val file = File.createTempFile("cast", ".srt").apply { deleteOnExit() }
        file.writeBytes("1\n00:00:01,000 --> 00:00:02,000\nÇa va ?\n".toByteArray(charset("windows-1252")))
        assertEquals("WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nÇa va ?\n", WebVtt.convert(file))
    }

    @Test
    fun givesAnEmptyFileForNoCues() = assertEquals("WEBVTT\n", WebVtt.convert("<html>Not found</html>"))
}
