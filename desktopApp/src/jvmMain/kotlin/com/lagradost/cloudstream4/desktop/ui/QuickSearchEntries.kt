package com.lagradost.cloudstream4.desktop.ui

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream4.desktop.data.ContentLimit
import com.lagradost.cloudstream4.desktop.data.InstalledPlugin
import com.lagradost.cloudstream4.desktop.data.MediaEntry
import com.lagradost.cloudstream4.desktop.data.Position
import com.lagradost.cloudstream4.desktop.data.Profile
import com.lagradost.cloudstream4.desktop.data.RatedTitle
import com.lagradost.cloudstream4.desktop.data.Settings
import com.lagradost.cloudstream4.desktop.data.WatchList
import com.lagradost.cloudstream4.desktop.data.WatchProgress
import com.lagradost.cloudstream4.desktop.data.title
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.desktop.downloads.DownloadItem
import com.lagradost.cloudstream4.desktop.downloads.DownloadStatus

/** What choosing an entry does */
internal sealed interface QuickTarget {
    /** Goes on with it where it stopped */
    data class Continue(val progress: WatchProgress) : QuickTarget
    data class Title(val media: MediaEntry) : QuickTarget
    data class PlayDownload(val item: DownloadItem) : QuickTarget
    /** [media] is what is looked for there, null for the page as such */
    data class OpenTab(val tab: Tab, val media: MediaEntry? = null) : QuickTarget
    data class OpenRoute(val route: Route) : QuickTarget
    data class Setting(val setting: QuickSetting) : QuickTarget
    data class Extension(val plugin: InstalledPlugin) : QuickTarget
    data class SwitchProfile(val profile: Profile) : QuickTarget
    data class Do(val action: QuickAction) : QuickTarget
    data class SearchEverywhere(val query: String) : QuickTarget
}

internal enum class QuickAction { ManageProfiles, ExtensionSettings, RefreshHome, CheckEpisodes, UpdateRecommendations, SyncNow, CheckUpdates }

/**
 * One thing the quick search finds.
 *
 * @param names what it is called, first as shown and then in English
 * @param words more words it is found by
 * @param usedAt when it was last watched or opened, 0 for never
 */
internal class QuickEntry(
    /** The same each time the app runs, see [com.lagradost.cloudstream4.desktop.data.QuickUses] */
    val id: String,
    val title: String,
    val target: QuickTarget,
    val detail: String? = null,
    names: List<String> = listOf(title),
    words: String = "",
    val usedAt: Long = 0,
) {
    private val names = names.distinct().map(::QuickText)
    private val words = words.takeIf { it.isNotEmpty() }?.let(::QuickText)

    fun fit(typed: QuickText): QuickFit? = names.maxOfWithOrNull(nullsFirst()) { it.fit(typed, words) }

    /** The title it is about, whose page can be opened too */
    val media: MediaEntry?
        get() = when (target) {
            is QuickTarget.Continue -> target.progress.media
            is QuickTarget.Title -> target.media
            is QuickTarget.PlayDownload -> target.item.media
            is QuickTarget.OpenTab -> target.media
            else -> null
        }

    val plays: Boolean get() = target is QuickTarget.Continue || target is QuickTarget.PlayDownload
}

/** The titles of one profile, as they are saved on this computer */
internal class QuickLibrary(
    val history: List<WatchProgress> = emptyList(),
    val positions: Map<String, Position> = emptyMap(),
    val bookmarks: List<MediaEntry> = emptyList(),
    val watchLists: Map<String, WatchList> = emptyMap(),
    val downloads: List<DownloadItem> = emptyList(),
)

internal object QuickSearch {
    /** More than fit on the screen, whoever needs the next one types another letter */
    const val MAX_RESULTS = 12
    private const val MAX_RECENT = 7

    /** Which of [entries] match [text], best first and of equally good ones the one used last. Without a text the last used ones */
    fun find(entries: List<QuickEntry>, text: String): List<QuickEntry> {
        if (text.isBlank()) {
            val used = entries.filter { it.usedAt > 0 }.sortedByDescending { it.usedAt }.take(MAX_RECENT)
            return used.ifEmpty { entries.filter { it.target is QuickTarget.OpenTab && it.media == null }.take(MAX_RECENT) }
        }
        val typed = QuickText(text)
        val found = entries.mapNotNull { entry -> entry.fit(typed)?.let { entry to it } }
        // What only looks similar is in the way of what was meant
        val sure = found.any { it.second > QuickFit.Typo }
        return found.filter { !sure || it.second > QuickFit.Typo }
            .sortedWith(compareByDescending<Pair<QuickEntry, QuickFit>> { it.second }.thenByDescending { it.first.usedAt }.thenBy { it.first.title.length })
            .take(MAX_RESULTS).map { it.first }
    }

    /**
     * One entry per title of [library] that [isAllowed]. Titles whose rating is not known yet are left out, as looking it
     * up asks a website.
     */
    fun titles(library: QuickLibrary, isAllowed: (MediaEntry) -> Boolean): List<QuickEntry> {
        val entries = LinkedHashMap<String, QuickEntry>()
        fun add(media: MediaEntry, target: QuickTarget, state: String?, usedAt: Long) {
            if (media.url in entries || !isAllowed(media)) return
            entries[media.url] = QuickEntry(
                "title:" + media.url, media.name, target, listOfNotNull(state, media.year?.toString(), media.apiName).joinToString(" · "),
                words = media.year?.toString().orEmpty(), usedAt = usedAt,
            )
        }
        val lists = library.bookmarks.associate { it.url to (library.watchLists[it.url] ?: WatchList.PlanToWatch) }
        library.history.forEach { progress ->
            // As on Home: a movie that was seen is done, after an episode comes the next one
            val goesOn = progress.episodeData != null && (progress.episodeName != null || library.positions[progress.episodeData]?.isFinished != true)
            val state = when {
                goesOn && progress.season != null && progress.episode != null -> tr("S{0} E{1}", progress.season, progress.episode)
                goesOn && progress.episode != null -> tr("Episode {0}", progress.episode)
                goesOn -> tr("Continue watching")
                else -> lists[progress.media.url]?.title ?: tr("History")
            }
            add(progress.media, if (goesOn) QuickTarget.Continue(progress) else QuickTarget.Title(progress.media), state, progress.updatedAt)
        }
        library.bookmarks.forEach { add(it, QuickTarget.Title(it), lists[it.url]?.title, 0) }
        library.downloads.groupBy { it.media.url }.values.forEach { items ->
            val item = items.first()
            val single = items.singleOrNull()?.takeIf { it.status == DownloadStatus.Completed }
            // Its page may not open without a connection, the file does
            add(item.media, if (single != null) QuickTarget.PlayDownload(single) else QuickTarget.OpenTab(Tab.Downloads, item.media), tr("Downloads"), items.maxOf { it.createdAt })
        }
        return entries.values.toList()
    }

    /** [uses] says when each was last opened from here, by id */
    fun pages(uses: Map<String, Long>): List<QuickEntry> {
        fun page(name: String, title: String, target: QuickTarget, words: String) =
            QuickEntry("page:$name", title, target, names = listOf(title, name), words = words, usedAt = uses["page:$name"] ?: 0)
        val tabs = Tab.entries.map { tab ->
            page(tab.name, tab.title, QuickTarget.OpenTab(tab), when (tab) {
                Tab.Home -> "start main accueil 首页 主页"
                Tab.Search -> "find chercher trouver 查找"
                Tab.Library -> "history bookmarks favorites my list historique favoris signets ma liste 历史 收藏 书签 片单"
                Tab.Downloads -> "offline hors ligne 离线"
                Tab.Extensions -> "plugins repositories sources providers dépôts 插件 仓库 来源"
                Tab.Settings -> "preferences options configuration réglages préférences 选项 偏好"
            })
        }
        return tabs + listOf(
            page("Statistics", tr("Statistics"), QuickTarget.OpenRoute(Route.Statistics), "stats numbers hours time watched chiffres heures temps 数据 时长"),
            page("What do you feel like watching?", tr("What do you feel like watching?"), QuickTarget.OpenRoute(Route.Wish), "mood tonight recommendations suggestions humeur ce soir recommandations 心情 今晚 推荐"),
            page("Extension settings", tr("Extension settings"), QuickTarget.Do(QuickAction.ExtensionSettings), "plugins token login 插件"),
            page("Manage profiles", tr("Manage profiles"), QuickTarget.Do(QuickAction.ManageProfiles), "people users children kids account pin utilisateurs enfants compte 用户 儿童 孩子"),
        )
    }

    /**
     * @param guarded if Settings ask for a PIN, then nothing that shows what it does there is offered
     * @param syncs if there is anything to sync with
     */
    fun actions(profiles: List<Profile>, active: Profile, settings: Settings, guarded: Boolean, syncs: Boolean, uses: Map<String, Long>): List<QuickEntry> {
        fun action(name: String, action: QuickAction, words: String) =
            QuickEntry("action:$name", tr(name), QuickTarget.Do(action), names = listOf(tr(name), name), words = words, usedAt = uses["action:$name"] ?: 0)
        return profiles.filter { it.id != active.id }.map { profile ->
            val id = "profile:" + profile.id
            QuickEntry(
                id, tr("Switch to {0}", profile.title), QuickTarget.SwitchProfile(profile), tr("Profile"),
                names = listOf(profile.title, tr("Switch to {0}", profile.title)), words = "profile switch change user profil changer utilisateur 切换 用户 个人资料", usedAt = uses[id] ?: 0,
            )
        } + listOfNotNull(
            action("Refresh Home", QuickAction.RefreshHome, "reload update recharger 重新加载"),
            action("Check for new episodes now", QuickAction.CheckEpisodes, "refresh look actualiser 更新"),
            action("Update recommendations", QuickAction.UpdateRecommendations, "refresh suggestions actualiser 刷新").takeIf { settings.recommendations },
            action("Sync now", QuickAction.SyncNow, "refresh computers actualiser ordinateurs 刷新").takeIf { syncs },
            action("Check for updates", QuickAction.CheckUpdates, "version new upgrade nouvelle 版本 升级").takeIf { !guarded },
        )
    }

    fun settings(settings: Settings, uses: Map<String, Long>): List<QuickEntry> = quickSettings.filter { it.exists() }.map { setting ->
        val id = "setting:" + setting.name
        QuickEntry(
            id, setting.title(settings), QuickTarget.Setting(setting),
            if (setting.name == setting.section) tr("Settings") else "${tr("Settings")} · ${tr(setting.section)}",
            names = listOf(setting.title(settings), setting.name), words = "${setting.words} ${tr(setting.section)} ${setting.section}", usedAt = uses[id] ?: 0,
        )
    }

    /** [providers] are the ones [plugins] brought along, by file. With an age limit only those that are fine for it are there, and nothing else is known to be */
    fun extensions(plugins: List<InstalledPlugin>, providers: List<MainAPI>, maxAge: Int?, uses: Map<String, Long>): List<QuickEntry> {
        val byPlugin = providers.groupBy { it.sourcePlugin }
        return plugins.mapNotNull { plugin ->
            val own = byPlugin[plugin.filePath].orEmpty()
            if (maxAge != null && (own.isEmpty() || own.any { !ContentLimit.allows(it, maxAge) })) return@mapNotNull null
            val id = "extension:" + plugin.internalName
            QuickEntry(id, plugin.name, QuickTarget.Extension(plugin), tr("Extensions"), names = listOf(plugin.name) + own.map { it.name }, usedAt = uses[id] ?: 0)
        }
    }

    /** If someone of [maxAge] may see [media], as far as that is known already */
    fun isAllowed(media: MediaEntry, maxAge: Int?): Boolean = maxAge == null || ContentLimit.known(RatedTitle.of(media), maxAge) == true
}
