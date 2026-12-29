package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.Settings
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.SubtitleLanguage
import com.lagradost.cloudstream4.desktop.player.VlcEngine
import com.lagradost.cloudstream4.desktop.subtitles.words.DictionaryOffer
import com.lagradost.cloudstream4.desktop.subtitles.words.PinyinLines
import com.lagradost.cloudstream4.desktop.subtitles.words.WordLanguage

/** Why nothing can be written over the first subtitle */
internal enum class NoPinyin(val text: String) {
    /** The setting that leaves all of them to VLC */
    LeftToVlc("VLC draws the first subtitle because Sharp subtitles is off in the settings. Pinyin needs it on."),
    Picture("The first subtitle is a picture, pinyin needs text"),
    /** An ASS file with places and colours, see SubtitleRule */
    HasLook("VLC draws the first subtitle because it has a design of its own, so there is no pinyin over it"),
    Inside("VLC draws the subtitles inside this video, so there is no pinyin over the first one. The second one can have it."),
}

/** Which of the two subtitles are Chinese */
internal class ChineseSubtitles(val first: Boolean, val second: Boolean, val problem: NoPinyin?)

@Composable
internal fun chineseSubtitles(engine: VlcEngine, first: FirstSubtitle, second: SecondSubtitle, settings: Settings): ChineseSubtitles {
    val own = engine.ownLines ?: first.translation?.cues
    val others = second.shown
    val firstIs = remember(own) { own != null && PinyinLines.isFor(own.texts()) }
    val secondIs = remember(others) { others != null && PinyinLines.isFor(others.texts()) }
    if (own != null) return ChineseSubtitles(firstIs, secondIs, null)
    // Only its name says it where the text is VLC's
    val track = engine.subtitleTracks.firstOrNull { it.id == engine.subtitleTrack && it.id >= 0 }
    val file = first.active
    val isNamed = if (file != null) isChinese(SubtitleLanguage.codeOf(file.lang, file.langTag)) else track != null && isChinese(SubtitleLanguage.codeOf(track.name, null))
    val problem = when {
        !isNamed -> null
        track?.isPicture == true && file == null -> NoPinyin.Picture
        !settings.appSubtitles -> NoPinyin.LeftToVlc
        engine.subtitleFile != null -> NoPinyin.HasLook
        else -> NoPinyin.Inside
    }
    return ChineseSubtitles(isNamed, secondIs, problem)
}

internal fun isChinese(code: String?) = code?.substringBefore('-') == WordLanguage.Chinese.code

/** One row to turn pinyin on, only there for Chinese subtitles */
@Composable
internal fun PinyinItems(chinese: ChineseSubtitles, isOn: Boolean) {
    if (!chinese.first && !chinese.second) return
    val canShow = chinese.second || chinese.problem == null
    DropdownMenuItem(
        text = { Text(if (isOn && canShow) "✓ ${tr("Pinyin")}" else tr("Pinyin")) },
        onClick = { AppData.updateSettings { it.copy(pinyin = !it.pinyin) } },
        enabled = canShow,
        modifier = Modifier.semantics {
            role = Role.Switch
            toggleableState = ToggleableState(isOn)
        },
    )
    val limits = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp).widthIn(max = 320.dp)
    chinese.problem?.let { Text(tr(it.text), limits, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
    // The readings are in the dictionary, which is only downloaded once someone says yes
    if (isOn && canShow) Box(limits) { DictionaryOffer(WordLanguage.Chinese) }
}
