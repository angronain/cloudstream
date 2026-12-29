package com.lagradost.cloudstream4

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isBackPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.disk.DiskCache
import coil3.network.ktor3.KtorNetworkFetcherFactory
import com.lagradost.cloudstream4.compose.LocalFocusOutlineDefault
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDns
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.JsonFileStore
import com.lagradost.cloudstream4.desktop.data.KnownTitles
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.player.ActivePlayback
import com.lagradost.cloudstream4.desktop.player.AppVisibility
import com.lagradost.cloudstream4.desktop.player.StreamProxy
import com.lagradost.cloudstream4.desktop.player.translate.SharedEngine
import com.lagradost.cloudstream4.desktop.start.StartStep
import com.lagradost.cloudstream4.desktop.start.StartTimes
import com.lagradost.cloudstream4.desktop.start.StartTraining
import com.lagradost.cloudstream4.desktop.start.marksStart
import com.lagradost.cloudstream4.desktop.sync.Away
import com.lagradost.cloudstream4.desktop.together.LinkHandover
import com.lagradost.cloudstream4.desktop.together.LinkRegistration
import com.lagradost.cloudstream4.desktop.together.Together
import com.lagradost.cloudstream4.desktop.ui.App
import com.lagradost.cloudstream4.desktop.update.Updater
import com.lagradost.cloudstream4.desktop.web.WebPages
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.ui.LocalMainWindow
import com.lagradost.cloudstream4.desktop.ui.LocalWindowState
import com.lagradost.cloudstream4.desktop.ui.Navigator
import com.lagradost.cloudstream4.desktop.ui.Route
import com.lagradost.cloudstream4.desktop.ui.bringToFront
import com.lagradost.cloudstream4.desktop.ui.quickSearchKey
import com.lagradost.cloudstream4.generated.resources.Res
import com.lagradost.cloudstream4.generated.resources.app_name
import com.lagradost.cloudstream4.generated.resources.default_icon
import com.lagradost.cloudstream4.theme.CloudStreamTheme
import okio.Path.Companion.toOkioPath
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import java.io.File
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread
import kotlin.system.exitProcess

@OptIn(ExperimentalComposeUiApi::class)
fun main(args: Array<String> = emptyArray()) {
    // An invite that was clicked while the app runs already is for that one, so this one ends before it touches anything
    val link = if (AppDirs.os == OperatingSystem.MacOS) null else LinkHandover.linkIn(args)
    val handover = LinkHandover(File(AppDirs.dataDir, "links"))
    if (link != null && handover.give(link)) exitProcess(0)
    StartTimes.mark(StartStep.Main)
    // First, so everything after it is in the log file
    AppLog.install()
    System.setProperty("apple.awt.application.name", "CloudStream")
    System.setProperty("apple.awt.application.appearance", "system")
    // Reading the library takes about as long as starting the system's windows, so both go at once. Whoever needs it
    // first waits for it, as it is a single object
    thread(name = "Library", isDaemon = true) { AppData.library }
    val network = FutureTask { AppDns.install() }.also { thread(name = "Network", isDaemon = true, block = it::run) }
    AppVisibility.install()
    Thread(StreamProxy::deleteLeftovers).apply { isDaemon = true }.start()
    // Nothing may ask the internet for anything before this, and it still stops the start if it fails
    network.get()
    // Before any extension loads
    KnownTitles.install()
    WebPages.install()
    Together.install()
    if (AppDirs.os != OperatingSystem.MacOS && !StartTraining.isOn) {
        LinkRegistration.install()
        handover.listen(Together::linkClicked)
        link?.let(Together::linkClicked)
    }
    // Covers closing the window, Cmd+Q and logging out
    Runtime.getRuntime().addShutdownHook(Thread {
        ActivePlayback.saveNow()
        Together.session?.close()
        AppData.finishAccountWrites()
        JsonFileStore.flushAll()
        Away.finish()
        WebPages.shutdown()
        SharedEngine.ofApp.stop()
        Updater.installOnExitIfReady()
    })

    application {
        setSingletonImageLoaderFactory { context ->
            ImageLoader.Builder(context)
                .components { add(KtorNetworkFetcherFactory()) }
                .diskCache {
                    DiskCache.Builder()
                        .directory(AppDirs.cacheDir.resolve("images").toOkioPath())
                        .maxSizeBytes(256L * 1024 * 1024)
                        .build()
                }
                .build()
        }

        val navigator = remember { Navigator() }
        val windowState = rememberWindowState(width = 1280.dp, height = 820.dp)
        val settings by AppData.settings.collectAsState()

        Window(
            onCloseRequest = ::exitApplication,
            title = stringResource(Res.string.app_name),
            icon = painterResource(Res.drawable.default_icon),
            state = windowState,
            visible = !StartTraining.isOn,
            onPreviewKeyEvent = { event ->
                navigator.quickSearchKey(event)?.let { return@Window it }
                // Escape/Alt+Left/Cmd+[ go back everywhere except the player, which handles its own keys
                val isBack = event.type == KeyEventType.KeyDown && (
                    event.key == Key.Escape ||
                        (event.isAltPressed && event.key == Key.DirectionLeft) ||
                        (event.isMetaPressed && event.key == Key.LeftBracket)
                    )
                isBack && navigator.current !is Route.Player && navigator.back()
            },
        ) {
            LaunchedEffect(Unit) { window.minimumSize = java.awt.Dimension(800, 560) }
            LaunchedEffect(Unit) { Together.clickedLinks.collect { bringToFront(window) } }
            CloudStreamTheme(mode = settings.theme, primaryColor = settings.primaryColor) {
                CompositionLocalProvider(LocalFocusOutlineDefault provides false, LocalWindowState provides windowState, LocalMainWindow provides window) {
                    // The mouse's side back button goes back, like in a browser
                    Box(Modifier.fillMaxSize().marksStart(StartStep.Window).onPointerEvent(PointerEventType.Press) { event ->
                        if (event.buttons.isBackPressed) navigator.back()
                    }) {
                        // Everything is drawn again in the new language
                        key(settings.language) { App(navigator) }
                    }
                }
            }
        }
    }
}
