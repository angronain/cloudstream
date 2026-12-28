import java.util.concurrent.TimeUnit

/*
 * A faster start: the app brings an archive of the classes a start needs, made while it is packaged. Without one Java
 * reads and checks 12,000 classes from the jars at every start, with it they are mapped into memory as they are.
 *
 * The archive is the bundled Java's own default one (classes.jsa next to its libjvm), so the app needs no option for it.
 * Java compares it with itself and with the app's jars at every start, and goes on without when anything does not fit.
 * It belongs to exactly this app and this Java, so it is updated with them, works where nobody may write, and is part
 * of what is signed on macOS.
 *
 * Nothing in here can fail the build. Whatever goes wrong, the app is packaged without an archive, as it was before.
 */
val isMac = System.getProperty("os.name").lowercase().contains("mac")
val isWindows = System.getProperty("os.name").lowercase().contains("win")
val work = layout.buildDirectory.dir("start-archive").get().asFile
val appImages = layout.buildDirectory.dir("compose/binaries/main/app").get().asFile
val runtimeImage = layout.buildDirectory.dir("compose/tmp/main/runtime").get().asFile
val isWanted = findProperty("startArchive")?.toString() != "false"

fun run(what: String, seconds: Long, command: List<String>, environment: Map<String, String> = emptyMap()): String {
    val log = File(work, "$what.log")
    val process = ProcessBuilder(command).directory(work).redirectErrorStream(true).redirectOutput(log)
        .apply { environment().putAll(environment) }.start()
    process.outputStream.close()
    if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        error("$what took longer than $seconds seconds")
    }
    check(process.exitValue() == 0) { "$what ended with ${process.exitValue()}: ${log.readText().takeLast(500)}" }
    return log.readText()
}

fun serverFolder(java: File): File =
    java.walk().first { it.name == "jvm.dll" || it.name == "libjvm.so" || it.name == "libjvm.dylib" }.parentFile

/** @return the finished and checked archive for the app in [image] */
fun makeStartArchive(image: File): File {
    val config = image.walk().first { it.name == "CloudStream.cfg" }
    val app = config.parentFile
    val lines = config.readLines()
    fun values(key: String, folder: File) =
        lines.filter { it.startsWith("$key=") }.map { it.substringAfter('=').replace("\$APPDIR", folder.path) }
    fun classPath(folder: File) = values("app.classpath", folder).joinToString(File.pathSeparator)

    // The bundled Java has no java command, so a copy of it gets the one of the JDK it was made from
    val java = File(work, "java")
    image.walk().first { it.name == "modules" && it.parentFile.name == "lib" }.parentFile.parentFile.copyRecursively(java)
    val command = File(java, if (isWindows) "bin/java.exe" else "bin/java")
    File(System.getProperty("java.home"), "bin/${command.name}").copyTo(command, overwrite = true)
    command.setExecutable(true)
    val options = values("java-options", app)

    // A start without a window, in a home folder of its own, that reaches nothing on the internet. See StartTraining
    val home = File(work, "home").apply { mkdirs() }.canonicalFile
    val classes = File(work, "classes.lst")
    val needsDisplay = !isMac && !isWindows && System.getenv("DISPLAY").isNullOrBlank()
    val display = if (needsDisplay && System.getenv("PATH").orEmpty().split(':').any { File(it, "xvfb-run").canExecute() }) listOf("xvfb-run", "-a") else emptyList()
    val nowhere = listOf("http", "https").flatMap { listOf("-D$it.proxyHost=127.0.0.1", "-D$it.proxyPort=9") }
    run(
        "training", 120,
        display + command.path + options + nowhere + listOf(
            "-XX:DumpLoadedClassList=${classes.path}", "-Dapple.awt.UIElement=true",
            "-Duser.home=${home.path}", "-Dcloudstream.training=${home.path}",
            "-cp", classPath(app), "com.lagradost.cloudstream4.desktop.start.StartTraining",
        ),
        listOf("HOME", "APPDATA", "LOCALAPPDATA", "XDG_DATA_HOME", "XDG_CACHE_HOME").associateWith { home.path },
    )
    val count = classes.useLines { all -> all.count { it.startsWith("com/lagradost/") || it.startsWith("androidx/compose/") } }
    check(count > 1000) { "the training only got to $count classes of the app" }

    // Java notes when each jar was changed and refuses the archive if that is another time later, and no installer keeps
    // the times. Java 21, which the releases bring, does not compare a time of 0. Later ones do, sign-dmg.sh sets it again
    val jars = app.listFiles().orEmpty().filter { it.extension == "jar" }
    jars.forEach { it.setLastModified(0) }
    val archive = File(work, "classes.jsa")
    run("dump", 240, listOf(command.path, "-Xshare:dump") + options + listOf("-XX:SharedClassListFile=${classes.path}", "-XX:SharedArchiveFile=${archive.path}", "-cp", classPath(app)))
    // Some versions of Java make it read-only, which is in the way of the next build on Windows
    archive.setWritable(true)

    // As if it was installed somewhere else. With -Xshare:on Java stops instead of going on without the archive
    val installed = File(work, "installed app").apply { mkdirs() }
    val isTimeSetAgain = isMac && Runtime.version().feature() > 21
    jars.forEach { jar -> jar.copyTo(File(installed, jar.name)).also { if (isTimeSetAgain) it.setLastModified(0) } }
    archive.copyTo(File(serverFolder(java), "classes.jsa"), overwrite = true)
    val about = run("check", 60, listOf(command.path, "-Xshare:on") + values("java-options", installed) + listOf("-cp", classPath(installed), "-version"))
    check("sharing" in about) { "Java does not use it: ${about.takeLast(500)}" }
    logger.lifecycle("Start archive: $count classes of the app and what they need, ${archive.length() / 1_000_000} MB")
    return archive
}

tasks.matching { it.name == "createDistributable" }.configureEach {
    inputs.property("startArchive", isWanted)
    // Tried again when it did not work the last time
    outputs.upToDateWhen { !isWanted || runCatching { File(serverFolder(appImages), "classes.jsa").exists() }.getOrDefault(false) }
    doLast {
        // The dmg is made from the app image. The other installers are made from the jars and the runtime, both the same
        val runtimes = if (isMac) listOf(appImages) else listOf(appImages, runtimeImage)
        try {
            work.deleteRecursively()
            if (isWanted) {
                work.mkdirs()
                val archive = makeStartArchive(appImages)
                runtimes.forEach { archive.copyTo(File(serverFolder(it), "classes.jsa"), overwrite = true) }
            }
        } catch (t: Throwable) {
            // A part of one is worse than none
            runCatching { runtimes.forEach { File(serverFolder(it), "classes.jsa").delete() } }
            logger.error("No start archive, the app starts slower: $t")
            if (System.getenv("GITHUB_ACTIONS") == "true") println("::warning title=No start archive::The app starts slower. ${t.toString().replace(Regex("\\s+"), " ")}")
        }
        // Keeps the logs
        runCatching { listOf("java", "installed app", "home").forEach { File(work, it).deleteRecursively() } }
    }
}

// So the archive is in the runtime before these take it. On macOS the dmg is made from the app image anyway
if (!isMac) tasks.matching { it.name in setOf("packageMsi", "packageExe", "packageDeb", "packageRpm") }.configureEach { dependsOn("createDistributable") }
