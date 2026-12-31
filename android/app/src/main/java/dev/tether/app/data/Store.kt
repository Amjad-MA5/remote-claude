package dev.tether.app.data

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.WebSocket
import java.io.IOException
import java.util.UUID

sealed interface Link {
    data object Connecting : Link
    data object Online : Link

    /** [unpaired] means the computer refused us, so retrying won't help. */
    data class Offline(val message: String, val unpaired: Boolean = false) : Link
}

/** Holds the app's state and its one connection. Everything here runs on the main thread. */
class Store(context: Context) {
    private val prefs = Prefs(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _pairing = MutableStateFlow(prefs.pairing)
    val pairing = _pairing.asStateFlow()

    private val _link = MutableStateFlow<Link>(Link.Connecting)
    val link = _link.asStateFlow()

    /** Null until the first list arrives. */
    private val _sessions = MutableStateFlow<List<SessionSummary>?>(null)
    val sessions = _sessions.asStateFlow()

    private val _open = MutableStateFlow<OpenSession?>(null)
    val open = _open.asStateFlow()

    private val _notify = MutableStateFlow(prefs.notify)
    val notify = _notify.asStateFlow()

    private val _attention = MutableSharedFlow<BridgeEvent.Attention>(extraBufferCapacity = 16)
    val attention = _attention.asSharedFlow()

    /** True while the user is looking at the app. */
    var visible = false
        private set

    private var api: BridgeApi? = _pairing.value?.let(::BridgeApi)
    private var socket: WebSocket? = null
    private var connection: Job? = null
    private val users = mutableSetOf<String>()
    private var retryNow = CompletableDeferred<Unit>()
    private var listing: Job? = null
    private var loading: Job? = null

    /** Events that arrive while a session loads, applied on top of what was loaded. */
    private var early: MutableList<BridgeEvent>? = null
    private var limit = PAGE

    /** True from connecting until the first list arrives, which shows what happened in between. */
    private var catchingUp = false

    /** The last alert withheld because its session was on screen, and when that was. */
    private var withheld: Pair<Long, BridgeEvent.Attention>? = null

    // ── connection ───────────────────────────────────────────────────────────

    /** Keeps the connection up until every user has let go. */
    fun acquire(user: String) {
        if (user == UI) visible = true
        users += user
        if (connection?.isActive != true) startConnection() else retry()
    }

    fun release(user: String) {
        if (user == UI) leave()
        users -= user
        scope.launch {
            // Turning the phone or glancing at another app shouldn't cost a reconnect.
            delay(15_000)
            if (users.isEmpty()) stopConnection()
        }
    }

    private fun leave() {
        visible = false
        val (at, event) = withheld ?: return
        withheld = null
        // The app still counts as visible for a moment after the user has turned away from it.
        val justNow = SystemClock.elapsedRealtime() - at < 3_000
        val answered = event.reason == "needs_you" && _open.value?.pending.isNullOrEmpty()
        if (justNow && !answered) _attention.tryEmit(event)
    }

    fun retry() {
        retryNow.complete(Unit)
    }

    private fun startConnection() {
        val api = api ?: return
        connection = scope.launch {
            var wait = 1_000L
            while (true) {
                try {
                    if (_link.value is Link.Online) _link.value = Link.Connecting
                    val status = api.connect()
                    remember(status)
                    api.events().collect { message ->
                        when (message) {
                            is Stream.Open -> {
                                wait = 1_000L
                                socket = message.socket
                                _link.value = Link.Online
                                catchingUp = true
                                refresh()
                                _open.value?.let { watch(it.id) }
                            }

                            is Stream.Event -> handle(message.event)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _link.value = offline(e)
                }
                socket = null
                retryNow = CompletableDeferred()
                withTimeoutOrNull(wait) { retryNow.await() }
                wait = (wait * 2).coerceAtMost(30_000L)
            }
        }
    }

    private fun stopConnection() {
        connection?.cancel()
        connection = null
        socket = null
        _link.value = Link.Connecting
    }

    private fun offline(e: Exception): Link.Offline {
        val name = _pairing.value?.name ?: "your computer"
        return if (e is BridgeException && e.status == 401) {
            Link.Offline("$name no longer accepts this phone. Pair again.", unpaired = true)
        } else {
            Link.Offline("Can't reach $name")
        }
    }

    /** The computer reports its current addresses, so the pairing survives a change of network. */
    private fun remember(status: BridgeStatus) {
        val known = _pairing.value ?: return
        val updated = known.copy(name = status.name, hosts = status.hosts)
        if (updated != known) {
            prefs.pairing = updated
            _pairing.value = updated
        }
    }

    // ── pairing ──────────────────────────────────────────────────────────────

    /** Returns null when paired, or what went wrong. */
    suspend fun pair(link: String): String? {
        val pairing = Pairing.parse(link)
            ?: return "That isn't a Tether pairing code. On your computer, run npm run pair in the bridge folder."
        val candidate = BridgeApi(pairing)
        try {
            val status = candidate.connect()
            stopConnection()
            api?.shutdown()
            val saved = pairing.copy(name = status.name, hosts = status.hosts)
            prefs.pairing = saved
            api = candidate
            _sessions.value = null
            _pairing.value = saved
            if (users.isNotEmpty()) startConnection()
            return null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            candidate.shutdown()
            return if (e is BridgeException && e.status == 401) {
                "This code is out of date. On your computer, run npm run pair for a new one."
            } else {
                "Can't reach ${pairing.name} at ${pairing.hosts.joinToString(" or ")}. " +
                    "Check that the bridge is running and that your phone is on the same network."
            }
        }
    }

    fun unpair() {
        stopConnection()
        api?.shutdown()
        api = null
        prefs.pairing = null
        _pairing.value = null
        _sessions.value = null
        _open.value = null
        setNotify(false)
    }

    fun setNotify(on: Boolean) {
        prefs.notify = on
        _notify.value = on
    }

    // ── sessions ─────────────────────────────────────────────────────────────

    fun refresh(): Job {
        listing?.cancel()
        return scope.launch {
            // Changes come in bursts; one fetch at the end covers them all.
            delay(150)
            runCatchingIo { requireApi().sessions() }.onSuccess { now ->
                val before = _sessions.value
                _sessions.value = now
                // Claude names a session some time after it starts.
                _open.update { open ->
                    val title = now.find { it.id == open?.id }?.title
                    if (title == null) open else open?.copy(session = open.session?.copy(title = title))
                }
                if (!catchingUp) return@onSuccess
                catchingUp = false
                // Opening the app shows the list itself; there is nothing to add to that.
                if (before != null || !visible) missedSince(before, now).forEach(::alert)
            }
        }.also { listing = it }
    }

    suspend fun projects(): Result<List<Project>> = runCatchingIo { requireApi().projects() }

    fun openSession(id: String) {
        if (_open.value?.id == id) return
        limit = PAGE
        _open.value = OpenSession(id, session = _sessions.value?.find { it.id == id })
        watch(id)
    }

    fun closeSession(id: String) {
        if (_open.value?.id != id) return
        loading?.cancel()
        _open.value = null
        sendWatch(null)
    }

    fun loadEarlier() {
        val open = _open.value ?: return
        if (open.loading) return
        limit += PAGE
        load(open.id)
    }

    fun reload() {
        _open.value?.let { watch(it.id) }
    }

    private fun watch(id: String) {
        // Collect events from here on; the load starts once the computer confirms it is sending them.
        early = mutableListOf()
        _open.update { it?.copy(loading = true, error = null) }
        sendWatch(id)
    }

    private fun sendWatch(id: String?) {
        socket?.send(
            buildJsonObject {
                put("type", "watch")
                put("sessionId", id?.let(::JsonPrimitive) ?: JsonNull)
            }.toString(),
        )
    }

    private fun load(id: String) {
        loading?.cancel()
        if (early == null) early = mutableListOf()
        _open.update { it?.copy(loading = true, error = null) }
        loading = scope.launch {
            val result = runCatchingIo { requireApi().session(id, limit) }
            val missed = early.orEmpty()
            early = null
            _open.update { open ->
                if (open?.id != id) return@update open
                result.fold(
                    onSuccess = { detail -> missed.fold(open.loaded(detail)) { state, event -> state.apply(event) } },
                    onFailure = { open.copy(loading = false, error = it.readable()) },
                )
            }
        }
    }

    private fun handle(event: BridgeEvent) {
        when (event) {
            BridgeEvent.SessionsChanged -> refresh()
            is BridgeEvent.Watching -> _open.value?.let { if (it.id == event.sessionId) load(it.id) }
            is BridgeEvent.Attention -> alert(event)

            else -> {
                if (event is BridgeEvent.Session) {
                    _sessions.update { list -> list?.map { if (it.id == event.sessionId) it.copy(state = event.state) else it } }
                }
                early?.add(event)
                _open.update { it?.apply(event) }
            }
        }
    }

    private fun alert(event: BridgeEvent.Attention) {
        val lookingAtIt = visible && _open.value?.id == event.sessionId
        if (lookingAtIt) withheld = SystemClock.elapsedRealtime() to event else _attention.tryEmit(event)
    }

    // ── acting ───────────────────────────────────────────────────────────────

    suspend fun send(id: String, text: String, strategy: String? = null): Result<String> =
        runCatchingIo { requireApi().send(id, text, UUID.randomUUID().toString(), strategy) }

    suspend fun create(cwd: String, text: String, mode: Mode?): Result<String> =
        runCatchingIo { requireApi().create(cwd, text, UUID.randomUUID().toString(), mode) }

    suspend fun interrupt(id: String): Result<Unit> = runCatchingIo { requireApi().interrupt(id) }

    suspend fun setMode(id: String, mode: Mode): Result<Unit> = runCatchingIo { requireApi().setMode(id, mode) }

    suspend fun allow(id: String, requestId: String, always: Boolean): Result<Unit> =
        decide(id, requestId, buildJsonObject { put("decision", if (always) "always" else "allow") })

    suspend fun deny(id: String, requestId: String, note: String): Result<Unit> =
        decide(id, requestId, buildJsonObject {
            put("decision", "deny")
            if (note.isNotBlank()) put("message", note)
        })

    suspend fun answer(id: String, requestId: String, answers: Map<String, String>): Result<Unit> =
        decide(id, requestId, buildJsonObject {
            put("decision", "answer")
            putJsonObject("answers") { answers.forEach { (question, answer) -> put(question, answer) } }
        })

    private suspend fun decide(id: String, requestId: String, decision: JsonObject): Result<Unit> =
        runCatchingIo { requireApi().decide(id, requestId, decision) }

    private fun requireApi(): BridgeApi = api ?: throw IOException("No computer paired")

    private suspend inline fun <T> runCatchingIo(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    companion object {
        const val UI = "ui"
        const val SERVICE = "service"
        private const val PAGE = 80
    }
}

/** The computer explains its own refusals; anything else means the message never got through. */
fun Throwable.readable(): String =
    if (this is BridgeException) message.orEmpty() else "Couldn't reach your computer. Check the connection and try again."
