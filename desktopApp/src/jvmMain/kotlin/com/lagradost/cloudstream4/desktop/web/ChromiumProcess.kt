package com.lagradost.cloudstream4.desktop.web

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream4.desktop.data.AppDirs
import com.lagradost.cloudstream4.desktop.data.AppLog
import com.lagradost.cloudstream4.desktop.data.OperatingSystem
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Messages to and from the browser, as the DevTools protocol has them */
private interface Line {
    fun send(message: String)

    /** Waits for the next one, null when the browser is gone */
    fun receive(): String?
    fun close()
}

/** One browser with an empty profile folder, which is deleted after it */
internal class ChromiumProcess(path: String, window: Boolean, private val onEvent: (method: String, session: String?, params: JsonNode) -> Unit, private val onGone: () -> Unit) {
    private val os = AppDirs.os
    private val profile: File = profileFolder(path)
    private val process: Process
    private val line: Line
    private val group: ProcessGroup?
    private val nextId = AtomicInteger(1)
    private val answers = ConcurrentHashMap<Int, CompletableFuture<JsonNode>>()

    @Volatile
    private var isClosed = false

    val isAlive: Boolean get() = !isClosed && process.isAlive

    /** What the browser sends by itself */
    val userAgent: String

    init {
        val arguments = ChromiumFinder.arguments(os, profile.path, window)
        val usesPort = ChromiumFinder.usesPort(os)
        val command = if (usesPort) listOf(path) + arguments
        // The browser reads from file 3 and writes to file 4. Once the app is gone, however that happened, file 3 ends and
        // the browser with it
        else listOf("/bin/sh", "-c", "exec \"$@\" 3<&0 4>&1 </dev/null >/dev/null 2>/dev/null", "sh", path) + arguments
        val builder = ProcessBuilder(command)
        if (usesPort) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
        process = builder.start()
        group = if (os == OperatingSystem.Windows) runCatching { ProcessGroup(process.pid()) }.onFailure { logError(it) }.getOrNull() else null
        try {
            line = if (usesPort) SocketLine(address()) else PipeLine(process)
            Thread(::read, "Browser messages").apply { isDaemon = true }.start()
            userAgent = send("Browser.getVersion").get(START_SECONDS, TimeUnit.SECONDS).path("userAgent").asText()
        } catch (t: Throwable) {
            end()
            throw t
        }
    }

    /** The port is one the system picked, written to the profile folder */
    private fun address(): URI {
        val file = File(profile, "DevToolsActivePort")
        val end = System.currentTimeMillis() + START_SECONDS * 1000
        while (System.currentTimeMillis() < end && process.isAlive) {
            val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
            if (lines.size >= 2) return URI("ws://127.0.0.1:${lines[0].trim()}${lines[1].trim()}")
            Thread.sleep(30)
        }
        throw IOException("The browser did not start")
    }

    private fun read() {
        while (true) {
            val text = runCatching { line.receive() }.getOrNull() ?: break
            val message = runCatching { json.readTree(text) }.getOrNull() ?: continue
            val id = message.path("id").asInt(0)
            if (id != 0) {
                val answer = answers.remove(id) ?: continue
                val error = message.path("error")
                if (error.isObject) answer.completeExceptionally(IOException(error.path("message").asText())) else answer.complete(message.path("result"))
            } else {
                try {
                    onEvent(message.path("method").asText(), message.path("sessionId").asText("").ifEmpty { null }, message.path("params"))
                } catch (t: Throwable) {
                    logError(t)
                }
            }
        }
        val wasClosed = isClosed
        isClosed = true
        answers.values.forEach { it.completeExceptionally(IOException("The browser is gone")) }
        answers.clear()
        if (!wasClosed) end()
        onGone()
    }

    fun send(method: String, parameters: Map<String, Any?> = emptyMap(), session: String? = null): CompletableFuture<JsonNode> {
        val id = nextId.getAndIncrement()
        val answer = CompletableFuture<JsonNode>()
        if (isClosed) return answer.apply { completeExceptionally(IOException("The browser is gone")) }
        answers[id] = answer
        val message = mutableMapOf("id" to id, "method" to method, "params" to parameters)
        if (session != null) message["sessionId"] = session
        try {
            line.send(json.writeValueAsString(message))
        } catch (t: Throwable) {
            answers.remove(id)
            answer.completeExceptionally(t)
        }
        return answer
    }

    /** Ends the browser and deletes its folder. May take a moment, never called on the UI thread */
    fun end() {
        isClosed = true
        // Not initialized if it never started
        @Suppress("UNNECESSARY_SAFE_CALL")
        runCatching { line?.close() }
        val children = runCatching { process.descendants().toList() }.getOrDefault(emptyList())
        runCatching { process.destroy() }
        if (runCatching { process.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(false) == false) process.destroyForcibly()
        children.forEach { it.destroyForcibly() }
        group?.close()
        // Windows holds on to the files for a moment
        for (attempt in 1..5) {
            if (profile.deleteRecursively()) break
            Thread.sleep(100)
        }
    }

    private class PipeLine(process: Process) : Line {
        private val output = process.outputStream
        private val input = process.inputStream.buffered(1 shl 16)

        @Synchronized
        override fun send(message: String) {
            output.write(message.toByteArray())
            output.write(0)
            output.flush()
        }

        override fun receive(): String? {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val next = input.read()
                if (next == -1) return null
                if (next == 0) return bytes.toString(Charsets.UTF_8)
                bytes.write(next)
            }
        }

        override fun close() = output.close()
    }

    private class SocketLine(address: URI) : Line {
        private val received = java.util.concurrent.LinkedBlockingQueue<java.util.Optional<String>>()
        private var last: CompletableFuture<*> = CompletableFuture.completedFuture(null)
        private val socket: WebSocket = HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(address, object : WebSocket.Listener {
            private val text = StringBuilder()
            override fun onText(webSocket: WebSocket, data: CharSequence, isLast: Boolean): CompletionStage<*>? {
                text.append(data)
                if (isLast) {
                    received += java.util.Optional.of(text.toString())
                    text.setLength(0)
                }
                webSocket.request(1)
                return null
            }

            override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String?): CompletionStage<*>? {
                received += java.util.Optional.empty()
                return null
            }

            override fun onError(webSocket: WebSocket, error: Throwable) {
                received += java.util.Optional.empty()
            }
        }).get(START_SECONDS, TimeUnit.SECONDS)

        /** One after another, a socket refuses a message while another is on its way */
        @Synchronized
        override fun send(message: String) {
            last = last.handle { _, _ -> }.thenCompose { socket.sendText(message, true) }
        }

        override fun receive(): String? = received.take().orElse(null)
        override fun close() {
            socket.abort()
            received += java.util.Optional.empty()
        }
    }

    companion object {
        private val json = ObjectMapper()
        private const val START_SECONDS = 15L

        /** Where the folders of browsers are kept. Chromium from a snap may only write to its own place in the home folder */
        private fun parent(path: String): File =
            if (path.startsWith("/snap/")) File(System.getProperty("user.home"), "snap/${File(path).name}/common/cloudstream-web") else File(AppDirs.cacheDir, "web")

        private fun profileFolder(path: String): File {
            val parent = parent(path).apply { mkdirs() }
            // Left by a session that crashed. A day old, so another copy of the app that is running keeps its own
            if (cleaned.add(parent.path)) {
                val yesterday = System.currentTimeMillis() - 24 * 60 * 60_000L
                parent.listFiles { file -> file.lastModified() < yesterday }.orEmpty().forEach { it.deleteRecursively() }
            }
            return Files.createTempDirectory(parent.toPath(), "page").toFile().also { AppLog.log("Web page: starting ${File(path).name}") }
        }

        private val cleaned: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}

/** Windows ends the processes in this group when the app is gone, however that happened */
internal class ProcessGroup(pid: Long) {
    private val kernel = NativeLibrary.getInstance("kernel32")
    private val job: Pointer = kernel.getFunction("CreateJobObjectW").invokePointer(arrayOf(null, null)) ?: throw IOException("No job object")

    init {
        // JOBOBJECT_EXTENDED_LIMIT_INFORMATION with JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        val limits = Memory(144).apply {
            clear()
            setInt(16, 0x2000)
        }
        check(kernel.getFunction("SetInformationJobObject").invokeInt(arrayOf(job, 9, limits, 144)) != 0) { "No limits for the job object" }
        // PROCESS_SET_QUOTA and PROCESS_TERMINATE
        val process = kernel.getFunction("OpenProcess").invokePointer(arrayOf(0x101, 0, pid.toInt())) ?: throw IOException("No browser process")
        try {
            check(kernel.getFunction("AssignProcessToJobObject").invokeInt(arrayOf(job, process)) != 0) { "The browser is in no job object" }
        } finally {
            kernel.getFunction("CloseHandle").invokeInt(arrayOf(process))
        }
    }

    fun close() {
        kernel.getFunction("CloseHandle").invokeInt(arrayOf(job))
    }
}
