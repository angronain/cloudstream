package com.lagradost.cloudstream4.desktop.start

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import com.lagradost.cloudstream4.compose.LocalFocusOutlineDefault
import com.lagradost.cloudstream4.desktop.data.AppData
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.ui.App
import com.lagradost.cloudstream4.desktop.ui.LocalWindowState
import com.lagradost.cloudstream4.desktop.ui.Navigator
import com.lagradost.cloudstream4.theme.CloudStreamTheme
import java.awt.GraphicsEnvironment
import java.awt.Window
import java.io.File
import java.nio.ByteBuffer
import javax.net.ssl.SSLContext
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * A start of the app on the computer that builds it, so Java can write down which classes a start needs. The installers
 * bring an archive of them, see makeStartArchive in build.gradle.kts. It has an empty home folder of its own and shows
 * no window. Classes it misses are only loaded the slow way, so it does not have to be complete.
 */
object StartTraining {
    /** The home folder made for it. Never set in the installed app */
    private val home: String? = System.getProperty("cloudstream.training")?.takeIf { it.isNotBlank() }

    val isOn: Boolean get() = home != null

    @JvmStatic
    fun main(args: Array<String>) {
        val folder = File(home ?: return).canonicalFile
        // Never with the data of a person, whatever went wrong before this
        check(AppDirs.dataDir.canonicalFile.startsWith(folder) && AppDirs.cacheDir.canonicalFile.startsWith(folder)) { "Not in the training's own folder" }
        check(!File(AppDirs.dataDir, "data.json").exists()) { "The training's folder is not empty" }
        File(AppDirs.dataDir, "data.json").writeText(LIBRARY)

        // What was written down so far is good enough when something hangs
        thread(isDaemon = true) {
            Thread.sleep(TIME_LIMIT_MS)
            Runtime.getRuntime().halt(0)
        }
        if (!GraphicsEnvironment.isHeadless()) {
            thread(isDaemon = true) { com.lagradost.cloudstream4.main() }
            attempt("window") { prepareHiddenWindow() }
        }
        attempt("connection") { beginConnection() }
        attempt("picture") { SwingUtilities.invokeAndWait { drawScreen() } }
        exitProcess(0)
    }

    private fun attempt(what: String, block: () -> Unit) = runCatching(block).onFailure { println("Training: no $what, $it") }

    /** Everything of a window but showing it */
    private fun prepareHiddenWindow() {
        val until = System.currentTimeMillis() + WINDOW_WAIT_MS
        while (Window.getWindows().isEmpty() && System.currentTimeMillis() < until) Thread.sleep(50)
        SwingUtilities.invokeAndWait { Window.getWindows().forEach { it.addNotify() } }
        // Loads its extensions and the like meanwhile
        Thread.sleep(SETTLE_MS)
    }

    /** What an https request begins with. Nothing is sent */
    private fun beginConnection() {
        val engine = SSLContext.getDefault().createSSLEngine("none.invalid", 443).apply { useClientMode = true }
        engine.beginHandshake()
        engine.wrap(ByteBuffer.allocate(0), ByteBuffer.allocate(engine.session.packetBufferSize))
    }

    /** The first screen, drawn into memory */
    private fun drawScreen() {
        val scene = ImageComposeScene(1280, 820, Density(1f)) {
            val settings = AppData.settings.value
            CloudStreamTheme(mode = settings.theme, primaryColor = settings.primaryColor) {
                CompositionLocalProvider(
                    LocalFocusOutlineDefault provides false,
                    LocalWindowState provides rememberWindowState(width = 1280.dp, height = 820.dp),
                ) { App(Navigator()) }
            }
        }
        // A second of the fade-ins and loading bars too
        try {
            for (frame in 0L until 30L) scene.render(frame * 33_000_000L).close()
        } finally {
            scene.close()
        }
    }

    private const val TIME_LIMIT_MS = 60_000L
    private const val WINDOW_WAIT_MS = 20_000L
    private const val SETTLE_MS = 2_000L

    /** A bit of everything Home shows. The addresses do not exist, and nothing is asked for on the internet */
    internal val LIBRARY = """
        {
          "settings": {"checkForUpdates": false, "autoUpdate": false, "newEpisodeChecks": false, "recommendations": false, "upcomingEpisodes": false, "yearlyRecap": false},
          "history": [
            {"media": {"name": "A show", "url": "https://show.invalid/1", "apiName": "None", "type": "TvSeries", "year": 2020, "posterUrl": "https://show.invalid/1.jpg"}, "episodeName": "One", "episodeData": "1", "season": 1, "episode": 1, "positionMs": 600000, "durationMs": 1200000, "updatedAt": 1700000000000},
            {"media": {"name": "A movie", "url": "https://movie.invalid/1", "apiName": "None", "type": "Movie", "year": 2021}, "episodeData": "2", "positionMs": 600000, "durationMs": 6000000, "updatedAt": 1700000000000}
          ],
          "positions": {"1": {"positionMs": 600000, "durationMs": 1200000, "updatedAt": 1700000000000, "mediaUrl": "https://show.invalid/1"}},
          "bookmarks": [{"name": "Another movie", "url": "https://movie.invalid/2", "apiName": "None", "type": "Movie", "year": 2019}],
          "watchLists": {"https://movie.invalid/2": "PlanToWatch"},
          "ratings": {"https://movie.invalid/1": {"media": {"name": "A movie", "url": "https://movie.invalid/1", "apiName": "None", "type": "Movie"}, "stars": 4.0, "updatedAt": 1700000000000}},
          "repositories": [{"name": "None", "url": "https://repository.invalid/repo.json"}]
        }
    """.trimIndent()
}
