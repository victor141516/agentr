package com.agentr.web

import android.content.Context
import android.util.Log
import com.agentr.AppGraph
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * The web remote (docs/web-remote.md): HTTP and HTTPS servers that let approved browsers use Agentr. Off by default;
 * turned on from the home screen. Whenever it is on with nobody connected for [IDLE_MS], it turns itself off.
 */
object WebRemote {
    const val HTTP_PORT = 8080
    const val HTTPS_PORT = 8443
    private const val IDLE_MS = 15_000L
    /** A browser waiting for approval polls; it counts as connected while it does. */
    private const val PENDING_ALIVE_MS = 5_000L
    private const val COOKIE = "agentr_session"

    enum class Status { PENDING, APPROVED, REJECTED }

    class Session(val token: String, val ip: String, val userAgent: String, val createdAt: Long) {
        @Volatile var status = Status.PENDING
        @Volatile var lastSeen = System.currentTimeMillis()
        @Volatile var approvedAt = 0L
        val sockets: MutableSet<WebSocketConnection> = ConcurrentHashMap.newKeySet()
        /** Voice streams (dictation, conversation mode): keep the session connected but get no chat events. */
        val voiceSockets: MutableSet<WebSocketConnection> = ConcurrentHashMap.newKeySet()
    }

    /** What the home screen shows. */
    data class State(
        val addresses: List<String>,
        val fingerprint: String?,
        val clients: List<Client>,
        /** Seconds left before turning off when nobody is connected; null while someone is. */
        val idleSecondsLeft: Int?,
        val error: String? = null,
    )

    data class Client(val token: String, val ip: String, val browser: String, val since: Long, val status: Status, val connected: Boolean)

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state.asStateFlow()

    private val sessions = ConcurrentHashMap<String, Session>()
    private val rejectedByIp = ConcurrentHashMap<String, Int>()
    private var http: MiniHttpServer? = null
    private var https: MiniHttpServer? = null
    private var watcher: Job? = null
    private var api: WebApi? = null
    private val random = SecureRandom()

    val isOn: Boolean get() = _state.value != null

    @Synchronized fun start(context: Context, graph: AppGraph) {
        if (isOn) return
        sessions.clear()
        rejectedByIp.clear()
        val webApi = WebApi(context.applicationContext, graph)
        api = webApi
        val errors = mutableListOf<String>()
        http = runCatching { MiniHttpServer(HTTP_PORT, null, webApi::handle, webApi::upgrade).also { it.start() } }
            .onFailure { errors += "HTTP: ${it.message}"; Log.w(TAG, "HTTP failed", it) }.getOrNull()
        https = runCatching { MiniHttpServer(HTTPS_PORT, WebTls.sslContext(), webApi::handle, webApi::upgrade).also { it.start() } }
            .onFailure { errors += "HTTPS: ${it.message}"; Log.w(TAG, "HTTPS failed", it) }.getOrNull()
        if (http == null && https == null) {
            _state.value = null
            api = null
            throw IllegalStateException(errors.joinToString("; "))
        }
        webApi.startEvents()
        _state.value = State(addresses(), WebTls.fingerprint(), emptyList(), (IDLE_MS / 1000).toInt(), errors.joinToString("; ").ifEmpty { null })
        WebRemoteService.start(context)
        watcher = graph.scope.launch {
            var idleSince = System.currentTimeMillis()
            while (isActive) {
                delay(500)
                val now = System.currentTimeMillis()
                val anyone = sessions.values.any { connected(it, now) }
                if (anyone) idleSince = now
                if (!anyone && now - idleSince > IDLE_MS) {
                    stop(context)
                    break
                }
                publish(if (anyone) null else ((IDLE_MS - (now - idleSince) + 999) / 1000).toInt().coerceAtLeast(0))
            }
        }
    }

    @Synchronized fun stop(context: Context) {
        watcher?.cancel()
        watcher = null
        api?.stopEvents()
        api = null
        sessions.values.forEach { s -> (s.sockets + s.voiceSockets).forEach { it.close() } }
        sessions.clear()
        http?.stop(); https?.stop()
        http = null; https = null
        _state.value = null
        WebApprovals.cancelAll(context)
    }

    private fun connected(s: Session, now: Long) = when (s.status) {
        Status.APPROVED -> s.sockets.isNotEmpty() || s.voiceSockets.isNotEmpty()
        Status.PENDING -> now - s.lastSeen < PENDING_ALIVE_MS
        Status.REJECTED -> false
    }

    private fun publish(idleLeft: Int?) {
        val now = System.currentTimeMillis()
        _state.update { st ->
            st?.copy(
                idleSecondsLeft = idleLeft,
                clients = sessions.values.filter { it.status != Status.REJECTED && (it.status == Status.APPROVED || connected(it, now)) }
                    .sortedBy { it.createdAt }
                    .map { Client(it.token, it.ip, browserName(it.userAgent), if (it.approvedAt > 0) it.approvedAt else it.createdAt, it.status, connected(it, now)) },
            )
        }
    }

    // ---- Sessions ----------------------------------------------------------------------------------------------

    /** The browser's session from its cookie, refreshing its "seen" time. */
    fun sessionOf(request: HttpRequest): Session? = request.cookies[COOKIE]?.let { sessions[it] }?.also { it.lastSeen = System.currentTimeMillis() }

    fun approved(request: HttpRequest): Session? = sessionOf(request)?.takeIf { it.status == Status.APPROVED }

    /** A new browser asks to connect: a pending session and a prompt on the phone. Null when its IP is blocked. */
    fun newSession(context: Context, request: HttpRequest): Session? {
        if ((rejectedByIp[request.remoteIp] ?: 0) >= MAX_REJECTIONS) return null
        // One pending request per IP at a time.
        sessions.values.firstOrNull { it.ip == request.remoteIp && it.status == Status.PENDING }?.let { return it }
        val token = ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val s = Session(token, request.remoteIp, request.header("user-agent").orEmpty(), System.currentTimeMillis())
        sessions[token] = s
        WebApprovals.ask(context, s.token, s.ip, browserName(s.userAgent))
        publish(_state.value?.idleSecondsLeft)
        return s
    }

    fun cookieFor(s: Session, secure: Boolean) =
        "$COOKIE=${s.token}; Path=/; HttpOnly; SameSite=Strict" + if (secure) "; Secure" else ""

    fun approve(context: Context, token: String) {
        val s = sessions[token] ?: return
        s.status = Status.APPROVED
        s.approvedAt = System.currentTimeMillis()
        WebApprovals.cancel(context, token)
        publish(_state.value?.idleSecondsLeft)
    }

    fun reject(context: Context, token: String) {
        val s = sessions[token] ?: return
        s.status = Status.REJECTED
        rejectedByIp.merge(s.ip, 1, Int::plus)
        WebApprovals.cancel(context, token)
        publish(_state.value?.idleSecondsLeft)
    }

    /** Disconnects an approved browser (it has to ask again). */
    fun kick(context: Context, token: String) {
        val s = sessions.remove(token) ?: return
        (s.sockets + s.voiceSockets).forEach { it.close() }
        WebApprovals.cancel(context, token)
        publish(_state.value?.idleSecondsLeft)
    }

    fun sockets(): List<WebSocketConnection> = sessions.values.filter { it.status == Status.APPROVED }.flatMap { it.sockets }

    // ---- Helpers -----------------------------------------------------------------------------------------------

    /** This phone's IPv4 addresses on every active network (wifi, Tailscale, mobile…). */
    fun addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { nif -> nif.inetAddresses.toList().filterIsInstance<Inet4Address>().map { it.hostAddress.orEmpty() } }
            .filter { it.isNotEmpty() }
            .distinct()
    }.getOrDefault(emptyList())

    fun browserName(ua: String): String {
        val browser = when {
            "Edg/" in ua -> "Edge"
            "OPR/" in ua -> "Opera"
            "Firefox/" in ua -> "Firefox"
            "Chrome/" in ua -> "Chrome"
            "Safari/" in ua -> "Safari"
            else -> "Navegador"
        }
        val os = when {
            "Windows" in ua -> "Windows"
            "Mac OS X" in ua && "iPhone" !in ua && "iPad" !in ua -> "macOS"
            "iPhone" in ua || "iPad" in ua -> "iOS"
            "Android" in ua -> "Android"
            "Linux" in ua -> "Linux"
            else -> null
        }
        return if (os != null) "$browser en $os" else browser
    }

    private const val MAX_REJECTIONS = 3
    private const val TAG = "WebRemote"
}
