package com.lagradost.cloudstream4.desktop.setup

import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.player.setup.NativeArch
import com.lagradost.cloudstream4.desktop.player.setup.VlcFolder
import com.lagradost.cloudstream4.desktop.player.setup.VlcInstaller
import com.lagradost.cloudstream4.desktop.player.setup.VlcPackage
import com.lagradost.cloudstream4.desktop.player.setup.VlcSetupException
import com.lagradost.cloudstream4.desktop.player.setup.VlcSetupRunner
import com.lagradost.cloudstream4.desktop.player.setup.VlcSetupState
import com.lagradost.cloudstream4.desktop.player.setup.WindowsVlcUnpacker
import com.lagradost.cloudstream4.desktop.player.setup.WindowsVlcUnpacker.Signature
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

/** With the Windows zip, which unpacks the same on every system, from a server on this computer */
class VlcSetupTest {
    private val temp = Files.createTempDirectory("vlc-setup").toFile()
    private val folder = VlcFolder(File(temp, "VLC"), OperatingSystem.Windows, "x86_64")
    private val archive = zip("vlc-9.9.9/libvlc.dll" to library(0x8664), "vlc-9.9.9/libvlccore.dll" to library(0x8664), "vlc-9.9.9/plugins/codec/a.dll" to Random(1).nextBytes(400_000))
    private val pack = packageOf(archive)

    /** What the server does with a request that starts at a byte, null sends everything as asked */
    private var answer: ((start: Int) -> ByteArray)? = null
    private val ranges = CopyOnWriteArrayList<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            ranges += range ?: "all"
            val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
            val bytes = answer?.invoke(start) ?: archive.copyOfRange(start, archive.size)
            if (start > 0) exchange.responseHeaders.add("Content-Range", "bytes $start-${archive.size - 1}/${archive.size}")
            // Says how much there should be, and may close before that
            runCatching {
                exchange.sendResponseHeaders(if (start > 0) 206 else 200, (archive.size - start).toLong())
                exchange.responseBody.write(bytes)
                exchange.responseBody.flush()
            }
            exchange.close()
        }
        executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        start()
    }

    @AfterTest
    fun cleanUp() {
        server.stop(0)
        temp.deleteRecursively()
    }

    private fun packageOf(bytes: ByteArray) = VlcPackage(
        "9.9.9", "x86_64", OperatingSystem.Windows, "9.9.9/win64/vlc-9.9.9-win64.zip", bytes.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }, 1_000_000,
    )

    private fun installer(pack: VlcPackage = this.pack, free: Long = Long.MAX_VALUE, signature: Signature? = null) = VlcInstaller(
        pack, folder, listOf("http://127.0.0.1:${server.address.port}/vlc.zip"), WindowsVlcUnpacker { signature }, { free }, listOf(10, 10),
    )

    private fun runner(installer: VlcInstaller = installer(), hasSystemVlc: Boolean = false, lookAgain: () -> Unit = {}) =
        VlcSetupRunner(pack, folder, { hasSystemVlc }, lookAgain, installer)

    private fun install(installer: VlcInstaller) = runBlocking { installer.install { _, _, _ -> } }

    private fun files() = folder.dir.list().orEmpty().toSet() - "setup.lock"

    @Test
    fun aGoodDownloadIsUnpackedAndLeavesNothingElse() {
        install(installer())
        assertEquals(setOf("9.9.9-x86_64"), files())
        assertEquals(folder.of(pack), folder.libraries())
        assertTrue(File(folder.of(pack), "plugins/codec/a.dll").isFile)
    }

    @Test
    fun aWrongChecksumIsDeletedAndNeverUnpacked() {
        answer = { archive.clone().also { it[1000] = (it[1000] + 1).toByte() } }
        assertFailsWith<VlcSetupException.WrongFile> { install(installer()) }
        assertEquals(emptySet(), files())
        assertNull(folder.libraries())
    }

    @Test
    fun aDownloadThatBreaksOffGoesOnWhereItStopped() {
        answer = { start -> archive.copyOfRange(start, minOf(start + 150_000, archive.size)) }
        install(VlcInstaller(pack, folder, listOf("http://127.0.0.1:${server.address.port}/"), WindowsVlcUnpacker { null }, { Long.MAX_VALUE }, List(9) { 10 }))
        assertEquals("all", ranges.first())
        assertTrue(ranges.size > 1 && ranges.drop(1).all { it.startsWith("bytes=") })
        assertTrue(folder.has(pack))
    }

    @Test
    fun aDownloadThatFailsIsKeptForTheNextTimeButNotUsed() {
        answer = { start -> if (start == 0) archive.copyOfRange(0, 100_000) else ByteArray(0) }
        assertFailsWith<VlcSetupException.NoConnection> { install(installer()) }
        assertEquals(setOf("vlc-9.9.9-win64.zip.part"), files())
        assertNull(folder.libraries())
        answer = null
        ranges.clear()
        install(installer())
        assertEquals(listOf("bytes=100000-"), ranges.toList())
        assertTrue(folder.has(pack))
    }

    @Test
    fun nothingIsDownloadedWithoutTheSpaceForIt() {
        val error = assertFailsWith<VlcSetupException.NoSpace> { install(installer(free = 1_000_000)) }
        assertEquals(1_000_000L + archive.size, error.neededBytes)
        assertTrue(ranges.isEmpty())
    }

    @Test
    fun aWrongSignatureOrProcessorIsDeleted() {
        assertFailsWith<VlcSetupException.WrongFile> { install(installer(signature = Signature("HashMismatch", "CN=VideoLAN, O=VideoLAN"))) }
        assertEquals(emptySet(), files())
        val other = zip("vlc/libvlc.dll" to library(0x14c), "vlc/libvlccore.dll" to library(0x14c))
        assertFailsWith<VlcSetupException.WrongFile> {
            install(VlcInstaller(packageOf(other), folder, listOf(serve(other)), WindowsVlcUnpacker { null }, { Long.MAX_VALUE }, listOf(10)))
        }
        assertEquals(emptySet(), files())
    }

    @Test
    fun nothingIsWrittenOutsideTheFolder() {
        val bad = zip("vlc/libvlc.dll" to library(0x8664), "vlc/../../../out.dll" to ByteArray(1))
        assertFailsWith<VlcSetupException.WrongFile> {
            install(VlcInstaller(packageOf(bad), folder, listOf(serve(bad)), WindowsVlcUnpacker { null }, { Long.MAX_VALUE }, listOf(10)))
        }
        assertFalse(temp.walk().any { it.name == "out.dll" })
    }

    @Test
    fun cancellingDeletesTheDownloadAndIsRemembered() = runBlocking<Unit> {
        // Sends the start and then nothing
        answer = { Thread.sleep(3_000); ByteArray(0) }
        val setup = runner()
        setup.startIfNeeded()
        assertIs<VlcSetupState.Working>(setup.state.value)
        withTimeout(5_000) { while (ranges.isEmpty()) kotlinx.coroutines.delay(10) }
        setup.cancel()
        assertEquals(VlcSetupState.Cancelled, setup.state.value)
        withTimeout(2_000) { while (files() != setOf("stopped.txt")) kotlinx.coroutines.delay(10) }
        // Another start of the app
        val next = runner()
        next.startIfNeeded()
        assertEquals(VlcSetupState.Idle, next.state.value)
        // The user asks for it
        answer = null
        next.start()
        withTimeout(5_000) { next.state.first { it == VlcSetupState.Ready } }
        assertTrue(folder.has(pack))
    }

    @Test
    fun aRefusedVersionIsNotDownloadedAgainByItself() = runBlocking<Unit> {
        answer = { archive.clone().also { it[1000] = (it[1000] + 1).toByte() } }
        val setup = runner()
        setup.startIfNeeded()
        assertIs<VlcSetupException.WrongFile>(withTimeout(5_000) { setup.state.first { it is VlcSetupState.Failed } as VlcSetupState.Failed }.reason)
        val next = runner()
        next.startIfNeeded()
        assertEquals(VlcSetupState.Idle, next.state.value)
        assertFalse(folder.isStopped("9.9.10"))
    }

    @Test
    fun itOnlyStartsWithoutAVlcAndLooksForItAfterwards() = runBlocking<Unit> {
        var looked = 0
        val withVlc = runner(hasSystemVlc = true)
        withVlc.startIfNeeded()
        assertEquals(VlcSetupState.Idle, withVlc.state.value)
        val setup = runner(lookAgain = { looked++ })
        setup.startIfNeeded()
        withTimeout(5_000) { setup.state.first { it == VlcSetupState.Ready } }
        assertEquals(1, looked)
        val next = runner()
        next.startIfNeeded()
        assertEquals(VlcSetupState.Idle, next.state.value)
        assertEquals(1, ranges.size)
    }

    @Test
    fun theNewestCompleteCopyForThisProcessorIsUsed() {
        fun copy(name: String, machine: Int = 0x8664) = File(folder.dir, name).also {
            it.mkdirs()
            File(it, "libvlc.dll").writeBytes(library(machine))
        }
        copy("3.0.9-x86_64")
        val newest = copy("3.0.24-x86_64")
        copy("3.0.30-arm64")
        copy("3.0.31-x86_64", 0xAA64)
        copy("unpacking")
        File(folder.dir, "3.0.40-x86_64").mkdirs()
        assertEquals(newest, folder.libraries())
        folder.deleteOldCopies()
        assertEquals(setOf("3.0.24-x86_64", "unpacking"), files())
    }

    @Test
    fun everyPackageIsAnOfficialOneWithAChecksum() {
        for ((os, arch) in listOf(OperatingSystem.MacOS to "arm64", OperatingSystem.MacOS to "x86_64", OperatingSystem.Windows to "x86_64")) {
            val pack = assertNotNull(VlcPackage.of(os, arch))
            assertTrue(Regex("[0-9a-f]{64}").matches(pack.sha256))
            assertTrue(pack.urls.all { it.startsWith("https://get.videolan.org/vlc/${VlcPackage.VERSION}/") || it.startsWith("https://download.videolan.org/") })
        }
        assertNull(VlcPackage.of(OperatingSystem.Linux, "x86_64"))
        assertNull(VlcPackage.of(OperatingSystem.Windows, "arm64"))
    }

    @Test
    fun aSignatureThatIsThereMustBeVideoLans() {
        fun check(status: String, signer: String) = WindowsVlcUnpacker.isAcceptable(Signature(status, signer))
        assertTrue(check("Valid", "CN=VideoLAN, O=VideoLAN, L=Paris, C=FR"))
        assertFalse(check("Valid", "CN=Somebody, O=VideoLANs, C=US"))
        assertFalse(check("Valid", "CN=VideoLAN, O=Somebody"))
        assertFalse(check("HashMismatch", "CN=VideoLAN, O=VideoLAN"))
        assertFalse(check("NotTrusted", "CN=VideoLAN, O=VideoLAN"))
        // The checksum was right already
        assertTrue(check("NotSigned", ""))
        assertTrue(WindowsVlcUnpacker.isAcceptable(null))
        assertEquals(Signature("Valid", "CN=VideoLAN, O=VideoLAN"), WindowsVlcUnpacker.parseSignature("warning\r\nsignature|Valid|CN=VideoLAN, O=VideoLAN\r\n"))
        assertNull(WindowsVlcUnpacker.parseSignature("blocked by your administrator"))
    }

    @Test
    fun theProcessorIsReadFromTheHeader() {
        fun of(bytes: ByteArray) = File(temp, "library").also { it.writeBytes(bytes) }.let(NativeArch::of)
        assertEquals(setOf("x86_64"), of(library(0x8664)))
        assertEquals(setOf("arm64"), of(library(0xAA64)))
        assertEquals(setOf("arm64"), of(ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN).putInt(0xFEEDFACF.toInt()).putInt(0x0100000C).array()))
        assertEquals(
            setOf("x86_64", "arm64"),
            of(ByteBuffer.allocate(64).putInt(0xCAFEBABE.toInt()).putInt(2).putInt(0x01000007).putInt(3).putInt(0).putInt(0).putInt(0).putInt(0x0100000C).array()),
        )
        assertEquals(emptySet(), of("text".toByteArray()))
    }

    private fun serve(bytes: ByteArray): String {
        server.createContext("/${bytes.size}") { exchange ->
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        return "http://127.0.0.1:${server.address.port}/${bytes.size}"
    }

    /** The start of a Windows library for a processor */
    private fun library(machine: Int): ByteArray = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
        .putShort(0, 0x5A4D).putInt(0x3c, 0x80).putInt(0x80, 0x4550).putShort(0x84, machine.toShort()).array()

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            files.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
            }
        }
    }.toByteArray()
}
