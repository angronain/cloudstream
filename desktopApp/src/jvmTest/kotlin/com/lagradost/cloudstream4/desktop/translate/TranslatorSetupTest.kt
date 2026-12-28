package com.lagradost.cloudstream4.desktop.translate

import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.player.setup.DownloadException
import com.lagradost.cloudstream4.desktop.player.translate.HelperProcess
import com.lagradost.cloudstream4.desktop.player.translate.LlamaServer
import com.lagradost.cloudstream4.desktop.player.translate.PublishedFile
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorFolder
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorInstaller
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorPackage
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorSetupRunner
import com.lagradost.cloudstream4.desktop.player.translate.TranslatorState
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** With a zip like the Windows one and a small file for the model, from a server on this computer */
class TranslatorSetupTest {
    private val temp = Files.createTempDirectory("translator-setup").toFile()
    private val folder = TranslatorFolder(File(temp, "Translation"))
    private val program = zip("llama/llama-server.exe" to ByteArray(1_000) { 1 }, "llama/ggml.dll" to Random(1).nextBytes(50_000))
    private val model = Random(2).nextBytes(3_000_000)
    /** How many bytes of the model a request gets before the connection ends */
    @Volatile private var part = Int.MAX_VALUE
    @Volatile private var slow = false
    private val ranges = CopyOnWriteArrayList<String>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val isModel = exchange.requestURI.path.endsWith(".gguf")
            val all = if (isModel) model else program
            val start = exchange.requestHeaders.getFirst("Range")?.also { ranges += it }?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
            if (start > 0) exchange.responseHeaders.add("Content-Range", "bytes $start-${all.size - 1}/${all.size}")
            runCatching {
                exchange.sendResponseHeaders(if (start > 0) 206 else 200, (all.size - start).toLong())
                val end = if (isModel) minOf(all.size.toLong(), start.toLong() + part).toInt() else all.size
                for (at in start until end step 100_000) {
                    exchange.responseBody.write(all, at, minOf(100_000, end - at))
                    exchange.responseBody.flush()
                    if (slow && isModel) Thread.sleep(50)
                }
            }
            exchange.close()
        }
        executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        start()
    }

    private fun published(name: String, bytes: ByteArray) = PublishedFile(
        "http://127.0.0.1:${server.address.port}/$name", bytes.size.toLong(), MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
    )
    private val pack = TranslatorPackage(published("llama.zip", program), published("model.gguf", model), "llama-1", "llama-server.exe", 60_000)

    private fun installer(pack: TranslatorPackage = this.pack, free: Long = Long.MAX_VALUE, runs: Boolean = true) =
        TranslatorInstaller(pack, folder, isWindows = true, { free }, listOf(10, 10)) { runs }

    @AfterTest
    fun cleanUp() {
        server.stop(0)
        temp.deleteRecursively()
    }

    private fun zip(vararg files: Pair<String, ByteArray>) = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip -> files.forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes) } }
    }.toByteArray()

    @Test
    fun `both files are downloaded checked and in place`() = runBlocking {
        val progress = mutableListOf<Long?>()
        installer().install { progress += it }
        assertTrue(folder.has(pack))
        assertTrue(File(folder.dir, "llama-1/ggml.dll").isFile)
        assertEquals(pack.bytes, progress.filterNotNull().last())
        assertEquals(progress.filterNotNull(), progress.filterNotNull().sorted())
        assertEquals(setOf("llama-1", "model.gguf", "setup.lock"), folder.dir.list()!!.toSet())
    }

    @Test
    fun `an interrupted download goes on where it stopped`() = runBlocking {
        part = 1_200_000
        assertFailsWith<DownloadException.NoConnection> { TranslatorInstaller(pack, folder, isWindows = true, { Long.MAX_VALUE }, emptyList()) { true }.install {} }
        assertTrue(folder.hasProgram(pack) && !folder.hasModel(pack))
        part = Int.MAX_VALUE
        installer().install {}
        assertTrue(folder.has(pack))
        assertEquals(listOf("bytes=1200000-"), ranges.toList())
    }

    @Test
    fun `nothing wrong or too large is used`() = runBlocking {
        assertFailsWith<DownloadException.WrongFile> { installer(pack.copy(model = pack.model.copy(sha256 = "0".repeat(64)))).install {} }
        assertFalse(folder.hasModel(pack))
        folder.deleteAll()
        val space = assertFailsWith<DownloadException.NoSpace> { installer(free = 1_000_000).install {} }
        assertEquals(pack.bytes + 60_000, space.neededBytes)
        assertTrue(ranges.isEmpty())
        // The model is not downloaded for a program that cannot run it
        assertFailsWith<TranslatorInstaller.DoesNotRun> { installer(runs = false).install {} }
        assertEquals(0, folder.dir.listFiles { file -> file.name != "setup.lock" }!!.size)
        assertFailsWith<DownloadException.WrongFile> {
            val bad = zip("llama/llama-server.exe" to ByteArray(9), "llama/../../out.dll" to ByteArray(9))
            File(folder.dir, "bad.zip.part").writeBytes(bad)
            installer(pack.copy(program = published("bad.zip", bad))).install {}
        }
        assertFalse(File(temp, "out.dll").exists() || File(folder.dir, "out.dll").exists())
    }

    @Test
    fun `it can be cancelled deleted and started again`() = runBlocking {
        slow = true
        val runner = TranslatorSetupRunner(pack, folder, installer())
        assertEquals(TranslatorState.Missing, runner.state.value)
        runner.start()
        withTimeout(10_000) { runner.state.first { it is TranslatorState.Working && (it.done ?: 0) > 500_000 } }
        assertTrue(folder.wanted.exists())
        runner.delete()
        assertEquals(TranslatorState.Missing, runner.state.value)
        slow = false
        runner.start()
        withTimeout(10_000) { runner.state.first { it !is TranslatorState.Working } }
        assertEquals(TranslatorState.Ready, runner.state.value)
        assertFalse(folder.wanted.exists())
        assertIs<TranslatorState.Ready>(TranslatorSetupRunner(pack, folder, installer()).state.value)
        runner.delete()
        withTimeout(5_000) { while (folder.dir.listFiles()!!.any { it.name != "setup.lock" }) kotlinx.coroutines.delay(10) }
    }

    @Test
    fun `it is offered where it can run`() {
        val gb = 1024L * 1024 * 1024
        fun runs(os: OperatingSystem, version: String = "14.0", memory: Long = 16 * gb, processors: Int = 8) = TranslatorPackage.runsOn(os, version, memory, processors)
        assertTrue(runs(OperatingSystem.MacOS) && runs(OperatingSystem.Windows, "10.0") && runs(OperatingSystem.Linux, "6.1"))
        assertFalse(runs(OperatingSystem.MacOS, "13.2.1"))
        assertTrue(runs(OperatingSystem.MacOS, "13.3"))
        assertFalse(runs(OperatingSystem.Linux, memory = 4 * gb))
        assertTrue(runs(OperatingSystem.Windows, memory = 8 * gb - gb / 4))
        assertNull(TranslatorPackage.of(OperatingSystem.MacOS, "x86_64"))
        for ((os, arch) in listOf(OperatingSystem.MacOS to "arm64", OperatingSystem.Windows to "x86_64", OperatingSystem.Linux to "x86_64", OperatingSystem.Linux to "arm64")) {
            val real = assertNotNull(TranslatorPackage.of(os, arch))
            assertTrue(real.program.url.startsWith("https://github.com/ggml-org/llama.cpp/") && real.program.sha256.length == 64)
            assertEquals(1_348_432_160, real.model.bytes)
        }
        assertEquals(listOf(2, 4, 8), listOf(2, 8, 32).map(LlamaServer::threadsFor))
    }

    @Test
    fun `a helper ends when it is told to and says what it said`() {
        if (System.getProperty("os.name").startsWith("Windows")) return
        val helper = HelperProcess(listOf("/bin/sh", "-c", "echo hello \$NAME; exec sleep 60"), mapOf("NAME" to "you"))
        val end = System.nanoTime() + 5_000_000_000
        while (helper.output.isEmpty() && System.nanoTime() < end) Thread.sleep(10)
        assertEquals("hello you", helper.output)
        assertTrue(helper.isAlive)
        helper.kill()
        assertTrue(helper.waitFor(2_000))
        assertTrue(HelperProcess(listOf("/bin/sh", "-c", "exit 3")).waitFor(5_000))
    }
}
