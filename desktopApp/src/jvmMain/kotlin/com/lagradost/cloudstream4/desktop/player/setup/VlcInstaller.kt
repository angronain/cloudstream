package com.lagradost.cloudstream4.desktop.player.setup

import com.lagradost.cloudstream4.desktop.data.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files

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
    urls: List<String> = pack.urls,
    private val unpacker: VlcUnpacker = VlcUnpacker.of(pack.os),
    freeBytes: (File) -> Long = File::getUsableSpace,
    retryDelaysMs: List<Long> = CheckedDownload.RETRY_DELAYS_MS,
) {
    private val dir = folder.dir
    private val archive = File(dir, "${pack.fileName}.part")
    private val download = CheckedDownload(archive, pack.bytes, pack.sha256, urls, "VLC setup", pack.unpackedBytes, freeBytes, retryDelaysMs)
    private val work = File(dir, "unpacking")

    suspend fun install(onProgress: (step: VlcSetupStep, done: Long, total: Long) -> Unit) = withContext(Dispatchers.IO) {
        try {
            Files.createDirectories(dir.toPath())
            withFolderLock(dir) {
                // Another window of the app may just have done it
                if (folder.has(pack)) return@withFolderLock
                deleteLeftovers()
                download.checkSpace()
                download.download { done -> onProgress(VlcSetupStep.Download, done, pack.bytes) }
                onProgress(VlcSetupStep.Check, 0, 0)
                download.check()
                onProgress(VlcSetupStep.Unpack, 0, 0)
                unpack()
                archive.delete()
                AppLog.log("VLC setup: ${pack.version} is ready")
            }
        } catch (e: VlcSetupException) {
            throw e
        } catch (e: DownloadException) {
            throw when (e) {
                is DownloadException.NoSpace -> VlcSetupException.NoSpace(e.neededBytes)
                is DownloadException.NoConnection -> VlcSetupException.NoConnection(e.cause)
                is DownloadException.WrongFile -> VlcSetupException.WrongFile(e.message.orEmpty())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw VlcSetupException.Failed(e.message ?: e.toString(), e)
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
        withFolderLock(dir) {
            deleteLeftovers()
            archive.delete()
        }
    }

    private suspend fun unpack() {
        try {
            Files.createDirectories(work.toPath())
            val copy = unpacker.unpack(archive, work)
            currentCoroutineContext().ensureActive()
            val target = folder.of(pack)
            target.deleteTree()
            moveIntoPlace(copy, target)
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
}
