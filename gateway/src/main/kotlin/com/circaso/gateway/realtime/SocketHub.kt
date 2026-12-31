package com.circaso.gateway.realtime

import com.circaso.identity.api.Principal
import com.circaso.identity.api.SessionId
import com.circaso.identity.api.TokenVerifier
import com.circaso.infrastructure.api.RedisScope
import com.circaso.observability.api.Metrics
import com.circaso.observability.api.Telemetry
import com.circaso.shared.CircasoJson
import com.circaso.shared.ClientFrame
import com.circaso.shared.DeviceId
import com.circaso.shared.RealtimeEnvelope
import com.circaso.shared.RealtimeInboundModule
import com.circaso.shared.RealtimeModule
import com.circaso.shared.Resource
import com.circaso.shared.Scope
import com.circaso.shared.UserId
import com.circaso.shared.Uuid7
import io.ktor.server.routing.Route
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.FrameTooBigException
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import net.logstash.logback.argument.StructuredArguments.kv
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val log = LoggerFactory.getLogger("com.circaso.gateway.realtime.SocketHub")

private val AUTH_WINDOW_MILLIS = 10_000L
private val HEARTBEAT_MILLIS = 25_000L
private const val CLOSE_REASON_WAIT_MILLIS = 500L
private val CONN_TTL: Duration = Duration.ofSeconds(60)
private val SEQ_TTL: Duration = Duration.ofDays(8)

/** `rt:fanout`: every node subscribes, so one publish reaches a frame's users wherever their sockets are. */
private const val FANOUT_CHANNEL = "fanout"

/** Close reasons the phone can tell apart (Mobile integration → Realtime socket). */
private const val AUTH_REQUIRED = "auth required"
private const val INVALID_LAST = "invalid last"
private const val UNAUTHORIZED = "unauthorized"
private const val SESSION_REVOKED = "session revoked"

/**
 * `rt:conn:{userId}` holds the node's id, followed by this when the phone said Circaso is in the background
 * (`system/app.state`, 2026-11-13). Kept in the same value so the lookup that finds a socket also says whether anyone
 * is looking at the app, with no second read, and it goes when the socket does.
 */
private const val BACKGROUND_MARK = ";bg"

/** The phone's own frame that says whether Circaso is in front: `{"module":"system","type":"app.state",...}`. */
private const val SYSTEM_MODULE = "system"
private const val APP_STATE = "app.state"

/** Whether a user has a socket open, and whether their phone last said Circaso was in front. */
enum class SocketPresence {
    /** No node holds a socket for them: push is the only way to reach the phone. */
    NONE,

    /** A socket, with Circaso in front (or a phone too old to say otherwise). */
    FOREGROUND,

    /** A socket, but the phone said Circaso went to the background: the frame alone shows nobody anything. */
    BACKGROUND,
}

/** The heartbeat, `{"type":"ping"}`, encoded once. */
private val PING = CircasoJson.encodeToString(PingFrame.serializer(), PingFrame())

/** Why a socket is closed with no `session.revoked` first; [reason] is what its phone reads in the close. */
@Serializable
enum class SilentClose(val reason: String) {
    /** The same phone signed in again (I2, I6). */
    SESSION_REPLACED("session replaced"),

    /** The phone asked to be forgotten (I10). */
    PHONE_REMOVED("phone removed"),
}

/** What a node publishes on `rt:node:{nodeId}` for the node that holds the user's socket, or on `rt:fanout` for all. */
@Serializable
internal sealed interface NodeMessage {
    @Serializable
    data class Frame(val userId: UserId, val frame: RealtimeEnvelope) : NodeMessage

    /** On `rt:fanout`: every node writes [frame] to the sockets it holds for [userIds] and ignores the rest. */
    @Serializable
    data class Frames(val userIds: List<UserId>, val frame: RealtimeEnvelope) : NodeMessage

    /**
     * On `rt:fanout`: tell the user's sockets this node holds they are revoked, then close them: only [deviceId]'s when
     * set (a replaced phone), only [sessionId]'s when set (a sign-out), every socket of the user when both are null.
     */
    @Serializable
    data class Revoke(val userId: UserId, val deviceId: DeviceId? = null, val sessionId: SessionId? = null) :
        NodeMessage

    /** On `rt:fanout`: close the sockets of [sessionId], which its own phone ended, without a frame. */
    @Serializable
    data class CloseSilently(val userId: UserId, val sessionId: SessionId, val why: SilentClose) : NodeMessage
}

/**
 * The WebSocket hub (Realtime and push). One socket per phone: the first frame authenticates with the access
 * token, the app sends its last `seq` per module and gets what it missed from each module's [RealtimeReplay],
 * then frames flow until the phone closes it. Each node records the sockets it holds in `rt:conn:{userId}` and
 * listens on its own channel `rt:node:{nodeId}`, so a frame published from any node reaches the right socket. A
 * frame for many users, and every revoke, goes once on `rt:fanout`, which every node reads.
 * Frames the phone sends after authenticating go to the `RealtimeInbound` of the module they name, at most
 * [FrameRateLimiter.FRAMES_PER_SECOND] a second per socket.
 *
 * Each socket writes two log lines (the request log leaves its `101` out): `ws.open` once it is authenticated and
 * caught up (`authMs` from the upgrade to the accepted auth frame, `replayMs` and `replayed` frames), and `ws.close`
 * when it ends (`lifetimeMs`, `framesIn` and `framesOut`, the close code). Never a token or a frame's content.
 */
class SocketHub(
    private val redis: RedisScope,
    private val verifier: TokenVerifier,
    /** Looked up when a phone connects, not when the hub is built: the modules that replay also send through the hub. */
    private val replays: () -> List<RealtimeModule>,
    /** The modules that take frames from the phone, looked up the same way as [replays]. */
    private val inbound: () -> List<RealtimeInboundModule>,
    private val scope: CoroutineScope,
    private val telemetry: Telemetry,
    val nodeId: String = Uuid7.generate().toString(),
    /** Monotonic milliseconds for the per-socket frame limit; tests pass their own. */
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Connection(
        val userId: UserId,
        val deviceId: DeviceId,
        val sessionId: SessionId,
        val session: WebSocketSession,
    ) {
        /** Frames written to the phone (heartbeats included) and read from it after the auth frame. */
        val framesOut = AtomicLong()
        val framesIn = AtomicLong()
    }

    /** How the auth frame went: a phone to serve, a reason to close with, or a socket that is already closing. */
    private sealed interface Auth {
        data class Accepted(val principal: Principal, val last: Map<String, Long>) : Auth

        data class Refused(val reason: String) : Auth

        data object Gone : Auth
    }

    private val connections = ConcurrentHashMap<UserId, MutableSet<Connection>>()

    /** Users whose phone last said Circaso is in the background, while this node holds a socket of theirs. */
    private val inBackground: MutableSet<UserId> = ConcurrentHashMap.newKeySet()

    /** What this node writes to `rt:conn:{userId}`: its id, and the background mark when the phone said so. */
    private fun connValue(userId: UserId) = if (userId in inBackground) "$nodeId$BACKGROUND_MARK" else nodeId

    /** Starts listening on this node's channel and on the fan-out channel. Called once, when the application starts. */
    fun start() {
        listen("node:$nodeId")
        listen(FANOUT_CHANNEL)
    }

    private fun listen(channel: String) {
        redis
            .subscribe(channel)
            .onEach { raw ->
                val message =
                    runCatching { CircasoJson.decodeFromString(NodeMessage.serializer(), raw) }
                        .onFailure { log.warn("unreadable node message: error={}", it.javaClass.name) }
                        .getOrNull()
                if (message != null) handleSafely(message)
            }.launchIn(scope)
    }

    /**
     * One message that fails (a Redis error while revoking, say) is logged and skipped: an exception escaping the
     * collector would end the subscription for good, and on `rt:fanout` stop every group frame on this node. The log
     * carries the message kind only, never its users or frame.
     */
    private suspend fun handleSafely(message: NodeMessage) {
        try {
            handle(message)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            log.warn(
                "node message failed: type={} error={}",
                message.javaClass.simpleName,
                failure.javaClass.name,
            )
        }
    }

    private suspend fun handle(message: NodeMessage) {
        when (message) {
            is NodeMessage.Frame -> sendLocal(message.userId, message.frame)
            is NodeMessage.Frames -> message.userIds.forEach { sendLocal(it, message.frame) }
            is NodeMessage.Revoke -> revokeLocal(message)
            is NodeMessage.CloseSilently -> closeSilentlyLocal(message)
        }
    }

    /** Hands a frame to the node that holds the user's socket; false if no node does (the caller falls back to push). */
    suspend fun deliver(userId: UserId, frame: RealtimeEnvelope): Boolean =
        deliverTo(userId, frame) != SocketPresence.NONE

    /**
     * Hands a frame to the node that holds the user's socket, and says whether there was one and whether the phone
     * last said Circaso was in front, from the same single `GET`.
     */
    suspend fun deliverTo(userId: UserId, frame: RealtimeEnvelope): SocketPresence {
        val value = redis.get("conn:$userId") ?: return SocketPresence.NONE
        val node = nodeOf(value)
        if (node == nodeId) {
            handle(NodeMessage.Frame(userId, frame))
        } else {
            redis.publish(
                "node:$node",
                CircasoJson.encodeToString(NodeMessage.serializer(), NodeMessage.Frame(userId, frame)),
            )
        }
        return presenceOf(value)
    }

    /**
     * Hands one frame to many users with one publish on `rt:fanout` and no Redis read: every node, this one included
     * (through its own subscription), writes it to the sockets it holds for those users. A plain `PUBLISH` reaches
     * every node of a Redis cluster too.
     */
    suspend fun deliverMany(userIds: Collection<UserId>, frame: RealtimeEnvelope) {
        val users = userIds.distinct()
        if (users.isEmpty()) return
        val message = NodeMessage.Frames(users, frame)
        redis.publish(FANOUT_CHANNEL, CircasoJson.encodeToString(NodeMessage.serializer(), message))
    }

    /**
     * Of [userIds], those no node holds a socket for, from single-key `GET`s of `rt:conn:{userId}` sent as one
     * pipeline. Only asked for frames worth a push, so receipts and typing never read Redis.
     */
    suspend fun withoutSocket(userIds: Collection<UserId>): List<UserId> =
        socketPresence(userIds).filterValues { it == SocketPresence.NONE }.keys.toList()

    /**
     * Of [userIds], whether each has a socket and whether their phone said Circaso is in front, from single-key `GET`s
     * of `rt:conn:{userId}` sent as one pipeline: one round trip for a whole group.
     */
    suspend fun socketPresence(userIds: Collection<UserId>): Map<UserId, SocketPresence> {
        val users = userIds.distinct()
        if (users.isEmpty()) return emptyMap()
        val values = redis.getPipelined(users.map { "conn:$it" })
        return users.mapIndexed { index, user -> user to presenceOf(values[index]) }.toMap()
    }

    private fun nodeOf(value: String) = value.substringBefore(BACKGROUND_MARK)

    private fun presenceOf(value: String?): SocketPresence =
        when {
            value == null -> SocketPresence.NONE
            value.endsWith(BACKGROUND_MARK) -> SocketPresence.BACKGROUND
            else -> SocketPresence.FOREGROUND
        }

    /**
     * Sends `system/session.revoked` and closes the matching sockets: only [deviceId]'s when given (a replaced phone),
     * only [sessionId]'s when given (a sign-out), otherwise every socket of the user. It goes on `rt:fanout` and every
     * node, this one included, checks the sockets it holds (decision 2026-10-25): `rt:conn:{userId}` names only the
     * node of the newest socket, so an old session's socket on another node would be missed.
     */
    suspend fun revoke(
        userId: UserId,
        deviceId: DeviceId? = null,
        sessionId: SessionId? = null,
    ) {
        val message =
            NodeMessage.Revoke(
                userId,
                deviceId,
                sessionId,
            )
        redis.publish(FANOUT_CHANNEL, CircasoJson.encodeToString(NodeMessage.serializer(), message))
    }

    /**
     * Closes the sockets of a session that its own phone ended, on every node, with nothing sent first:
     * `session.revoked` makes the app sign the person out at once, while it may still wait for the answer with its new
     * session, or be removing its key and the person's data. The session is on the deny-list already, so its token
     * can't connect again.
     */
    suspend fun closeSilently(
        userId: UserId,
        sessionId: SessionId,
        why: SilentClose,
    ) {
        val message = NodeMessage.CloseSilently(userId, sessionId, why)
        redis.publish(FANOUT_CHANNEL, CircasoJson.encodeToString(NodeMessage.serializer(), message))
    }

    private suspend fun closeSilentlyLocal(message: NodeMessage.CloseSilently) {
        val reason = CloseReason(CloseReason.Codes.VIOLATED_POLICY, message.why.reason)
        connections[message.userId]
            ?.filter { it.sessionId == message.sessionId }
            ?.forEach { runCatching { it.session.close(reason) } }
    }

    /** The next `seq` for the gateway's own `system` frames, which are not replayed. */
    suspend fun nextSystemSeq(userId: UserId): Long {
        val key = "seq:$userId"
        return redis.incrementRenewing(key, SEQ_TTL)
    }

    private suspend fun revokeLocal(message: NodeMessage.Revoke) {
        val targets =
            connections[message.userId]
                ?.filter { message.deviceId == null || it.deviceId == message.deviceId }
                ?.filter { message.sessionId == null || it.sessionId == message.sessionId }
                .orEmpty()
        if (targets.isEmpty()) return
        val frame =
            RealtimeEnvelope.of(
                "system",
                "session.revoked",
                nextSystemSeq(message.userId),
                SessionRevokedFrame,
                SessionRevokedFrame.serializer(),
            )
        targets.forEach {
            send(it, frame)
            runCatching { it.session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, SESSION_REVOKED)) }
        }
    }

    private suspend fun sendLocal(userId: UserId, frame: RealtimeEnvelope) {
        connections[userId]?.toList()?.forEach { send(it, frame) }
    }

    private suspend fun send(connection: Connection, frame: RealtimeEnvelope) {
        runCatching {
            connection.session.send(
                Frame.Text(CircasoJson.encodeToString(RealtimeEnvelope.serializer(), frame)),
            )
        }.onSuccess { connection.framesOut.incrementAndGet() }
            .onFailure { log.debug("socket write failed", it) }
    }

    private fun register(connection: Connection) {
        connections.computeIfAbsent(connection.userId) { ConcurrentHashMap.newKeySet() }.add(connection)
    }

    private suspend fun unregister(connection: Connection) {
        val set = connections[connection.userId] ?: return
        set.remove(connection)
        if (set.isEmpty()) {
            connections.remove(connection.userId, set)
            inBackground.remove(connection.userId)
            // Only drop the mapping if it still points at this node: the phone may have reconnected elsewhere.
            val node = redis.get("conn:${connection.userId}")?.let(::nodeOf)
            if (node == nodeId) redis.delete("conn:${connection.userId}")
        }
    }

    fun routes(route: Route) =
        with(route) {
            webSocket("ws") {
                val opened = System.nanoTime()
                val auth = authenticate()
                if (auth is Auth.Refused) {
                    log.info(
                        "ws.refused",
                        kv("kind", "ws"),
                        kv("reason", auth.reason),
                        kv("authMs", millisSince(opened)),
                    )
                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, auth.reason))
                }
                if (auth !is Auth.Accepted) return@webSocket
                val principal = auth.principal
                val authMs = millisSince(opened)

                val connection = Connection(principal.userId, principal.deviceId, principal.sessionId, this)
                register(connection)
                redis.set("conn:${principal.userId}", connValue(principal.userId), CONN_TTL)
                val heartbeat =
                    scope.launch {
                        while (true) {
                            delay(HEARTBEAT_MILLIS)
                            redis.set("conn:${principal.userId}", connValue(principal.userId), CONN_TTL)
                            runCatching { send(Frame.Text(PING)) }.onSuccess { connection.framesOut.incrementAndGet() }
                        }
                    }
                try {
                    val replayStarted = System.nanoTime()
                    val replayed = replay(connection, auth.last)
                    log.info(
                        "ws.open",
                        kv("kind", "ws"),
                        kv("userId", principal.userId.toString()),
                        kv("deviceId", principal.deviceId.toString()),
                        kv("authMs", authMs),
                        kv("replayMs", millisSince(replayStarted)),
                        kv("replayed", replayed),
                    )
                    readFrames(connection)
                } finally {
                    heartbeat.cancel()
                    unregister(connection)
                    // The reason completes just after the frames end; wait a moment for it, even if this socket's
                    // coroutine is being cancelled, and log without one if it never comes.
                    val reason =
                        withContext(NonCancellable) {
                            withTimeoutOrNull(
                                CLOSE_REASON_WAIT_MILLIS,
                            ) { runCatching { closeReason.await() }.getOrNull() }
                        }
                    log.info(
                        "ws.close",
                        kv("kind", "ws"),
                        kv("userId", principal.userId.toString()),
                        kv("lifetimeMs", millisSince(opened)),
                        kv("framesIn", connection.framesIn.get()),
                        kv("framesOut", connection.framesOut.get()),
                        kv("closeCode", reason?.code),
                    )
                }
            }
        }

    /**
     * Reads the auth frame. Anything but an auth frame is refused with `auth required`; an auth frame whose `last`
     * isn't a list of `{module, seq}` with whole numbers of 0 or more, or names a module twice, with `invalid last`,
     * so the phone can tell a bug in its own frame from a missing token; a token that doesn't verify as an app token
     * with `unauthorized`.
     */
    private suspend fun WebSocketSession.authenticate(): Auth {
        val text = firstText() ?: return Auth.Gone
        val header =
            runCatching { CircasoJson.decodeFromString(AuthHeader.serializer(), text) }
                .getOrNull()
                ?.takeIf { it.type == "auth" }
                ?: return Auth.Refused(AUTH_REQUIRED)
        val last = parseLast(text) ?: return Auth.Refused(INVALID_LAST)
        val principal =
            (verifier.verify(header.accessToken) as? Resource.Success)
                ?.data
                ?.takeIf { it.scope == Scope.APP }
                ?: return Auth.Refused(UNAUTHORIZED)
        return Auth.Accepted(principal, last)
    }

    /** The phone's last `seq` per module, empty when it sent none; null when `last` is malformed. */
    private fun parseLast(text: String): Map<String, Long>? {
        val last =
            runCatching { CircasoJson.decodeFromString(AuthFrame.serializer(), text) }.getOrNull()?.last ?: return null
        // A seq counts up from 0, so a negative one is as malformed as a missing one.
        if (last.any { it.seq < 0 }) return null
        val byModule = last.associate { it.module to it.seq }
        return byModule.takeIf { it.size == last.size }
    }

    /**
     * The first frame as text: an empty string for a frame that isn't text or doesn't arrive within the auth window,
     * so it is refused; null when the socket is already closing (the phone left, or Ktor closed it for a frame over
     * [MAX_FRAME_BYTES] with 1009 "too big"), when there is no one to tell.
     */
    private suspend fun WebSocketSession.firstText(): String? =
        try {
            withTimeoutOrNull(AUTH_WINDOW_MILLIS) { (incoming.receive() as? Frame.Text)?.readText() } ?: ""
        } catch (_: ClosedReceiveChannelException) {
            null
        } catch (_: FrameTooBigException) {
            null
        }

    /**
     * Hands the phone's frames to their modules until the socket closes. Frames over the per-socket limit are dropped
     * unread and counted (decision 2026-10-25). A frame over [MAX_FRAME_BYTES] makes Ktor close the socket with 1009
     * "too big" and end [incoming] with [FrameTooBigException], which ends this socket alone.
     */
    private suspend fun WebSocketSession.readFrames(connection: Connection) {
        val limiter = FrameRateLimiter(nowMillis = nowMillis)
        try {
            for (frame in incoming) {
                connection.framesIn.incrementAndGet()
                if (!limiter.tryAcquire()) {
                    telemetry.count(Metrics.GATEWAY_SOCKET_FRAMES_DROPPED, mapOf("reason" to "rate_limited"))
                    continue
                }
                if (frame is Frame.Text) receive(connection, frame.readText())
            }
        } catch (_: FrameTooBigException) {
            log.debug("socket closed: frame too big")
        }
    }

    /**
     * A frame from an authenticated phone (typing, read receipts, presence, acks), handed to the module it names. A
     * frame that names no registered module, or isn't a [ClientFrame] at all (a pong), is dropped. A failing handler
     * never closes the socket.
     */
    private suspend fun receive(connection: Connection, text: String) {
        val frame = runCatching { CircasoJson.decodeFromString(ClientFrame.serializer(), text) }.getOrNull()
        if (frame?.module == SYSTEM_MODULE && frame.type == APP_STATE) {
            appState(connection, frame)
            return
        }
        val handler = frame?.let { incoming -> inbound().firstOrNull { it.module == incoming.module } }
        if (frame == null || handler == null) {
            log.debug("client frame ignored")
            return
        }
        val result =
            try {
                handler.inbound.receive(connection.userId, connection.deviceId, frame)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                log.warn(
                    "client frame failed: module={} type={} error={}",
                    frame.module,
                    frame.type,
                    failure.javaClass.name,
                )
                return
            }
        if (result is Resource.Error) {
            log.debug("client frame refused: module={} type={} code={}", frame.module, frame.type, result.error.code)
        }
    }

    /**
     * `system/app.state` (2026-11-13): `{"state":"foreground"|"background"}`, sent by the phone as Circaso comes to the
     * front or leaves it, and on every connect. Written to `rt:conn:{userId}` at once, so the next message to them is
     * pushed when nobody is looking at the app, rather than only after the socket's ping times out. Another state is
     * ignored. This is not "last seen": that is messaging's presence, which waits 15 seconds before saying away.
     */
    private suspend fun appState(connection: Connection, frame: ClientFrame) {
        val state =
            runCatching { CircasoJson.decodeFromString(AppStateFrame.serializer(), frame.data.toString()) }
                .getOrNull()
                ?.state
        when (state) {
            "background" -> {
                inBackground.add(connection.userId)
            }

            "foreground" -> {
                inBackground.remove(connection.userId)
            }

            else -> {
                log.debug("app state ignored")
                return
            }
        }
        redis.set("conn:${connection.userId}", connValue(connection.userId), CONN_TTL)
        log.debug("app state: {}", state)
    }

    /** Sends what the phone missed from each module; how many frames that was. */
    private suspend fun replay(connection: Connection, last: Map<String, Long>): Int {
        var sent = 0
        for (module in replays()) {
            val since = last[module.module] ?: continue
            when (val missed = module.replay.since(connection.userId, since)) {
                is Resource.Success -> {
                    missed.data.forEach { send(connection, it) }
                    sent += missed.data.size
                }

                is Resource.Error -> {
                    log.warn("replay failed: module={} code={}", module.module, missed.error.code)
                }
            }
        }
        return sent
    }

    private fun millisSince(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000

    companion object {
        /** The largest frame a phone may send (plan GW1: 64 KB, the largest chat ciphertext). */
        const val MAX_FRAME_BYTES = 64L * 1024
    }
}
