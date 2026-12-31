package dev.tether.app.data

import android.annotation.SuppressLint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** The computer answered, and said no. */
class BridgeException(val status: Int, val code: String, message: String) : IOException(message)

@Serializable
private data class ErrorBody(val error: Detail) {
    @Serializable
    data class Detail(val code: String, val message: String)
}

/** Accepts one certificate only: the one whose fingerprint came with the pairing code. */
@SuppressLint("CustomX509TrustManager")
private class PinnedTrust(private val fingerprint: String) : X509TrustManager {
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("No certificate")
        val actual = MessageDigest.getInstance("SHA-256").digest(leaf.encoded).joinToString("") { "%02x".format(it) }
        if (actual != fingerprint) throw CertificateException("This is not the computer you paired with")
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("Not a server")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Talks to the bridge on one paired computer. */
class BridgeApi(private val pairing: Pairing) {
    private val http: OkHttpClient = run {
        val trust = PinnedTrust(pairing.fingerprint)
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        OkHttpClient.Builder()
            .sslSocketFactory(tls.socketFactory, trust)
            // The fingerprint already proves who this is; its address can change from day to day.
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var host: String? = null

    /** Tries every known address at once and keeps the first that answers. */
    suspend fun connect(): BridgeStatus = coroutineScope {
        val attempts = pairing.hosts.map { candidate ->
            async { runCatching { candidate to decode<BridgeStatus>(call("GET", candidate, listOf("status"))) } }
        }.toMutableList()
        var failure: Throwable? = null
        while (attempts.isNotEmpty()) {
            val (attempt, result) = select {
                attempts.forEach { a -> a.onAwait { a to it } }
            }
            attempts -= attempt
            result.onSuccess { (winner, status) ->
                attempts.forEach { it.cancel() }
                host = winner
                return@coroutineScope status.copy(hosts = (listOf(winner) + status.hosts).distinct())
            }.onFailure {
                if (it is CancellationException) throw it
                // "Not paired" is worth more to the user than another address timing out.
                if (failure !is BridgeException) failure = it
            }
        }
        throw failure ?: IOException("No address to try")
    }

    suspend fun sessions(): List<SessionSummary> = get<SessionList>("sessions").sessions

    suspend fun projects(): List<Project> = get<ProjectList>("projects").projects

    suspend fun session(id: String, limit: Int): SessionDetail =
        decode(call("GET", current(), listOf("sessions", id), query = mapOf("limit" to limit.toString())))

    suspend fun create(cwd: String, text: String, messageId: String, mode: Mode?): String =
        sessionId(
            post(listOf("sessions")) {
                put("cwd", cwd)
                put("text", text)
                put("messageId", messageId)
                if (mode != null) put("mode", mode.wire)
            },
        )

    /** Returns the session that received the prompt, which is a new one when [strategy] is "copy". */
    suspend fun send(id: String, text: String, messageId: String, strategy: String?): String =
        sessionId(
            post(listOf("sessions", id, "messages")) {
                put("text", text)
                put("messageId", messageId)
                if (strategy != null) put("strategy", strategy)
            },
        )

    suspend fun interrupt(id: String) {
        post(listOf("sessions", id, "interrupt")) {}
    }

    suspend fun setMode(id: String, mode: Mode) {
        post(listOf("sessions", id, "mode")) { put("mode", mode.wire) }
    }

    suspend fun decide(id: String, requestId: String, decision: JsonObject) {
        call("POST", current(), listOf("sessions", id, "requests", requestId), decision)
    }

    /** Emits a [Stream.Open] once connected, then every event. Fails when the connection drops. */
    fun events(): Flow<Stream> = callbackFlow {
        val request = Request.Builder().url(url(current(), listOf("events"))).header("Authorization", "Bearer ${pairing.token}").build()
        val socket = http.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    trySendBlocking(Stream.Open(webSocket))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    // An event type this version doesn't know is skipped rather than ending the stream.
                    runCatching { BridgeJson.decodeFromString<BridgeEvent>(text) }
                        .onSuccess { trySendBlocking(Stream.Event(it)) }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    close(IOException("The computer closed the connection"))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    close(t)
                }
            },
        )
        awaitClose { socket.cancel() }
    }

    fun shutdown() {
        http.dispatcher.cancelAll()
        http.connectionPool.evictAll()
    }

    // ── plumbing ─────────────────────────────────────────────────────────────

    @Serializable
    private data class SessionList(val sessions: List<SessionSummary>)

    @Serializable
    private data class ProjectList(val projects: List<Project>)

    private fun current(): String = host ?: throw IOException("Not connected")

    private suspend inline fun <reified T> get(vararg path: String): T = decode(call("GET", current(), path.toList()))

    private suspend fun post(path: List<String>, body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        decode(call("POST", current(), path, buildJsonObject(body)))

    private fun sessionId(body: JsonObject): String = body.getValue("sessionId").jsonPrimitive.content

    // Transcripts can run to a megabyte, which is too much to parse on the main thread.
    private suspend inline fun <reified T> decode(text: String): T =
        withContext(Dispatchers.Default) { BridgeJson.decodeFromString(text) }

    private fun url(host: String, path: List<String>, query: Map<String, String> = emptyMap()): HttpUrl =
        HttpUrl.Builder().scheme("https").host(host).port(pairing.port).addPathSegment("v1").apply {
            path.forEach(::addPathSegment)
            query.forEach(::addQueryParameter)
        }.build()

    private suspend fun call(
        method: String,
        host: String,
        path: List<String>,
        body: JsonElement? = null,
        query: Map<String, String> = emptyMap(),
    ): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url(host, path, query))
            .header("Authorization", "Bearer ${pairing.token}")
            .method(method, body?.toString()?.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(request).await().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) {
                val error = runCatching { BridgeJson.decodeFromString<ErrorBody>(text).error }.getOrNull()
                throw BridgeException(response.code, error?.code ?: "http", error?.message ?: "The computer answered ${response.code}.")
            }
            text
        }
    }
}

sealed interface Stream {
    data class Open(val socket: WebSocket) : Stream
    data class Event(val event: BridgeEvent) : Stream
}
