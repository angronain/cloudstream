package com.lagradost.cloudstream4.desktop

import com.lagradost.cloudstream4.desktop.data.AppDirs
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files

/**
 * The home folder of tests that need the app's data, never that of whoever runs them. One for all of them: the data
 * is loaded once per run, by the first test that uses it.
 */
internal object TestHome {
    private val dir: File = Files.createTempDirectory("cloudstream-test").toFile().apply { deleteOnExit() }

    /** Call before anything else touches the app's data */
    fun use() {
        System.setProperty("user.home", dir.path)
        // Gradle has a home of its own for tests, which another test may have loaded the data from
        val isTestData = AppDirs.dataDir.path.let { it.startsWith(dir.path) || "test-home" in it }
        assumeTrue("AppData was loaded from the real home folder", isTestData)
    }
}
