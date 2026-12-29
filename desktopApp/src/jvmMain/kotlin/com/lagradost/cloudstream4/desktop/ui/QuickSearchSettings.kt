package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.lagradost.cloudstream4.desktop.data.Settings
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.player.VideoDecoding
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorSetup
import kotlinx.coroutines.delay

/**
 * One setting the quick search finds.
 *
 * @param name what the settings screen calls it, in English as in tr(). The screen is scrolled to this text
 * @param section the section it is in, the same as [name] for a whole section
 * @param words other words for it in all languages of the app, only used to find it
 * @param under the setting that has to be on for this one to be there, shown instead while it is not
 * @param at the text to scroll to when the setting has no name on the screen
 */
internal class QuickSetting(
    val name: String,
    val section: String,
    val words: String = "",
    val under: String? = null,
    val at: String? = null,
    val argument: ((Settings) -> Any)? = null,
    val exists: () -> Boolean = { true },
) {
    fun title(settings: Settings): String = argument?.let { tr(name, it(settings)) } ?: tr(name)

    /** The texts of the screen to scroll to, the first one that is there */
    fun places(settings: Settings): List<String> = listOfNotNull(if (at == null) title(settings) else tr(at), under?.let { tr(it) }, tr(section)).distinct()
}

/** Every setting of the settings screen, in its order. A test fails when one is missing here */
internal val quickSettings: List<QuickSetting> = listOf(
    QuickSetting("Language", "Appearance", "translation english french chinese traduction langue anglais français chinois 翻译 英语 法语 中文"),
    QuickSetting("Theme", "Appearance", "dark light mode system colors sombre clair nuit jour 深色 浅色 模式 夜间", at = "Appearance"),
    QuickSetting("Accent color", "Appearance", "colour theme couleur thème 颜色"),

    QuickSetting("External player", "Player", "vlc mpv iina built-in internal intégré interne 内置"),
    QuickSetting("External player path", "Player", "vlc mpv iina program programme chemin 路径"),
    QuickSetting("Subtitles on by default", "Player", "captions automatic always sous-titres automatiques 自动 字幕"),
    QuickSetting("Subtitle language", "Player", "captions translation sous-titres traduction 翻译", under = "Subtitles on by default"),
    QuickSetting("Second subtitle language", "Player", "dual two bilingual learn captions deux double bilingue apprendre 双语 双字幕 学习", under = "Subtitles on by default"),
    QuickSetting("Sync subtitles automatically", "Player", "timing delay late early offset captions décalage retard synchroniser 延迟 时间 对齐"),
    QuickSetting("Night mode for sound", "Player", "volume loud quiet voices dialogue compressor audio bruit fort voix dialogues 音量 夜间 声音 对白"),
    QuickSetting(
        "Decode video on the graphics chip", "Player", "hardware acceleration gpu battery power decoding matériel accélération batterie décodage 硬件 加速 显卡 解码",
        exists = { VideoDecoding.canUseChip },
    ),
    QuickSetting("Maximum quality", "Player", "resolution 4k 1080p 720p 480p hd data limit résolution qualité limite 分辨率 清晰度 流量"),
    QuickSetting("Carry on with another extension", "Player", "failover fallback source broken links secours panne liens 备用 换源 失效"),
    QuickSetting("Skip intros automatically", "Player", "opening recap credits passer générique résumé 片头 跳过"),
    QuickSetting("Seek {0} seconds with the arrow keys", "Player", "skip jump forward back rewind keyboard avancer reculer clavier sauter 快进 快退 键盘", argument = { it.seekSeconds }),
    QuickSetting("Preview pictures on the seek bar", "Player", "thumbnails timeline scrub miniatures aperçu barre 缩略图 进度条 预览"),
    QuickSetting("Load faster with several connections", "Player", "speed slow buffering parallel vitesse lent chargement 速度 缓冲 加载"),
    QuickSetting("Keep loading while paused", "Player", "buffer pause cache slow preload tampon précharger lent 暂停 缓存 缓冲 预加载"),
    QuickSetting("Disk space for paused videos", "Player", "buffer cache memory storage gigabytes tampon mémoire stockage 缓存 磁盘 内存 空间", under = "Keep loading while paused"),
    QuickSetting("Go back a little after a break", "Player", "resume rewind reprendre revenir 继续 倒回"),
    QuickSetting("Ask if you are still watching", "Player", "sleep asleep autoplay dormir endormi 睡着 自动播放"),
    QuickSetting("Translate subtitles automatically", "Player", "translation traduction sous-titres 翻译 字幕", exists = { TranslatorSetup.pack != null }),
    // A row of choices without a text of its own on the screen's source
    QuickSetting("Sharper picture", "Player", "upscale sharpen anime netteté image 清晰 锐化 动漫", at = "Player"),

    QuickSetting("Text size", "Subtitles", "subtitles captions bigger smaller font sous-titres taille police grand petit 字幕 字体 大小"),
    QuickSetting("Text style", "Subtitles", "subtitles captions dark background box outline shadow readable sous-titres fond sombre boîte contour ombre lisible 字幕 背景 描边 阴影"),
    QuickSetting("Sharp subtitles", "Subtitles", "captions crisp blurry vlc draw resolution sous-titres nets flous dessin 字幕 清晰 模糊"),
    QuickSetting("Subtitles in the black bar", "Subtitles", "captions letterbox below picture position place sous-titres bande noire sous image 字幕 黑边 位置", under = "Sharp subtitles"),

    QuickSetting("Look up words", "Words", "dictionary vocabulary learn anki cedict dictionnaire vocabulaire apprendre 词典 字典 生词 学习", at = "Words"),
    QuickSetting("Pinyin over Chinese subtitles", "Words", "mandarin reading pronunciation tones learn captions chinois mandarin prononciation tons apprendre sous-titres 拼音 声调 注音 读音 汉语 字幕", at = "Words"),

    QuickSetting("Download folder", "Downloads", "directory location path save files dossier emplacement fichiers 目录 位置 保存"),
    QuickSetting("Next episodes to keep downloaded", "Downloads", "automatic auto download offline automatiques hors ligne 自动 离线"),
    QuickSetting("Delete watched downloads", "Downloads", "remove clean space automatic supprimer vus espace place 删除 空间 清理"),

    QuickSetting("Use jsDelivr for GitHub", "Extensions", "proxy blocked repository mirror bloqué dépôt miroir 代理 镜像 屏蔽"),
    QuickSetting("DNS over HTTPS", "Extensions", "doh blocked sites cloudflare google provider bloqué fournisseur 屏蔽 域名 网络"),

    QuickSetting("Only stream with a VPN on", "Privacy", "vpn ip hide private cacher confidentialité 隐私 隐藏"),

    QuickSetting("Check for new episodes", "Library", "daily shows series quotidien séries 新剧集 更新 每天"),
    QuickSetting("Notify me about new episodes", "Library", "notifications alerts alertes prévenir 通知 提醒", under = "Check for new episodes"),
    QuickSetting("Upcoming episodes", "Library", "calendar schedule next calendrier prochains sorties 日历 即将"),
    QuickSetting("Yearly recap", "Library", "year statistics wrapped année statistiques bilan 年度 统计"),

    QuickSetting("Recommended for you", "Recommendations", "suggestions similar recommandations similaires 推荐"),
    QuickSetting("Open recommendations on", "Recommendations", "suggestions source extension recommandations 推荐 来源"),
    QuickSetting("Import from Letterboxd", "Recommendations", "ratings films notes importer 导入 评分"),
    QuickSetting("Export to Letterboxd", "Recommendations", "ratings films notes exporter 导出 评分"),

    QuickSetting("Sync", "Sync", "folder computers icloud dropbox google drive onedrive cloud dossier ordinateurs nuage 云 文件夹 电脑"),
    QuickSetting("Sync away from home", "Sync away from home", "webdav nextcloud koofr cloud internet encrypted nuage chiffré 云 加密 远程"),
    QuickSetting("Sync with phones and TVs", "Phones and TVs", "android mobile tablet pair code téléphone tablette télé associer 手机 电视 平板 配对"),
    QuickSetting("Remote control from phones", "Phones and TVs", "android mobile steer play télécommande téléphone contrôler 手机 遥控 控制", under = "Sync with phones and TVs"),
    QuickSetting("Watching together", "Watching together", "friends party room invite sync name relay cloudflare amis ensemble salon inviter relais nom 一起看 朋友 房间 邀请 中继"),
    QuickSetting("Address of your relay", "Watching together", "server cloudflare key friends serveur clé amis 服务器 中继 地址 密钥", at = "Watching together"),

    QuickSetting("Subtitle sites", "Subtitle sites", "opensubtitles subdl account sign in captions login compte connexion 帐号 账号 登录"),
    QuickSetting("Trakt", "Trakt", "account sign in scrobble login compte connexion 帐号 账号 登录"),
    QuickSetting("Mark as watched on Trakt", "Trakt", "scrobble history vu historique 历史"),
    QuickSetting("AniList", "AniList", "account sign in anime manga login compte connexion 帐号 账号 登录 动漫"),
    QuickSetting("Update progress on AniList", "AniList", "anime scrobble progression 动漫 进度"),
    QuickSetting("Show what you watch on Discord", "Discord", "rich presence status activity statut activité 状态 动态"),

    QuickSetting("Open data folder", "Storage", "files directory space location fichiers dossier espace 文件 目录 空间"),
    QuickSetting("Save backup", "Backup", "export copy sauvegarder exporter copie 导出 备份"),
    QuickSetting("Restore backup", "Backup", "import copy restaurer importer copie 导入 恢复"),

    QuickSetting("Check for updates on startup", "Updates", "version new nouvelle mises à jour démarrage 版本 启动"),
    QuickSetting("Update automatically", "Updates", "version install nouvelle mises à jour installer 版本 安装"),
    QuickSetting("Save logs to a file", "Problems", "bug crash error help report journaux erreur plantage aide 日志 错误 崩溃 帮助"),
    QuickSetting("Copy logs", "Problems", "bug crash error help report journaux erreur plantage aide 日志 错误 崩溃 帮助"),
    QuickSetting("Open logs folder", "Problems", "bug crash error help report journaux erreur plantage aide 日志 错误 崩溃 帮助"),
    QuickSetting("About", "About", "version source code github à propos 版本 源代码"),
)

/** Where the settings screen should scroll to, by the texts that will do, best first */
class SettingTarget(internal val places: List<String>) {
    /** The best of [places] that is on the screen */
    private var best = Int.MAX_VALUE

    internal fun seen(place: Int) {
        best = minOf(best, place)
    }

    /** True once, for the best place */
    internal fun take(place: Int): Boolean = (place == best).also { if (it) best = -1 }
}

/**
 * The Text of the settings screen, which imports this one in place of it. It is scrolled to and marked for a moment when
 * the quick search opens it, so every setting can be found by its name without anything to do for it.
 */
@Composable
internal fun SettingText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign? = null,
    overflow: TextOverflow = TextOverflow.Clip,
    maxLines: Int = Int.MAX_VALUE,
    style: TextStyle = LocalTextStyle.current,
) {
    val target = LocalNavigator.current.settingTarget
    val place = target?.places?.indexOf(text) ?: -1
    Text(
        text, if (target != null && place >= 0) modifier.found(target, place) else modifier,
        color = color, fontSize = fontSize, fontWeight = fontWeight, textAlign = textAlign, overflow = overflow, maxLines = maxLines, style = style,
    )
}

@Composable
private fun Modifier.found(target: SettingTarget, place: Int): Modifier {
    val navigator = LocalNavigator.current
    val requester = remember { BringIntoViewRequester() }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val mark = remember(target) { Animatable(0f) }
    val density = LocalDensity.current
    LaunchedEffect(target) {
        target.seen(place)
        // Until all of the screen is there and has a size
        repeat(2) { withFrameNanos { } }
        if (!target.take(place)) return@LaunchedEffect
        suspend fun show() = with(density) { requester.bringIntoView(Rect(0f, -120.dp.toPx(), size.width.toFloat(), size.height + 200.dp.toPx())) }
        show()
        mark.animateTo(1f, tween(200))
        // Text fields above it get their size a little later. Does nothing if it did not move
        show()
        delay(1600)
        mark.animateTo(0f, tween(700))
        if (navigator.settingTarget === target) navigator.settingTarget = null
    }
    val color = MaterialTheme.colorScheme.primary
    return bringIntoViewRequester(requester).onSizeChanged { size = it }.drawBehind {
        val alpha = mark.value
        if (alpha > 0f) {
            val x = 8.dp.toPx()
            val y = 4.dp.toPx()
            drawRoundRect(color.copy(alpha = 0.35f * alpha), Offset(-x, -y), Size(this.size.width + 2 * x, this.size.height + 2 * y), CornerRadius(8.dp.toPx()))
        }
    }
}
