package com.lagradost.cloudstream4.desktop.cast

import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.mapper
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** Behaves like a Chromecast on a local TLS socket, as far as the session goes. Written from the protocol, never compared to a real one. */
class FakeReceiver : AutoCloseable {
    enum class OnLoad { Play, Refuse, FailLater }

    /** Every message received but the heartbeat, the payload's type first */
    val received = CopyOnWriteArrayList<Pair<CastMessage, JsonNode>>()
    fun last(type: String): JsonNode? = received.lastOrNull { it.second.path("type").asText() == type }?.second
    fun count(type: String) = received.count { it.second.path("type").asText() == type }

    var onLoad = OnLoad.Play
    /** Called with the LOAD before it is answered */
    var beforeLoad: (JsonNode) -> Unit = {}
    var answersPings = true
    @Volatile var pings = 0
    @Volatile var connections = 0

    @Volatile var app: String? = null
    var level = 0.4
    var muted = false
    private var mediaId = 0
    var state = "IDLE"
    var idleReason: String? = null
    var time = 0.0

    private val clients = CopyOnWriteArrayList<SSLSocket>()
    private val server = context.serverSocketFactory.createServerSocket(0, 5, InetAddress.getLoopbackAddress()) as SSLServerSocket
    val address: InetSocketAddress get() = InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort)
    val device get() = CastDevice("fake", "Living room", "Fake", address.address, address.port)

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() as SSLSocket }.getOrNull() ?: break
                connections++
                clients += client
                thread(isDaemon = true) { runCatching { while (true) handle(client, CastMessage.read(client.inputStream) ?: break) } }
            }
        }
    }

    /** The network goes away for a moment */
    fun drop() {
        clients.forEach { it.close() }
        clients.clear()
    }

    override fun close() {
        server.close()
        drop()
    }

    private fun send(client: SSLSocket, namespace: String, source: String, payload: Map<String, Any?>) {
        val frame = CastMessage(source, "*", namespace, mapper.writeValueAsString(payload)).frame()
        synchronized(client) { runCatching { client.outputStream.write(frame); client.outputStream.flush() } }
    }

    private fun receiverStatus(id: Int = 0) = mapOf(
        "type" to "RECEIVER_STATUS", "requestId" to id,
        "status" to mapOf(
            "volume" to mapOf("level" to level, "muted" to muted),
            "applications" to listOfNotNull(app?.let { mapOf("appId" to "CC1AD845", "sessionId" to it, "transportId" to "web-$it") }),
        ),
    )

    private fun mediaStatus(id: Int = 0) = mapOf(
        "type" to "MEDIA_STATUS", "requestId" to id,
        "status" to listOf(
            mapOf("mediaSessionId" to mediaId, "playerState" to state, "currentTime" to time, "idleReason" to idleReason, "media" to mapOf("duration" to 600.0)),
        ),
    )

    fun tellMedia(state: String, idleReason: String? = null, time: Double = this.time) {
        this.state = state
        this.idleReason = idleReason
        this.time = time
        clients.forEach { send(it, MEDIA, "web-$app", mediaStatus()) }
    }

    /** Another app takes the TV over */
    fun leaveApp() {
        app = null
        clients.forEach { send(it, RECEIVER, "receiver-0", receiverStatus()) }
    }

    private fun handle(client: SSLSocket, message: CastMessage) {
        val json = mapper.readTree(message.payload)
        val id = json.path("requestId").asInt()
        if (message.namespace == HEARTBEAT) {
            if (json.path("type").asText() == "PING" && answersPings) {
                pings++
                send(client, HEARTBEAT, "receiver-0", mapOf("type" to "PONG"))
            }
            return
        }
        received += message to json
        fun media(state: String? = null) {
            state?.let { this.state = it }
            send(client, MEDIA, "web-$app", mediaStatus(id))
        }
        when (json.path("type").asText()) {
            "LAUNCH" -> {
                // Opening takes a moment, the first answer has no app yet
                send(client, RECEIVER, "receiver-0", receiverStatus(id))
                app = UUID.randomUUID().toString()
                send(client, RECEIVER, "receiver-0", receiverStatus())
            }
            "SET_VOLUME" -> {
                json.path("volume").path("level").takeIf { it.isNumber }?.let { level = it.asDouble() }
                json.path("volume").path("muted").takeIf { it.isBoolean }?.let { muted = it.asBoolean() }
                send(client, RECEIVER, "receiver-0", receiverStatus(id))
            }
            "STOP" -> if (message.namespace == RECEIVER) {
                app = null
                send(client, RECEIVER, "receiver-0", receiverStatus(id))
            } else {
                idleReason = "CANCELLED"
                media("IDLE")
            }
            "GET_STATUS" -> if (message.namespace == RECEIVER) send(client, RECEIVER, "receiver-0", receiverStatus(id)) else media()
            "LOAD" -> {
                beforeLoad(json)
                // What played before ends first
                if (state != "IDLE") tellMedia("IDLE", "INTERRUPTED")
                if (onLoad == OnLoad.Refuse) {
                    send(client, MEDIA, "web-$app", mapOf("type" to "LOAD_FAILED", "requestId" to id, "detailedErrorCode" to 104))
                    return
                }
                mediaId++
                idleReason = null
                time = 0.0
                media("BUFFERING")
                if (onLoad == OnLoad.FailLater) tellMedia("IDLE", "ERROR")
                else tellMedia(if (json.path("autoplay").asBoolean(true)) "PLAYING" else "PAUSED", time = json.path("currentTime").asDouble())
            }
            "PLAY" -> media("PLAYING")
            "PAUSE" -> media("PAUSED")
            "SEEK" -> {
                time = json.path("currentTime").asDouble()
                media()
            }
            "EDIT_TRACKS_INFO" -> media()
        }
    }

    companion object {
        private const val HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        private const val RECEIVER = "urn:x-cast:com.google.cast.receiver"
        private const val MEDIA = "urn:x-cast:com.google.cast.media"

        /** A certificate signed by itself like the ones of real devices, made anew for every test run */
        private val context: SSLContext by lazy {
            val file = File("build/cast-test/receiver.p12").absoluteFile
            file.parentFile.mkdirs()
            file.delete()
            val password = UUID.randomUUID().toString()
            val keytool = File(System.getProperty("java.home"), "bin/keytool" + if (File.separatorChar == '\\') ".exe" else "")
            val made = ProcessBuilder(
                keytool.path, "-genkeypair", "-alias", "receiver", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=fake cast receiver", "-storetype", "PKCS12", "-keystore", file.path, "-storepass", password,
            ).redirectErrorStream(true).start()
            val output = made.inputStream.bufferedReader().readText()
            check(made.waitFor() == 0) { output }
            val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, password.toCharArray()) } }
            file.delete()
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password.toCharArray()) }
            SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        }
    }
}
