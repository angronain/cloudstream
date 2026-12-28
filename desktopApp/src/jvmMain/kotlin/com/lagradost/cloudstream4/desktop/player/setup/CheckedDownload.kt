package com.lagradost.cloudstream4.desktop.player.setup

import com.lagradost.cloudstream4.desktop.data.AppDns
import com.lagradost.cloudstream4.desktop.data.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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

/** Why a file could not be downloaded */
internal sealed class DownloadException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class NoSpace(val neededBytes: Long) : DownloadException("not enough disk space, $neededBytes bytes are needed")
    class NoConnection(cause: Throwable?) : DownloadException("the download did not finish: ${cause?.message}", cause)
    /** Not what was published */
    class WrongFile(message: String) : DownloadException(message)
}

/** Downloads one file whose size and checksum are known to [file]. An interrupted download goes on where it stopped, the next time too. */
internal class CheckedDownload(
    val file: File,
    private val bytes: Long,
    private val sha256: String,
    private val urls: List<String>,
    /** For the log */
    private val name: String,
    /** What else has to fit on the disk after it */
    private val spareBytes: Long = 0,
    private val freeBytes: (File) -> Long = File::getUsableSpace,
    private val retryDelaysMs: List<Long> = RETRY_DELAYS_MS,
) {
    /** What is still missing on the disk for it, before anything is downloaded */
    fun checkSpace() {
        val needed = bytes - file.length().coerceAtMost(bytes) + spareBytes
        if (freeBytes(file.parentFile) < needed) throw DownloadException.NoSpace(needed)
    }

    suspend fun download(onProgress: (Long) -> Unit) {
        var failures = 0
        while (file.length() != bytes) {
            if (file.length() > bytes) file.delete()
            val before = file.length()
            onProgress(before)
            val url = urls[failures % urls.size]
            try {
                fetch(url, onProgress)
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                AppLog.log("$name: download stopped at ${file.length()} of $bytes bytes, ${e.message}")
                // A connection that breaks now and then still gets there
                failures = if (file.length() - before > PROGRESS_BYTES) 1 else failures + 1
                val wait = retryDelaysMs.getOrNull(failures - 1) ?: throw DownloadException.NoConnection(e)
                val missing = bytes - file.length()
                if (freeBytes(file.parentFile) < missing) throw DownloadException.NoSpace(missing + spareBytes)
                delay(wait)
            }
        }
    }

    private suspend fun fetch(url: String, onProgress: (Long) -> Unit) {
        val start = file.length()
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
        if (length >= 0 && from + length != bytes) throw IOException("the server has a file of ${from + length} bytes")
        FileOutputStream(file, from > 0).use { out ->
            val input = response.body.byteStream()
            val buffer = ByteArray(128 * 1024)
            var done = from
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                done += read
                if (done > bytes) throw IOException("the server sent too much")
                out.write(buffer, 0, read)
                onProgress(done)
            }
            if (done < bytes) throw IOException("the connection ended")
        }
    }

    /** Deletes a file that is not the one that was published */
    suspend fun check() {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val found = digest.digest().joinToString("") { "%02x".format(it) }
        if (found != sha256) {
            file.delete()
            throw DownloadException.WrongFile("the download has the checksum $found and not $sha256")
        }
    }

    companion object {
        private const val PROGRESS_BYTES = 1024L * 1024
        val RETRY_DELAYS_MS = listOf<Long>(1_000, 3_000, 10_000, 20_000)

        /** Not the app's own client: this one refuses wrong certificates and never leaves HTTPS */
        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder().dns(AppDns).followSslRedirects(false)
                .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
        }
    }
}

/** Two running apps would write into the same files. The system frees the lock of one that quit or crashed. */
internal suspend fun <T> withFolderLock(dir: File, block: suspend () -> T): T =
    FileChannel.open(File(dir, "setup.lock").toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
        var lock = runCatching { channel.tryLock() }.getOrNull()
        while (lock == null) {
            delay(1_000)
            lock = runCatching { channel.tryLock() }.getOrNull()
        }
        lock.use { block() }
    }

/** A virus scanner may still have the new files open for a moment */
internal suspend fun moveIntoPlace(from: File, to: File) {
    repeat(MOVE_TRIES - 1) {
        if (runCatching { Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE) }.isSuccess) return
        delay(1_000)
    }
    Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
}

private const val MOVE_TRIES = 5
