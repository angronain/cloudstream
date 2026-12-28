package com.lagradost.cloudstream4.desktop.web

import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import java.io.File

/** Finds a browser made from Chromium that is installed. Windows always has Edge. */
internal object ChromiumFinder {
    fun find(os: OperatingSystem, environment: Map<String, String> = System.getenv(), exists: (String) -> Boolean = { File(it).canExecute() }): String? =
        places(os, environment).firstOrNull(exists)

    /** In the order they are tried */
    fun places(os: OperatingSystem, environment: Map<String, String>): List<String> = when (os) {
        OperatingSystem.Windows -> {
            val roots = listOf("ProgramFiles(x86)", "ProgramFiles", "ProgramW6432", "LOCALAPPDATA")
                .mapNotNull { name -> environment.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.ifBlank { null } }.distinct()
            listOf(
                "Microsoft\\Edge\\Application\\msedge.exe", "Google\\Chrome\\Application\\chrome.exe",
                "BraveSoftware\\Brave-Browser\\Application\\brave.exe", "Vivaldi\\Application\\vivaldi.exe", "Chromium\\Application\\chrome.exe",
            ).flatMap { app -> roots.map { "$it\\$app" } }
        }

        OperatingSystem.Linux -> {
            val folders = (environment["PATH"].orEmpty().split(':') + listOf("/usr/bin", "/usr/local/bin", "/snap/bin")).filter { it.startsWith("/") }.distinct()
            listOf(
                "chromium", "chromium-browser", "google-chrome-stable", "google-chrome", "microsoft-edge-stable", "microsoft-edge",
                "brave-browser", "brave-browser-stable", "vivaldi-stable", "vivaldi",
            ).flatMap { app -> folders.map { "$it/$app" } }
        }

        // Has a web view of its own, these are only for trying the code of the other systems
        OperatingSystem.MacOS -> listOf("Google Chrome", "Microsoft Edge", "Chromium", "Brave Browser", "Vivaldi")
            .map { "/Applications/$it.app/Contents/MacOS/$it" }
    }

    /** For checks of the app itself, windows are then not shown */
    val isInvisible: Boolean get() = System.getProperty("cloudstream.web.invisible") != null

    /** The property is to try the way of Windows on another system */
    fun usesPort(os: OperatingSystem): Boolean = os == OperatingSystem.Windows || System.getProperty("cloudstream.web.port") != null

    /**
     * What it is started with. The profile is an empty folder of its own, never the person's. Nothing here hides that
     * the app controls the browser.
     */
    fun arguments(os: OperatingSystem, profile: String, window: Boolean): List<String> = buildList {
        add("--user-data-dir=$profile")
        // Two pipes end the browser with the app even if it crashes. Java cannot make them on Windows, see ProcessGroup
        if (usesPort(os)) add("--remote-debugging-port=0") else add("--remote-debugging-pipe")
        addAll(
            listOf(
                "--no-first-run", "--no-default-browser-check", "--disable-extensions", "--disable-sync", "--disable-background-networking",
                "--disable-component-update", "--disable-default-apps", "--disable-breakpad", "--disable-notifications", "--deny-permission-prompts",
                "--mute-audio", "--autoplay-policy=user-gesture-required",
                // Its password store would ask for the person's keychain or wallet
                "--password-store=basic", "--use-mock-keychain",
            )
        )
        if (window && isInvisible) add("--headless=new")
        if (window) {
            // Without tabs or an address bar to type in
            add("--app=about:blank")
            add("--window-size=900,720")
        } else {
            add("--headless=new")
            add("--block-new-web-contents")
            add("--window-size=1280,800")
            add("about:blank")
        }
    }
}
