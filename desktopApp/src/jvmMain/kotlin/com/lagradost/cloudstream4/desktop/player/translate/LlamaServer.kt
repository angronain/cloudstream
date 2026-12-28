package com.lagradost.cloudstream4.desktop.player.translate

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.mapper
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * llama.cpp's own server, as a program next to the app: when it crashes or the memory runs out, only the translation
 * ends. It listens to this computer alone, and answers only who knows a key made up for each start.
 */
internal class LlamaServer(
    private val program: File,
    private val modelFile: File,
    override val model: String,
    /** Exists when the graphics chip of this computer cannot run the model */
    private val noGraphics: File? = null,
    private val threads: Int = threadsFor(Runtime.getRuntime().availableProcessors()),
    private val startSeconds: Int = 180,
) : TranslationEngine {
    private class Running(val process: HelperProcess, val address: String, val key: String, val usesGraphics: Boolean)

    private val oneAtATime = Mutex()
    @Volatile
    private var running: Running? = null
    /** Also while it is starting */
    @Volatile
    private var process: HelperProcess? = null
    /** For good, a start that is under way then must not leave a process behind */
    @Volatile
    private var closed = false

    /** The program is there and says no, starting it again would not help */
    private class Refused(message: String) : IOException(message)

    private var graphicsFailures = 0

    override suspend fun answer(request: TranslationRequest): String = oneAtATime.withLock {
        withContext(Dispatchers.IO) {
            var failures = 0
            var answer: String? = null
            while (answer == null) {
                currentCoroutineContext().ensureActive()
                val graphics = running?.usesGraphics ?: (noGraphics?.exists() != true && graphicsFailures < MAX_FAILURES)
                try {
                    val server = running?.takeIf { it.process.isAlive } ?: start(graphics).also { running = it }
                    answer = ask(server, request)
                    // A driver that cannot run it takes the program down each time, the processor always can. Not tried again.
                    if (!graphics && graphicsFailures >= MAX_FAILURES) runCatching { noGraphics?.createNewFile() }
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (closed) throw TranslationEngineException("stopped", e)
                    if (e is Refused && process?.isAlive == true) throw TranslationEngineException(e.message.orEmpty(), e)
                    AppLog.log("Translation: the engine failed ${if (graphics) "with" else "without"} the graphics chip, ${e.message}\n${process?.output.orEmpty()}")
                    kill()
                    if (graphics) graphicsFailures++ else if (++failures >= MAX_FAILURES) throw TranslationEngineException("the engine does not work: ${e.message}", e)
                }
            }
            answer
        }
    }

    private suspend fun start(graphics: Boolean): Running {
        val key = ByteArray(24).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val address = AtomicReference<String?>()
        val started = System.nanoTime()
        val helper = HelperProcess(command(program, modelFile, threads, graphics), mapOf("LLAMA_API_KEY" to key)) { line ->
            LISTENING.find(line)?.let { address.set(it.groupValues[1]) }
        }
        process = helper
        try {
            var ready: Running? = null
            while (ready == null) {
                currentCoroutineContext().ensureActive()
                if (closed) throw IOException("stopped")
                if (!helper.isAlive) throw IOException("it ended while it started")
                if (System.nanoTime() - started > startSeconds * 1_000_000_000L) throw IOException("it did not start in $startSeconds s")
                delay(50)
                ready = address.get()?.takeIf(::isReady)?.let { Running(helper, it, key, graphics) }
            }
            AppLog.log("Translation: engine ready after ${(System.nanoTime() - started) / 1_000_000} ms, ${if (graphics) "on the graphics chip if there is one" else "on the processor"}, $threads threads")
            return ready
        } catch (t: Throwable) {
            helper.kill()
            throw t
        }
    }

    private fun isReady(address: String): Boolean = try {
        client.newCall(Request.Builder().url("$address/health").build()).execute().use { it.isSuccessful }
    } catch (_: IOException) {
        false
    }

    private suspend fun ask(server: Running, request: TranslationRequest): String {
        val body = mapper.writeValueAsBytes(
            mapOf(
                "messages" to listOf(mapOf("role" to "user", "content" to request.prompt)),
                "grammar" to request.grammar, "max_tokens" to request.maxTokens,
                "temperature" to 0.2, "top_p" to 0.6, "top_k" to 20, "repeat_penalty" to 1.05, "seed" to 1,
            )
        )
        val call = client.newCall(
            Request.Builder().url("${server.address}/v1/chat/completions").header("Authorization", "Bearer ${server.key}")
                .post(body.toRequestBody("application/json".toMediaType())).build()
        )
        return coroutineScope {
            // The server stops working on an answer nobody waits for
            val watcher = launch { try { awaitCancellation() } finally { call.cancel() } }
            try {
                call.execute().use { response ->
                    val text = response.body.string()
                    if (!response.isSuccessful) throw Refused("it answered ${response.code}: ${text.take(200)}")
                    mapper.readValue(text, JsonNode::class.java).path("choices").path(0).path("message").path("content").asText("")
                }
            } catch (e: IOException) {
                if (!isActive) throw CancellationException("cancelled", e)
                throw e
            } finally {
                watcher.cancel()
            }
        }
    }

    override fun close() {
        closed = true
        kill()
    }

    private fun kill() {
        running = null
        process?.kill()
        process = null
    }

    companion object {
        private const val MAX_FAILURES = 2
        private val LISTENING = Regex("""listening on (http://127\.0\.0\.1:\d+)""")

        private val client: OkHttpClient by lazy {
            // An answer takes a while on a slow computer. Never through a proxy, it is this computer.
            OkHttpClient.Builder().proxy(Proxy.NO_PROXY).connectTimeout(5, TimeUnit.SECONDS).readTimeout(10, TimeUnit.MINUTES).build()
        }

        /** Half of the processor at most, the video may need the rest */
        fun threadsFor(processors: Int): Int = (processors / 2).coerceIn(2, 8)

        fun command(program: File, model: File, threads: Int, graphics: Boolean): List<String> = listOf(
            program.path, "-m", model.path,
            // Port 0 is any free one, it says which
            "--host", "127.0.0.1", "--port", "0",
            // Eight sentences and their answer fit in, and one request at a time
            "-c", "4096", "-np", "1", "--jinja",
            // Behind everything else that wants the processor, and no waiting in circles
            "--prio", "-1", "--poll", "0", "-t", "$threads",
            // It would keep up to 8 GB of old prompts otherwise
            "--cache-ram", "0",
            "--offline", "--no-ui", "--no-slots", "--cors-origins", "localhost",
        ) + if (graphics) emptyList() else listOf("--device", "none", "-ngl", "0")
    }
}
