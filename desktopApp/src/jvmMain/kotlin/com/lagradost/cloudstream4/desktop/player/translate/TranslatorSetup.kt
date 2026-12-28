package com.lagradost.cloudstream4.desktop.player.translate

import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.lagradost.cloudstream4.desktop.player.setup.CheckedDownload
import com.lagradost.cloudstream4.desktop.player.setup.DownloadException
import com.lagradost.cloudstream4.desktop.player.setup.deleteTree
import com.lagradost.cloudstream4.desktop.player.setup.moveIntoPlace
import com.lagradost.cloudstream4.desktop.player.setup.tool
import com.lagradost.cloudstream4.desktop.player.setup.withFolderLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

/** Downloads what a [TranslatorPackage] says. The program comes first and has to run here before the large model does. */
internal class TranslatorInstaller(
    private val pack: TranslatorPackage,
    private val folder: TranslatorFolder,
    private val isWindows: Boolean = AppDirs.os == OperatingSystem.Windows,
    private val freeBytes: (File) -> Long = File::getUsableSpace,
    private val retryDelaysMs: List<Long> = CheckedDownload.RETRY_DELAYS_MS,
    private val runs: suspend (File) -> Boolean = ::startsHere,
) {
    /** It was downloaded and cannot be used on this computer */
    class DoesNotRun : Exception("the engine does not run on this computer")

    private val dir = folder.dir
    private val work = File(dir, "unpacking")

    private fun part(file: PublishedFile) = File(dir, "${file.name}.part")
    private fun download(file: PublishedFile, spareBytes: Long = 0) =
        CheckedDownload(part(file), file.bytes, file.sha256, listOf(file.url), "Translation", spareBytes, freeBytes, retryDelaysMs)

    /** [onProgress] gets the bytes that are here of both files, or null while they are checked and unpacked */
    suspend fun install(onProgress: (Long?) -> Unit) = withContext(Dispatchers.IO) {
        Files.createDirectories(dir.toPath())
        withFolderLock(dir) {
            work.deleteTree()
            // Of another version
            val kept = setOf(pack.folderName, pack.model.name, part(pack.program).name, part(pack.model).name, folder.wanted.name, folder.noGraphics.name, "setup.lock")
            dir.listFiles { file -> file.name !in kept }.orEmpty().forEach { it.deleteTree() }
            if (!folder.hasProgram(pack)) {
                // Both have to fit, or the first one is downloaded for nothing
                val modelBytes = if (folder.hasModel(pack)) 0 else pack.model.bytes - part(pack.model).length().coerceAtMost(pack.model.bytes)
                val program = download(pack.program, pack.unpackedBytes + modelBytes)
                program.checkSpace()
                program.download { onProgress(it) }
                onProgress(null)
                program.check()
                unpack(program.file)
            }
            if (!folder.hasModel(pack)) {
                val model = download(pack.model)
                model.checkSpace()
                model.download { onProgress(pack.program.bytes + it) }
                onProgress(null)
                model.check()
                moveIntoPlace(model.file, folder.model(pack))
            }
            AppLog.log("Translation: $LLAMA and the model are ready")
        }
    }

    private suspend fun unpack(archive: File) {
        val copy = File(work, "copy")
        try {
            Files.createDirectories(copy.toPath())
            if (isWindows) unzip(archive, copy) else {
                // The system's own, it keeps the links and what may be run
                val (code, said) = tool("tar", "-xzf", archive.path, "-C", copy.path, "--strip-components=1")
                if (code != 0) throw DownloadException.WrongFile("the engine could not be unpacked: $said")
            }
            val executable = File(copy, pack.executable)
            if (!executable.isFile) throw DownloadException.WrongFile("the download has no ${pack.executable}")
            if (!runs(executable)) throw DoesNotRun()
            File(dir, pack.folderName).deleteTree()
            moveIntoPlace(copy, File(dir, pack.folderName))
        } finally {
            // Not kept when it was wrong either, another try gets a new one
            if (currentCoroutineContext()[Job]?.isCancelled != true) archive.delete()
            work.deleteTree()
        }
    }

    private suspend fun unzip(archive: File, target: File) = ZipFile(archive).use { zip ->
        // Some have everything in one folder
        val root = zip.entries().asSequence().map { it.name.replace('\\', '/') }.firstOrNull { it.substringAfterLast('/') == pack.executable }?.removeSuffix(pack.executable).orEmpty()
        for (entry in zip.entries()) {
            currentCoroutineContext().ensureActive()
            val name = entry.name.replace('\\', '/')
            if (entry.isDirectory || !name.startsWith(root)) continue
            val file = File(target, name.removePrefix(root))
            if (!file.toPath().normalize().startsWith(target.toPath().normalize())) throw DownloadException.WrongFile("the download has a file outside its folder")
            file.parentFile.mkdirs()
            zip.getInputStream(entry).use { input -> file.outputStream().use { input.copyTo(it) } }
        }
    }

    private companion object {
        const val LLAMA = "llama.cpp ${TranslatorPackage.LLAMA_VERSION}"

        /** An older Linux may lack a library it needs */
        suspend fun startsHere(program: File): Boolean {
            val (code, said) = tool(program.path, "--version")
            if (code != 0) AppLog.log("Translation: the engine does not run here, $said")
            return code == 0
        }
    }
}

internal sealed interface TranslatorState {
    /** Not on this computer, nothing was started */
    data object Missing : TranslatorState
    /** [done] of [total] bytes, null while they are checked */
    data class Working(val done: Long?, val total: Long) : TranslatorState
    data object Ready : TranslatorState
    data class Failed(val reason: Exception) : TranslatorState
}

/** Gets the model once the user agreed to it, and never by itself */
internal open class TranslatorSetupRunner(
    /** Null where the app cannot translate */
    val pack: TranslatorPackage?,
    val folder: TranslatorFolder,
    private val installer: TranslatorInstaller? = pack?.let { TranslatorInstaller(it, folder) },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val _state = MutableStateFlow(if (pack != null && folder.has(pack)) TranslatorState.Ready else TranslatorState.Missing)
    val state: StateFlow<TranslatorState> = _state.asStateFlow()

    val isReady: Boolean get() = _state.value == TranslatorState.Ready

    /** The user agreed. The state has changed when it returns. */
    @Synchronized
    fun start() {
        val installer = installer ?: return
        val total = pack?.bytes ?: return
        if (_state.value is TranslatorState.Working || isReady) return
        _state.value = TranslatorState.Working(0, total)
        val previous = job
        job = scope.launch {
            // One that was cancelled may still be deleting
            previous?.join()
            try {
                folder.dir.mkdirs()
                folder.wanted.createNewFile()
                var shown = 0L
                installer.install { done ->
                    // Every few hundredths of it are enough to watch
                    if (done == null || done < shown || done - shown > total / 2_000) {
                        shown = done ?: 0
                        report(TranslatorState.Working(done, total))
                    }
                }
                folder.wanted.delete()
                report(TranslatorState.Ready)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.log("Translation: ${e.message}")
                // Without a connection it goes on the next time, the rest would only fail again
                if (e !is DownloadException.NoConnection) folder.wanted.delete()
                report(TranslatorState.Failed(e))
            }
        }
    }

    /** Goes on with a download the user agreed to, when the app was closed or the connection was lost meanwhile */
    fun resume() {
        if (_state.value == TranslatorState.Missing && folder.wanted.exists()) start()
    }

    /** What was cancelled has nothing to say anymore */
    @Synchronized
    private fun report(state: TranslatorState) {
        if (_state.value is TranslatorState.Working) _state.value = state
    }

    /** Cancels the download or deletes the model, nothing of it stays on the disk */
    @Synchronized
    fun delete() {
        _state.value = TranslatorState.Missing
        val before = job
        before?.cancel()
        job = scope.launch {
            before?.join()
            AppLog.log("Translation: deleted")
            runCatching { withFolderLock(folder.dir.apply { mkdirs() }) { folder.deleteAll() } }
        }
    }

    @Synchronized
    fun dismiss() {
        if (_state.value is TranslatorState.Failed) _state.value = TranslatorState.Missing
    }
}

internal object TranslatorSetup : TranslatorSetupRunner(TranslatorPackage.ofThisComputer, TranslatorFolder.ofApp)
