package com.lagradost.cloudstream4.desktop.player.setup

import com.lagradost.cloudstream4.desktop.data.AppDns
import com.lagradost.cloudstream4.desktop.data.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

enum class VlcSetupStep { Download, Check, Unpack }

/** Why VLC could not be set up */
sealed class VlcSetupException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class NoSpace(val neededBytes: Long) : VlcSetupException("not enough disk space, $neededBytes bytes are needed")
    class NoConnection(cause: Throwable?) : VlcSetupException("the download did not finish: ${cause?.message}", cause)
    /** Not what VideoLAN published */
    class WrongFile(message: String) : VlcSetupException(message)
    class Failed(message: String, cause: Throwable? = null) : VlcSetupException(message, cause)
}

/**
 * Downloads one VLC, checks it, unpacks it and only then gives it its final name in [folder]. An interrupted download
 * goes on where it stopped, the next time too.
 */
internal class VlcInstaller(
    private val pack: VlcPackage,
    private val folder: VlcFolder,
    private val urls: List<String> = pack.urls,
    private val unpacker: VlcUnpacker = VlcUnpacker.of(pack.os),
    private val freeBytes: (File) -> Long = File::getUsableSpace,
    private val retryDelaysMs: List<Long> = listOf(1_000, 3_000, 10_000, 20_000),
) {
    private val dir = folder.dir
    private val archive = File(dir, "${pack.fileName}.part")
    private val work = File(dir, "unpacking")

    suspend fun install(onProgress: (step: VlcSetupStep, done: Long, total: Long) -> Unit) = withContext(Dispatchers.IO) {
        try {
            Files.createDirectories(dir.toPath())
            alone {
                // Another window of the app may just have done it
                if (folder.has(pack)) return@alone
                deleteLeftovers()
                checkSpace()
                download { done -> onProgress(VlcSetupStep.Download, done, pack.bytes) }
                onProgress(VlcSetupStep.Check, 0, 0)
                checkFile()
                onProgress(VlcSetupStep.Unpack, 0, 0)
                unpack()
                archive.delete()
                AppLog.log("VLC setup: ${pack.version} is ready")
            }
        } catch (e: VlcSetupException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw VlcSetupException.Failed(e.message ?: e.toString(), e)
        }
    }

    /** Two running apps would write into the same file. The system frees the lock of one that quit or crashed. */
    private suspend fun alone(block: suspend () -> Unit) {
        FileChannel.open(File(dir, "setup.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            while (true) {
                val lock = runCatching { channel.tryLock() }.getOrNull()
                if (lock != null) return lock.use { block() }
                delay(1_000)
            }
        }
    }

    /** What is half done, or of another version */
    private suspend fun deleteLeftovers() {
        unpacker.cleanUp(work)
        work.deleteTree()
        dir.listFiles { file -> file.name.endsWith(".part") && file != archive }.orEmpty().forEach { it.delete() }
    }

    /** Also the download, for a user who cancelled */
    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        alone {
            deleteLeftovers()
            archive.delete()
        }
    }

    private fun checkSpace() {
        val needed = pack.bytes - archive.length().coerceAtMost(pack.bytes) + pack.unpackedBytes
        if (freeBytes(dir) < needed) throw VlcSetupException.NoSpace(needed)
    }

    private suspend fun download(onProgress: (Long) -> Unit) {
        var failures = 0
        while (archive.length() != pack.bytes) {
            if (archive.length() > pack.bytes) archive.delete()
            val before = archive.length()
            onProgress(before)
            val url = urls[failures % urls.size]
            try {
                fetch(url, onProgress)
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                AppLog.log("VLC setup: download stopped at ${archive.length()} of ${pack.bytes} bytes, ${e.message}")
                // A connection that breaks now and then still gets there
                failures = if (archive.length() - before > PROGRESS_BYTES) 1 else failures + 1
                val wait = retryDelaysMs.getOrNull(failures - 1) ?: throw VlcSetupException.NoConnection(e)
                if (freeBytes(dir) < pack.bytes - archive.length()) throw VlcSetupException.NoSpace(pack.bytes - archive.length() + pack.unpackedBytes)
                delay(wait)
            }
        }
    }

    private suspend fun fetch(url: String, onProgress: (Long) -> Unit) {
        val start = archive.length()
        val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
        if (start > 0) request.header("Range", "bytes=$start-")
        val call = client.newCall(request.build())
        coroutineScope {
            // Reading blocks, only closing the connection ends it
            val watcher = launch { try { awaitCancellation() } finally { call.cancel() } }
            try {
                call.execute().use { response -> save(response, start, onProgress) }
            } catch (e: IOException) {
                if (!isActive) throw CancellationException("cancelled", e)
                throw e
            } finally {
                watcher.cancel()
            }
        }
    }

    private suspend fun save(response: Response, start: Long, onProgress: (Long) -> Unit) {
        val from = when (response.code) {
            200 -> 0L
            206 -> start.takeIf { response.header("Content-Range")?.startsWith("bytes $start-") == true } ?: throw IOException("the server sent another part")
            else -> throw IOException("the server answered ${response.code}")
        }
        // A page of a hotel's network or an error page. The checksum would tell too, but this one can be tried again.
        val length = response.body.contentLength()
        if (length >= 0 && from + length != pack.bytes) throw IOException("the server has a file of ${from + length} bytes")
        FileOutputStream(archive, from > 0).use { out ->
            val input = response.body.byteStream()
            val buffer = ByteArray(128 * 1024)
            var done = from
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                done += read
                if (done > pack.bytes) throw IOException("the server sent too much")
                out.write(buffer, 0, read)
                onProgress(done)
            }
            if (done < pack.bytes) throw IOException("the connection ended")
        }
    }

    private suspend fun checkFile() {
        val digest = MessageDigest.getInstance("SHA-256")
        archive.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        if (sha256 != pack.sha256) {
            archive.delete()
            throw VlcSetupException.WrongFile("the download has the checksum $sha256 and not ${pack.sha256}")
        }
    }

    private suspend fun unpack() {
        try {
            Files.createDirectories(work.toPath())
            val copy = unpacker.unpack(archive, work)
            currentCoroutineContext().ensureActive()
            val target = folder.of(pack)
            target.deleteTree()
            move(copy, target)
            if (!folder.has(pack)) {
                target.deleteTree()
                throw VlcSetupException.WrongFile("the download has no VLC for ${pack.arch}")
            }
        } catch (e: VlcSetupException.WrongFile) {
            archive.delete()
            throw e
        } finally {
            unpacker.cleanUp(work)
            work.deleteTree()
        }
    }

    /** A virus scanner may still have the new files open for a moment */
    private suspend fun move(from: File, to: File) {
        repeat(MOVE_TRIES - 1) {
            if (runCatching { Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE) }.isSuccess) return
            delay(1_000)
        }
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }

    private companion object {
        const val PROGRESS_BYTES = 1024L * 1024
        const val MOVE_TRIES = 5

        /** Not the app's own client: this one refuses wrong certificates and never leaves HTTPS */
        val client: OkHttpClient by lazy {
            OkHttpClient.Builder().dns(AppDns).followSslRedirects(false)
                .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
        }
    }
}
