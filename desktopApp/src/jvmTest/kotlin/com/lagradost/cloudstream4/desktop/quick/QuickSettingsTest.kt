package com.lagradost.cloudstream4.desktop.quick

import com.lagradost.cloudstream4.desktop.TestHome
import com.lagradost.cloudstream4.desktop.data.Settings
import com.lagradost.cloudstream4.desktop.data.Translations
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.ui.QuickSearch
import com.lagradost.cloudstream4.desktop.ui.quickSettings
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Reads the source of the settings screen, so a setting that is added there and not to [quickSettings] is noticed */
class QuickSettingsTest {
    @BeforeTest
    fun home() = TestHome.use()

    private val ui = File("src/jvmMain/kotlin/com/lagradost/cloudstream4/desktop/ui")
    private val screen = File(ui, "SettingsScreen.kt").readText()
    /** The screens that can have a part of the settings, without those that have switches of their own */
    private val all = ui.listFiles()!!.filter { it.name.endsWith(".kt") && !it.name.startsWith("QuickSearch") && it.name != "SeasonDownloads.kt" }.map { it.readText() }

    private fun names(source: String, pattern: String) = Regex(pattern).findAll(source).map { it.groupValues[1] }.toSet()
    private val text = """tr\("((?:[^"\\]|\\.)*)""""

    @Test
    fun everySettingIsFound() {
        assertTrue(ui.isDirectory && all.size > 20)
        val switches = all.flatMap { names(it, """SwitchRow\(\s*$text""") }
        // The name over a row of choices, or in a text field
        val choices = names(screen, """\n *Text\($text[^\n]*\n\s*(?:Flow)?Row\(""") +
            names(screen, """OutlinedTextField\((?:(?!FilterChip|OutlinedTextField)[\s\S])*?label = \{ Text\($text""") - setOf("Password")
        val sections = names(screen, """Section\($text""")
        assertTrue(switches.size > 15 && choices.size > 7 && sections.size > 14, "The source looks different now: $switches $choices $sections")

        val found = quickSettings.map { it.name }.toSet()
        val missing = (switches + choices).toSet() - found
        assertEquals(emptySet(), missing, "Add these to quickSettings in QuickSearchSettings.kt")
        assertEquals(emptySet(), sections - quickSettings.map { it.section }.toSet(), "Nothing of these sections is in quickSettings in QuickSearchSettings.kt")
        assertEquals(emptySet(), quickSettings.map { it.section }.toSet() - sections, "These sections are not on the settings screen")
    }

    @Test
    fun everythingItScrollsToIsOnTheScreen() {
        val texts = all.flatMap { names(it, text) }.toSet()
        val wanted = quickSettings.flatMap { listOfNotNull(it.at ?: it.name, it.under, it.section) }.toSet()
        assertEquals(emptySet(), wanted - texts)
        assertTrue("import com.lagradost.cloudstream4.desktop.ui.SettingText as Text" in screen)
        assertEquals(quickSettings.size, quickSettings.map { it.name }.toSet().size)
    }

    @Test
    fun namesAreTranslated() {
        Translations.byLanguage.forEach { (language, texts) ->
            val names = quickSettings.map { it.name }.toSet() - setOf("Trakt", "AniList", "DNS over HTTPS")
            assertEquals(emptySet(), names - texts.keys, language)
        }
    }

    @Test
    fun settingsAreFoundByOtherWords() {
        val entries = QuickSearch.settings(Settings(), emptyMap())
        fun first(text: String) = QuickSearch.find(entries, text).first().id.removePrefix("setting:")
        assertEquals("Night mode for sound", first("loud"))
        assertEquals("Theme", first("sombre"))
        assertEquals("Language", first("langue"))
        assertEquals("Download folder", first("位置"))
        assertEquals("Seek {0} seconds with the arrow keys", first("seek 10"))
        assertEquals("Sync away from home", first("webdav"))
        assertEquals("Maximum quality", first("1080p"))
        assertEquals("Second subtitle language", first("bilingual"))
        // A typing mistake
        assertEquals("Discord", QuickSearch.find(entries, "dicsord").first().detail!!.substringAfter("· "))
    }

    @Test
    fun placesFallBackToWhatIsThere() {
        fun places(name: String) = quickSettings.first { it.name == name }.places(Settings())
        assertEquals(listOf("Second subtitle language", "Subtitles on by default", "Player").map { tr(it) }, places("Second subtitle language"))
        assertEquals(listOf(tr("Appearance")), places("Theme"))
        assertEquals(tr("Seek {0} seconds with the arrow keys", 10), places("Seek {0} seconds with the arrow keys").first())
        assertEquals(listOf("Trakt"), places("Trakt"))
    }
}
