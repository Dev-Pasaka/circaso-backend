package com.circaso.gateway

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.circaso.assistant.api.AssistantFrames
import com.circaso.assistant.api.AssistantStatusFrame
import com.circaso.calls.api.CallFrames
import com.circaso.calls.api.CallId
import com.circaso.calls.api.CallParticipantSnapshot
import com.circaso.calls.api.CallRingingFrame
import com.circaso.calls.api.CallSnapshot
import com.circaso.gateway.realtime.GatewayRealtime
import com.circaso.gateway.realtime.NodeMessage
import com.circaso.gateway.realtime.SessionRevokedFrame
import com.circaso.gateway.realtime.SocketHub
import com.circaso.gateway.realtime.gatewayIdentitySubscription
import com.circaso.identity.api.AccountRelinked
import com.circaso.identity.api.DeviceRemoved
import com.circaso.identity.api.DeviceReplaced
import com.circaso.identity.api.Principal
import com.circaso.identity.api.PushRegistration
import com.circaso.identity.api.PushRegistrations
import com.circaso.identity.api.SessionId
import com.circaso.identity.api.SessionReplaced
import com.circaso.identity.api.SignedOut
import com.circaso.identity.api.TokenVerifier
import com.circaso.infrastructure.api.RedisScope
import com.circaso.integrations.api.PushGateway
import com.circaso.integrations.api.PushMessage
import com.circaso.integrations.api.PushPayload
import com.circaso.integrations.api.PushPlatform
import com.circaso.integrations.api.PushReceipt
import com.circaso.integrations.api.PushTarget
import com.circaso.integrations.api.VoipPushGateway
import com.circaso.integrations.api.VoipPushResult
import com.circaso.integrations.api.VoipRing
import com.circaso.integrations.api.VoipRingEnded
import com.circaso.messaging.api.ChatId
import com.circaso.messaging.api.MemberAddedFrame
import com.circaso.messaging.api.MessageKind
import com.circaso.messaging.api.MessageNewFrame
import com.circaso.observability.api.Metrics
import com.circaso.observability.api.NoopTelemetry
import com.circaso.observability.api.Telemetry
import com.circaso.ramp.api.KycUpdatedFrame
import com.circaso.ramp.api.OrderUpdatedFrame
import com.circaso.ramp.api.RampAmount
import com.circaso.ramp.api.RampFrames
import com.circaso.ramp.api.RampOrderId
import com.circaso.shared.CircasoJson
import com.circaso.shared.ClientFrame
import com.circaso.shared.DeviceId
import com.circaso.shared.EventEnvelope
import com.circaso.shared.RealtimeEnvelope
import com.circaso.shared.RealtimeInbound
import com.circaso.shared.RealtimeInboundModule
import com.circaso.shared.RealtimeModule
import com.circaso.shared.RealtimeReplay
import com.circaso.shared.Resource
import com.circaso.shared.Scope
import com.circaso.shared.SharedError
import com.circaso.shared.UserId
import com.circaso.shared.decodeData
import com.circaso.status.api.MomentId
import com.circaso.status.api.MomentKeyRequestedFrame
import com.circaso.status.api.MomentViewedFrame
import com.circaso.status.api.StatusFrames
import com.circaso.support.api.SupportFrames
import com.circaso.support.api.TicketId
import com.circaso.support.api.TicketRepliedFrame
import com.circaso.support.api.TicketStatus
import com.circaso.support.api.TicketUpdatedFrame
import com.circaso.wallet.api.PaymentReceivedFrame
import com.circaso.wallet.api.SetupRequestedFrame
import com.circaso.wallet.api.TransferId
import com.circaso.wallet.api.TransferUpdatedFrame
import com.circaso.wallet.api.WalletAmount
import com.circaso.wallet.api.WalletFrames
import com.circaso.wallet.api.WalletReadyFrame
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.application.install
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import ch.qos.logback.classic.Logger as LogbackLogger
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

class SocketHubTest {
    private class MemoryRedis : RedisScope {
        override val prefix = "rt"
        val values = ConcurrentHashMap<String, String>()
        val published = CopyOnWriteArrayList<Pair<String, String>>()
        val singleReads = AtomicInteger()
        val pipelinedReads = AtomicInteger()

        /** Set to make the next `incrementRenewing` (the `system` frame's `seq`) fail, as a Redis error would. */
        val failNextIncrement = AtomicBoolean(false)
        private val channels = ConcurrentHashMap<String, MutableSharedFlow<String>>()

        private fun channel(name: String) =
            channels.computeIfAbsent(name) { MutableSharedFlow(extraBufferCapacity = 64) }

        /** Waits until [channel] has [listeners] and [key] holds [value], so a publish is not lost on a busy build. */
        suspend fun awaitReady(
            channel: String,
            listeners: Int,
            key: String,
            value: String,
        ) = withTimeout(3000) {
            while (channel(channel).subscriptionCount.value < listeners || values[key] != value) delay(10)
        }

        override suspend fun get(key: String): String? {
            singleReads.incrementAndGet()
            return values[key]
        }

        override suspend fun getPipelined(keys: List<String>): List<String?> {
            pipelinedReads.incrementAndGet()
            return keys.map { values[it] }
        }

        override suspend fun set(
            key: String,
            value: String,
            ttl: Duration,
        ) {
            values[key] = value
        }

        override suspend fun setIfAbsent(
            key: String,
            value: String,
            ttl: Duration,
        ) = values.putIfAbsent(key, value) == null

        override suspend fun getAndDelete(key: String) = values.remove(key)

        override suspend fun delete(key: String) = values.remove(key) != null

        override suspend fun exists(key: String) = values.containsKey(key)

        override suspend fun increment(key: String, ttl: Duration): Long = incrementBy(key, 1, ttl)

        override suspend fun incrementBy(
            key: String,
            by: Long,
            ttl: Duration,
        ): Long = values.merge(key, by.toString()) { a, b -> (a.toLong() + b.toLong()).toString() }!!.toLong()

        override suspend fun incrementRenewing(key: String, ttl: Duration): Long {
            if (failNextIncrement.compareAndSet(true, false)) error("redis down")
            return increment(key, ttl)
        }

        override suspend fun hashSet(
            key: String,
            fields: Map<String, String>,
            ttl: Duration,
        ) = Unit

        override suspend fun hashGetAll(key: String) = emptyMap<String, String>()

        override suspend fun hashTake(key: String) = emptyMap<String, String>()

        override suspend fun hashDelete(key: String, field: String) = false

        override suspend fun hashIncrement(
            key: String,
            field: String,
            by: Long,
        ): Long? = null

        override suspend fun ttl(key: String): Duration? = null

        override suspend fun publish(channel: String, message: String) {
            published += channel to message
            channel(channel).emit(message)
        }

        override fun subscribe(channel: String): Flow<String> = channel(channel)
    }

    /** What a module's [RealtimeInbound] was handed, in order. */
    private class RecordingInbound : RealtimeInbound {
        val received = Channel<Triple<UserId, DeviceId, ClientFrame>>(Channel.UNLIMITED)

        override suspend fun receive(
            userId: UserId,
            deviceId: DeviceId,
            frame: ClientFrame,
        ): Resource<Unit> {
            if (frame.type == "boom") error("handler failed")
            received.send(Triple(userId, deviceId, frame))
            return Resource.success(Unit)
        }
    }

    private class RecordingPush : PushGateway {
        val sent = CopyOnWriteArrayList<Pair<PushTarget, PushMessage>>()

        override suspend fun send(target: PushTarget, message: PushMessage): Resource<PushReceipt> {
            sent += target to message
            return Resource.success(PushReceipt("receipt", "test"))
        }
    }

    private val registrations =
        object : PushRegistrations {
            override suspend fun pushTarget(userId: UserId) = PushRegistration("android", "token-$userId")

            override suspend fun forgetVoipToken(userId: UserId, voipToken: String) = Unit
        }

    /** APNs not configured: rings go through FCM. */
    private object NoVoip : VoipPushGateway {
        override val enabled = false

        override suspend fun ring(voipToken: String, ring: VoipRing) = VoipPushResult.FAILED

        override suspend fun ended(voipToken: String, ended: VoipRingEnded) = VoipPushResult.FAILED
    }

    /** A fake APNs: records each ring and answers [result]. */
    private class RecordingVoip(var result: VoipPushResult = VoipPushResult.SENT) : VoipPushGateway {
        val rang = CopyOnWriteArrayList<Pair<String, VoipRing>>()

        override val enabled = true

        override suspend fun ring(voipToken: String, ring: VoipRing): VoipPushResult {
            rang += voipToken to ring
            return result
        }

        val ended = CopyOnWriteArrayList<Pair<String, VoipRingEnded>>()

        override suspend fun ended(voipToken: String, ended: VoipRingEnded): VoipPushResult {
            this.ended += voipToken to ended
            return result
        }
    }

    /** An iPhone with an FCM token and, unless [voipToken] is null, a PushKit token; remembers what was forgotten. */
    private class IphoneRegistrations(var voipToken: String? = "ab12cd34ef56ab12cd34") : PushRegistrations {
        val forgotten = CopyOnWriteArrayList<String>()

        override suspend fun pushTarget(userId: UserId) = PushRegistration("ios", "fcm-$userId", voipToken)

        override suspend fun forgetVoipToken(userId: UserId, voipToken: String) {
            forgotten += voipToken
            if (this.voipToken == voipToken) this.voipToken = null
        }
    }

    /** Counts what the hub reports, by metric name and labels. */
    private class RecordingTelemetry : Telemetry by NoopTelemetry {
        val counts = ConcurrentHashMap<Pair<String, Map<String, String>>, Long>()

        override fun count(
            metric: String,
            labels: Map<String, String>,
            by: Long,
        ) {
            counts.merge(metric to labels, by, Long::plus)
        }
    }

    private val user = UserId.new()
    private val device = DeviceId.new()
    private val session = SessionId.new()
    private val laterSession = SessionId.new()
    private val newDevice = DeviceId.new()
    private val otherUser = UserId.new()

    private val verifier =
        object : TokenVerifier {
            override suspend fun verify(accessToken: String): Resource<Principal> =
                when (accessToken) {
                    "good" -> Resource.success(Principal(user, device, session, Scope.APP))

                    // The same phone after signing out and back in: a new session.
                    "later" -> Resource.success(Principal(user, device, laterSession, Scope.APP))

                    "new-phone" -> Resource.success(Principal(user, newDevice, SessionId.new(), Scope.APP))

                    "other" -> Resource.success(Principal(otherUser, DeviceId.new(), SessionId.new(), Scope.APP))

                    else -> Resource.error(SharedError.TokenInvalid)
                }
        }

    private fun frame(
        seq: Long,
        module: String = "users",
        type: String = "contact.joined",
        data: Map<String, Any> = emptyMap(),
    ) = RealtimeEnvelope(
        module,
        type,
        "id-$seq",
        seq,
        Instant.now(),
        JsonObject(
            data.mapValues { (_, value) ->
                when (value) {
                    is Boolean -> JsonPrimitive(value)
                    is List<*> -> JsonArray(value.map { JsonPrimitive(it.toString()) })
                    else -> JsonPrimitive(value.toString())
                }
            },
        ),
    )

    private val chat = ChatId.new()
    private val messageId = UUID.randomUUID()

    /** A typed `messaging` frame, encoded as messaging encodes it. */
    private fun <T> typed(
        type: String,
        serializer: KSerializer<T>,
        data: T,
    ) = RealtimeEnvelope.of("messaging", type, 1, data, serializer)

    private val sender = UserId.new()
    private val sentAt = Instant.parse("2026-11-13T10:15:30Z")

    private fun newMessage(pushable: Boolean, ciphertext: String? = "AQJjaXBoZXI=") =
        typed(
            MessageNewFrame.TYPE,
            MessageNewFrame.serializer(),
            MessageNewFrame(messageId, chat, sender, MessageKind.MESSAGE, pushable, sentAt, ciphertext = ciphertext),
        )

    private fun membersAdded(userIds: List<UserId>) =
        typed(MemberAddedFrame.TYPE, MemberAddedFrame.serializer(), MemberAddedFrame(chat, userIds, UserId.new()))

    private fun hub(
        redis: RedisScope = MemoryRedis(),
        replays: List<RealtimeModule> = emptyList(),
        inbound: List<RealtimeInboundModule> = emptyList(),
        nodeId: String = "node-1",
        telemetry: Telemetry = NoopTelemetry,
        nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    ) = SocketHub(
        redis,
        verifier,
        { replays },
        { inbound },
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
        telemetry,
        nodeId,
        nowMillis,
    )

    private fun ApplicationTestBuilder.serve(hub: SocketHub) {
        application {
            install(WebSockets) { maxFrameSize = SocketHub.MAX_FRAME_BYTES }
            routing { route("/v1") { hub.routes(this) } }
        }
    }

    private suspend fun DefaultClientWebSocketSession.closedWith(): CloseReason? =
        withTimeout(3000) {
            // Drain until the server's close arrives; the reason is only complete once incoming ends.
            while (incoming.receiveCatching().isSuccess) Unit
            closeReason.await()
        }

    private suspend fun DefaultClientWebSocketSession.nextFrame(): RealtimeEnvelope =
        CircasoJson.decodeFromString(
            RealtimeEnvelope.serializer(),
            withTimeout(3000) { (incoming.receive() as Frame.Text).readText() },
        )

    private suspend fun DefaultClientWebSocketSession.authenticate(token: String = "good") {
        send(Frame.Text("""{"type":"auth","accessToken":"$token"}"""))
        // The socket is registered once auth is read; give the server a moment before frames are sent its way.
        delay(200)
    }

    @Test
    fun `a phone that authenticates catches up and then receives delivered frames`() =
        testApplication {
            val replay =
                RealtimeModule(
                    "users",
                    object : RealtimeReplay {
                        override suspend fun since(userId: UserId, seq: Long) = Resource.success(listOf(frame(seq + 1)))
                    },
                )
            val hub = hub(replays = listOf(replay))
            serve(hub)
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/v1/ws") {
                send(Frame.Text("""{"type":"auth","accessToken":"good","last":[{"module":"users","seq":41}]}"""))
                assertEquals(42, nextFrame().seq)

                assertTrue(hub.deliver(user, frame(43)))
                assertEquals(43, nextFrame().seq)
            }
        }

    @Test
    fun `a socket writes ws open with its auth and replay times, and ws close with its life and frames`() {
        val captured = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger("com.circaso.gateway.realtime.SocketHub") as LogbackLogger
        logger.addAppender(captured)
        try {
            testApplication {
                val replay =
                    RealtimeModule(
                        "users",
                        object : RealtimeReplay {
                            override suspend fun since(userId: UserId, seq: Long) =
                                Resource.success(listOf(frame(seq + 1), frame(seq + 2)))
                        },
                    )
                val hub = hub(replays = listOf(replay))
                serve(hub)
                val client = createClient { install(ClientWebSockets) }

                client.webSocket("/v1/ws") {
                    send(Frame.Text("""{"type":"auth","accessToken":"good","last":[{"module":"users","seq":41}]}"""))
                    assertEquals(42, nextFrame().seq)
                    assertEquals(43, nextFrame().seq)
                    send(Frame.Text("""{"module":"nobody","type":"typing","data":{}}"""))
                    close(CloseReason(CloseReason.Codes.NORMAL, "bye"))
                }
                withTimeout(3000) { while (captured.list.none { it.message == "ws.close" }) delay(20) }
            }
        } finally {
            logger.detachAppender(captured)
        }

        fun line(message: String) =
            captured.list
                .single { it.message == message }
                .argumentArray
                .joinToString(" ") { it.toString() }

        val open = line("ws.open")
        listOf("kind=ws", "userId=$user", "authMs=", "replayMs=", "replayed=2").forEach {
            assertTrue(it in open, "$it in: $open")
        }
        val close = line("ws.close")
        listOf("lifetimeMs=", "framesIn=1", "framesOut=2", "closeCode=1000").forEach {
            assertTrue(it in close, "$it in: $close")
        }
        assertTrue("good" !in open + close, "the token never reaches a log line")
    }

    @Test
    fun `a bad token closes the socket and nothing is delivered to it`() =
        testApplication {
            val hub = hub()
            serve(hub)
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/v1/ws") {
                send(Frame.Text("""{"type":"auth","accessToken":"bad"}"""))
                withTimeout(3000) { incoming.receiveCatching() }
            }
            assertEquals(false, hub.deliver(user, frame(1)))
        }

    @Test
    fun `a phone frame goes to the module it names, with the user and phone of the token`() =
        testApplication {
            val messaging = RecordingInbound()
            serve(hub(inbound = listOf(RealtimeInboundModule("messaging", messaging))))
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/v1/ws") {
                authenticate()
                send(Frame.Text("""{"module":"messaging","type":"ack","data":{"messageIds":["m1"]}}"""))

                val (userId, deviceId, received) = withTimeout(3000) { messaging.received.receive() }
                assertEquals(user, userId)
                assertEquals(device, deviceId)
                assertEquals("ack", received.type)
                assertEquals("""{"messageIds":["m1"]}""", received.data.toString())
            }
        }

    @Test
    fun `frames for unknown modules, unreadable frames and a failing handler leave the socket open`() =
        testApplication {
            val messaging = RecordingInbound()
            serve(hub(inbound = listOf(RealtimeInboundModule("messaging", messaging))))
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/v1/ws") {
                authenticate()
                send(Frame.Text("""{"module":"wallet","type":"ack"}"""))
                send(Frame.Text("""{"type":"pong"}"""))
                send(Frame.Text("not json"))
                send(Frame.Text("""{"module":"messaging","type":"boom"}"""))
                send(Frame.Text("""{"module":"messaging","type":"typing","data":{"chatId":"c1","on":true}}"""))

                val received = withTimeout(3000) { messaging.received.receive() }.third
                assertEquals("typing", received.type, "only the messaging frame that worked reached messaging")
                assertNull(withTimeoutOrNull(300) { messaging.received.receive() })
            }
        }

    @Test
    fun `a phone frame sent instead of auth closes the socket and reaches no module`() =
        testApplication {
            val messaging = RecordingInbound()
            serve(hub(inbound = listOf(RealtimeInboundModule("messaging", messaging))))
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/v1/ws") {
                send(Frame.Text("""{"module":"messaging","type":"ack","data":{"messageIds":["m1"]}}"""))
                withTimeout(3000) { incoming.receiveCatching() }
            }
            assertNull(withTimeoutOrNull(300) { messaging.received.receive() })
        }

    @Test
    fun `a typing frame to a group is one publish on rt fanout and no Redis read`() =
        runBlocking {
            val redis = MemoryRedis()
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(redis), push, registrations, NoVoip)
            val members = List(50) { UserId.new() }

            realtime.deliverMany(members, frame(1, "messaging", "typing", mapOf("chatId" to "c1", "on" to true)))

            assertEquals(listOf("fanout"), redis.published.map { it.first })
            val message = CircasoJson.decodeFromString(NodeMessage.serializer(), redis.published.single().second)
            assertEquals(members, (message as NodeMessage.Frames).userIds)
            assertEquals(0, redis.singleReads.get(), "no GET")
            assertEquals(0, redis.pipelinedReads.get(), "no lookup of who is offline")
            assertTrue(push.sent.isEmpty())
        }

    @Test
    fun `every node writes a fan-out frame to its own sockets only`() =
        testApplication {
            val redis = MemoryRedis()
            val nodeOne = hub(redis, nodeId = "node-1")
            val nodeTwo = hub(redis, nodeId = "node-2")
            nodeOne.start()
            nodeTwo.start()
            application {
                install(WebSockets)
                routing {
                    route("/one") { nodeOne.routes(this) }
                    route("/two") { nodeTwo.routes(this) }
                }
            }
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/one/ws") {
                val first = this
                authenticate("good")
                client.webSocket("/two/ws") {
                    authenticate("other")
                    val readsBefore = redis.singleReads.get()

                    nodeOne.deliverMany(listOf(user, otherUser, UserId.new()), frame(7, "messaging", "receipt"))

                    assertEquals(7, first.nextFrame().seq, "node one wrote to its socket")
                    assertEquals(7, nextFrame().seq, "node two wrote to its socket")
                    assertNull(withTimeoutOrNull(300) { first.incoming.receive() }, "and only once")
                    assertNull(withTimeoutOrNull(300) { incoming.receive() }, "and only once")
                    assertEquals(readsBefore, redis.singleReads.get(), "from memory, with no Redis read")
                    assertEquals(1, redis.published.size)
                }
            }
        }

    @Test
    fun `deliverMany with nobody to tell touches nothing`() =
        runBlocking {
            val redis = MemoryRedis()

            hub(redis).deliverMany(emptyList(), frame(1))

            assertTrue(redis.published.isEmpty())
        }

    @Test
    fun `offline members of a group get an ids-only new-message push, online ones none`() =
        runBlocking {
            val redis = MemoryRedis()
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(redis), push, registrations, NoVoip)
            val (online, offline, alsoOffline) = List(3) { UserId.new() }
            redis.values["conn:$online"] = "node-2"

            realtime.deliverMany(
                listOf(online, offline, alsoOffline),
                newMessage(pushable = true),
            )

            assertEquals(setOf("token-$offline", "token-$alsoOffline"), push.sent.map { it.first.token }.toSet())
            assertEquals(1, redis.pipelinedReads.get(), "who is offline, in one pipelined lookup")
            assertEquals(0, redis.singleReads.get())
            push.sent.forEach { (_, message) ->
                assertEquals(
                    PushPayload(
                        chat.toString(),
                        messageId.toString(),
                        senderId = sender.toString(),
                        sentAt = sentAt.toString(),
                        ciphertext = "AQJjaXBoZXI=",
                    ),
                    message.data,
                )
                assertEquals("New message", message.body, "no text from the chat")
                assertTrue(message.dataOnly, "the app fetches, decrypts and words it")
            }
        }

    @Test
    fun `a message too long for a push goes without its ciphertext, still naming its sender`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(MemoryRedis()), push, registrations, NoVoip)
            val offline = UserId.new()

            realtime.deliverMany(listOf(offline), newMessage(pushable = true, ciphertext = "A".repeat(2_801)))

            val data =
                push.sent
                    .single()
                    .second.data
            assertEquals(null, data.ciphertext, "APNs and FCM take 4 KB in all")
            assertEquals(sender.toString(), data.senderId)
        }

    @Test
    fun `Asha back after maintenance pushes offline people once each, opening Asha, and online ones get the frame`() =
        runBlocking {
            val redis = MemoryRedis()
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(redis), push, registrations, NoVoip)
            val (online, offline) = List(2) { UserId.new() }
            redis.values["conn:$online"] = "node-2"

            fun status(available: Boolean) =
                RealtimeEnvelope.of(
                    AssistantFrames.MODULE,
                    AssistantFrames.STATUS,
                    0,
                    AssistantStatusFrame(available, "2026-11-07T12:00:00Z"),
                    AssistantStatusFrame.serializer(),
                )

            realtime.deliverMany(listOf(online, offline), status(available = true))
            realtime.deliverMany(listOf(offline), status(available = false))

            val (target, message) = push.sent.single()
            assertEquals("token-$offline", target.token)
            assertEquals("Asha is back", message.title)
            assertEquals("Ask me anything.", message.body)
            assertEquals(PushPayload(kind = "asha.back"), message.data)
            assertTrue(!message.dataOnly, "no personal data: the phone shows it as it is")
        }

    @Test
    fun `a support reply pushes the ticket's number and id from Circaso Support, a status change never`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)
            val user = UserId.new()
            val ticketId = TicketId.new()

            realtime.deliver(
                user,
                RealtimeEnvelope.of(
                    SupportFrames.MODULE,
                    SupportFrames.TICKET_REPLIED,
                    1,
                    TicketRepliedFrame(ticketId, "CS-000123", TicketStatus.PENDING_USER),
                    TicketRepliedFrame.serializer(),
                ),
            )
            realtime.deliver(
                user,
                RealtimeEnvelope.of(
                    SupportFrames.MODULE,
                    SupportFrames.TICKET_UPDATED,
                    2,
                    TicketUpdatedFrame(ticketId, "CS-000123", TicketStatus.RESOLVED),
                    TicketUpdatedFrame.serializer(),
                ),
            )

            val (_, message) = push.sent.single()
            assertEquals("Circaso Support", message.title)
            assertEquals("We replied to your ticket CS-000123.", message.body)
            assertEquals(PushPayload(kind = "support.ticket", ticketId = ticketId.toString()), message.data)
        }

    @Test
    fun `a message that is not pushable wakes nobody and looks nobody up`() =
        runBlocking {
            val redis = MemoryRedis()
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(redis), push, registrations, NoVoip)

            realtime.deliverMany(
                List(3) { UserId.new() },
                newMessage(pushable = false),
            )

            assertTrue(push.sent.isEmpty())
            assertEquals(0, redis.pipelinedReads.get())
        }

    @Test
    fun `a new-message frame without pushable wakes nobody`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)

            realtime.deliverMany(
                List(3) { UserId.new() },
                frame(1, "messaging", "message.new", mapOf("chatId" to "c1", "messageId" to "m1")),
            )
            realtime.deliver(UserId.new(), frame(2, "messaging", "message.new", mapOf("chatId" to "c1")))

            assertTrue(push.sent.isEmpty())
        }

    @Test
    fun `only the people added to a group are pushed for member added`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)
            val (first, second, member) = List(3) { UserId.new() }

            realtime.deliverMany(
                listOf(first, second, member),
                membersAdded(listOf(first, second)),
            )

            assertEquals(setOf("token-$first", "token-$second"), push.sent.map { it.first.token }.toSet())
            assertEquals(2, push.sent.size, "the member already in is not woken")
            assertTrue(push.sent.all { it.second.dataOnly }, "the phone words it from the sealed group name")
            assertEquals(
                PushPayload(chatId = chat.toString()),
                push.sent
                    .first()
                    .second.data,
            )
        }

    @Test
    fun `a member added frame without userIds wakes nobody`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)
            val added = UserId.new()

            realtime.deliverMany(
                listOf(added),
                frame(1, "messaging", "member.added", mapOf("chatId" to "c1", "userId" to added)),
            )

            assertTrue(push.sent.isEmpty())
        }

    @Test
    fun `frames that are not push-worthy are not pushed to offline users`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)

            realtime.deliverMany(List(3) { UserId.new() }, frame(1, "messaging", "receipt"))
            realtime.deliver(UserId.new(), frame(2, "messaging", "typing"))

            assertTrue(push.sent.isEmpty())
        }

    @Test
    fun `the 101st phone frame in a second is dropped and counted, and the socket stays open`() =
        testApplication {
            val messaging = RecordingInbound()
            val telemetry = RecordingTelemetry()
            val clock = AtomicLong(0)
            val hub =
                hub(
                    inbound = listOf(RealtimeInboundModule("messaging", messaging)),
                    telemetry = telemetry,
                    nowMillis = { clock.get() },
                )
            serve(hub)
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/v1/ws") {
                authenticate()
                repeat(101) { send(Frame.Text("""{"module":"messaging","type":"read","data":{"n":$it}}""")) }

                val received = List(100) { withTimeout(3000) { messaging.received.receive() }.third }
                assertEquals("""{"n":99}""", received.last().data.toString(), "the first 100 went through in order")
                assertNull(withTimeoutOrNull(300) { messaging.received.receive() }, "the 101st was dropped")
                val dropped = Metrics.GATEWAY_SOCKET_FRAMES_DROPPED to mapOf("reason" to "rate_limited")
                assertEquals(1L, telemetry.counts[dropped])

                assertTrue(hub.deliver(user, frame(5)), "the socket is still registered")
                assertEquals(5, nextFrame().seq, "and still open")

                clock.set(1_000)
                send(Frame.Text("""{"module":"messaging","type":"read","data":{"n":"next second"}}"""))
                assertEquals("read", withTimeout(3000) { messaging.received.receive() }.third.type)
            }
        }

    @Test
    fun `a frame over 64 KB closes only that socket with too big, and the hub keeps serving`() =
        testApplication {
            val messaging = RecordingInbound()
            val hub = hub(inbound = listOf(RealtimeInboundModule("messaging", messaging)))
            serve(hub)
            val client = createClient { install(ClientWebSockets) }
            val padding = "x".repeat(SocketHub.MAX_FRAME_BYTES.toInt())

            client.webSocket("/v1/ws") {
                authenticate()
                send(Frame.Text("""{"module":"messaging","type":"read","data":{"p":"$padding"}}"""))

                assertEquals(CloseReason.Codes.TOO_BIG.code, closedWith()?.code)
            }
            assertNull(withTimeoutOrNull(300) { messaging.received.receive() }, "the frame reached no module")
            delay(200)
            assertEquals(false, hub.deliver(user, frame(1)), "the closed socket was unregistered")

            client.webSocket("/v1/ws") {
                authenticate()
                assertTrue(hub.deliver(user, frame(2)))
                assertEquals(2, nextFrame().seq, "a new socket works as before")
            }
        }

    @Test
    fun `an auth frame over 64 KB is closed with too big`() =
        testApplication {
            serve(hub())
            val client = createClient { install(ClientWebSockets) }
            val padding = "x".repeat(SocketHub.MAX_FRAME_BYTES.toInt())

            client.webSocket("/v1/ws") {
                send(Frame.Text("""{"type":"auth","accessToken":"$padding"}"""))

                assertEquals(CloseReason.Codes.TOO_BIG.code, closedWith()?.code)
            }
        }

    @Test
    fun `a malformed last is closed with invalid last, not auth required`() =
        testApplication {
            serve(hub())
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/v1/ws") {
                send(Frame.Text("""{"type":"auth","accessToken":"good","last":[{"module":"users","seq":"x"}]}"""))

                assertEquals(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "invalid last"), closedWith())
            }
        }

    @Test
    fun `each refused auth frame gets its own close reason`() =
        testApplication {
            serve(hub())
            val client = createClient { install(ClientWebSockets) }
            val cases =
                mapOf(
                    """{"module":"messaging","type":"ack"}""" to "auth required",
                    "not json" to "auth required",
                    """{"type":"auth","accessToken":"good","last":[1]}""" to "invalid last",
                    """{"type":"auth","accessToken":"good","last":{"users":4}}""" to "invalid last",
                    """{"type":"auth","accessToken":"good","last":null}""" to "invalid last",
                    """{"type":"auth","accessToken":"good","last":[{"module":"users"}]}""" to "invalid last",
                    """{"type":"auth","accessToken":"good","last":[{"module":"users","seq":-1}]}""" to "invalid last",
                    """{"type":"auth","accessToken":"good","last":[{"module":"users","seq":1},""" +
                        """{"module":"users","seq":2}]}""" to "invalid last",
                    """{"type":"auth","accessToken":"bad","last":[{"module":"users","seq":4}]}""" to "unauthorized",
                )

            cases.forEach { (first, reason) ->
                client.webSocket("/v1/ws") {
                    send(Frame.Text(first))
                    assertEquals(reason, closedWith()?.message, first)
                }
            }
        }

    @Test
    fun `signing out sends session revoked and closes only that session's socket`() =
        testApplication {
            val redis = MemoryRedis()
            val hub = hub(redis)
            hub.start()
            serve(hub)
            val signedOut = gatewayIdentitySubscription(hub).handlers.getValue(SignedOut.TYPE)
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/v1/ws") {
                val ended = this
                authenticate("good")
                client.webSocket("/v1/ws") {
                    authenticate("later")
                    redis.awaitReady("fanout", 1, "conn:$user", "node-1")

                    signedOut.handle(EventEnvelope.of(SignedOut(user, session), SignedOut.serializer()))

                    val revoked = ended.nextFrame()
                    assertEquals("system" to "session.revoked", revoked.module to revoked.type)
                    assertEquals(SessionRevokedFrame, revoked.decodeData<SessionRevokedFrame>())
                    assertEquals("{}", revoked.data.toString())
                    assertEquals(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "session revoked"), ended.closedWith())

                    assertTrue(hub.deliver(user, frame(9)))
                    assertEquals(9, nextFrame().seq, "the new session's socket stays open")
                }
            }
        }

    @Test
    fun `a sign-out reaches the old session's socket on node one while rt conn points at node two`() =
        testApplication {
            val redis = MemoryRedis()
            val (nodeOne, nodeTwo) = twoNodes(redis)
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/one/ws") {
                val ended = this
                authenticate("good")
                client.webSocket("/two/ws") {
                    authenticate("later")
                    redis.awaitReady("fanout", 2, "conn:$user", "node-2")

                    gatewayIdentitySubscription(nodeTwo)
                        .handlers
                        .getValue(SignedOut.TYPE)
                        .handle(EventEnvelope.of(SignedOut(user, session), SignedOut.serializer()))

                    assertEquals("session.revoked", ended.nextFrame().type)
                    assertEquals("session revoked", ended.closedWith()?.message)
                    val revoke = CircasoJson.decodeFromString(NodeMessage.serializer(), redis.published.single().second)
                    assertEquals("fanout", redis.published.single().first, "one publish every node reads")
                    assertEquals(NodeMessage.Revoke(user, sessionId = session), revoke, "by session, not by phone")

                    assertTrue(nodeOne.deliver(user, frame(9)))
                    assertEquals(9, nextFrame().seq, "the newer session's socket on node two stays open")
                }
            }
        }

    @Test
    fun `a replaced session's socket is closed on its own node without the frame that signs the person out`() =
        endsSilently(
            EventEnvelope.of(SessionReplaced(user, session), SessionReplaced.serializer()),
            reason = "session replaced",
        )

    @Test
    fun `a removed phone's socket is closed on its own node without the frame that signs the person out`() =
        endsSilently(EventEnvelope.of(DeviceRemoved(user, session), DeviceRemoved.serializer()), "phone removed")

    /** [event], handled on node two, closes the session's socket on node one with nothing sent; another stays open. */
    private fun endsSilently(event: EventEnvelope, reason: String) =
        testApplication {
            val redis = MemoryRedis()
            val (nodeOne, nodeTwo) = twoNodes(redis)
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/one/ws") {
                val ended = this
                authenticate("good")
                client.webSocket("/two/ws") {
                    authenticate("later")
                    redis.awaitReady("fanout", 2, "conn:$user", "node-2")

                    gatewayIdentitySubscription(nodeTwo).handlers.getValue(event.type).handle(event)

                    // The next thing the old socket hears is its end: `session.revoked` would sign the person out.
                    val heard = withTimeout(3000) { ended.incoming.receiveCatching().getOrNull() }
                    assertNull(heard, "no frame of any kind")
                    assertEquals(CloseReason(CloseReason.Codes.VIOLATED_POLICY, reason), ended.closeReason.await())
                    assertTrue(nodeOne.deliver(user, frame(9)))
                    assertEquals(9, nextFrame().seq, "the other session's socket stays open")
                }
            }
        }

    @Test
    fun `a replaced phone's socket on node one is revoked while the new phone's on node two stays open`() =
        testApplication {
            val redis = MemoryRedis()
            val (_, nodeTwo) = twoNodes(redis)
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/one/ws") {
                val oldPhone = this
                authenticate("good")
                client.webSocket("/two/ws") {
                    authenticate("new-phone")
                    redis.awaitReady("fanout", 2, "conn:$user", "node-2")

                    gatewayIdentitySubscription(nodeTwo)
                        .handlers
                        .getValue(DeviceReplaced.TYPE)
                        .handle(
                            EventEnvelope.of(DeviceReplaced(user, device, newDevice), DeviceReplaced.serializer()),
                        )

                    assertEquals("session.revoked", oldPhone.nextFrame().type)
                    assertEquals("session revoked", oldPhone.closedWith()?.message)
                    assertTrue(nodeTwo.deliver(user, frame(3)))
                    assertEquals(3, nextFrame().seq, "the new phone's socket stays open")
                }
            }
        }

    @Test
    fun `a relinked account has every socket of that user closed on every node, and nobody else's`() =
        testApplication {
            val redis = MemoryRedis()
            val (nodeOne, _) = twoNodes(redis)
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/one/ws") {
                val first = this
                authenticate("good")
                client.webSocket("/two/ws") {
                    val second = this
                    authenticate("new-phone")
                    client.webSocket("/two/ws") {
                        authenticate("other")
                        redis.awaitReady("fanout", 2, "conn:$otherUser", "node-2")

                        gatewayIdentitySubscription(nodeOne)
                            .handlers
                            .getValue(AccountRelinked.TYPE)
                            .handle(EventEnvelope.of(AccountRelinked(user, "google"), AccountRelinked.serializer()))

                        listOf(first, second).forEach { socket ->
                            assertEquals("session.revoked", socket.nextFrame().type)
                            assertEquals("session revoked", socket.closedWith()?.message)
                        }
                        assertTrue(nodeOne.deliver(otherUser, frame(4)))
                        assertEquals(4, nextFrame().seq, "another user's socket stays open")
                    }
                }
            }
        }

    @Test
    fun `a node message that fails is skipped and the channel keeps delivering`() =
        testApplication {
            val redis = MemoryRedis()
            val hub = hub(redis)
            hub.start()
            serve(hub)
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/v1/ws") {
                authenticate()
                redis.awaitReady("fanout", 1, "conn:$user", "node-1")
                redis.failNextIncrement.set(true)

                hub.revoke(user)
                hub.deliverMany(listOf(user), frame(6, "messaging", "receipt"))

                assertEquals(6, nextFrame().seq, "the fan-out listener survived the failed revoke")
                assertTrue(hub.deliver(user, frame(7)))
                assertEquals(7, nextFrame().seq)
            }
        }

    @Test
    fun `an incoming call wakes the phone data-only for the ring, and a missed call is an alert`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)
            val (caller, callee) = List(2) { UserId.new() }
            val callId = CallId.new()

            realtime.deliver(
                callee,
                RealtimeEnvelope.of(
                    CallFrames.MODULE,
                    CallFrames.RINGING,
                    1,
                    CallRingingFrame(callId, chat, "VIDEO", caller, "Wanjiru"),
                    CallRingingFrame.serializer(),
                ),
            )

            fun ended(reason: String, calleeState: String) =
                RealtimeEnvelope.of(
                    CallFrames.MODULE,
                    CallFrames.ENDED,
                    2,
                    CallSnapshot(
                        callId = callId,
                        chatId = chat,
                        kind = "VOICE",
                        state = "ENDED",
                        startedBy = caller,
                        createdAt = "2026-10-29T10:00:00Z",
                        endReason = reason,
                        participants =
                            listOf(
                                CallParticipantSnapshot(caller, "Wanjiru", "LEFT", true, false, emptyList()),
                                CallParticipantSnapshot(callee, "Otieno", calleeState, true, false, emptyList()),
                            ),
                    ),
                    CallSnapshot.serializer(),
                )
            realtime.deliver(callee, ended("MISSED", "MISSED"))
            realtime.deliver(caller, ended("MISSED", "MISSED"))
            realtime.deliver(callee, ended("CANCELLED", "MISSED"))
            realtime.deliver(callee, ended("COMPLETED", "LEFT"))

            val (ring, missed, cancelled) = push.sent.map { it.second }
            assertEquals(3, push.sent.size, "the caller and a finished call push nothing")
            assertTrue(ring.dataOnly)
            assertEquals(45L, ring.ttlSeconds)
            assertEquals("Incoming video call", ring.title)
            assertEquals(callId.toString(), ring.data.callId)
            assertEquals("call.ringing", ring.data.kind)
            assertEquals("Wanjiru", ring.data.callerName)
            assertTrue(missed.dataOnly, "the phone words it, so Notification privacy can hide the name")
            assertEquals("Missed call from Wanjiru", missed.body)
            assertEquals("call.missed", missed.data.kind)
            assertEquals(caller.toString(), missed.data.userId, "the phone shows the caller's photo")
            assertTrue(cancelled.dataOnly, "the phone stops ringing and words it itself")
        }

    private fun ringing(callId: CallId, caller: UserId) =
        RealtimeEnvelope.of(
            CallFrames.MODULE,
            CallFrames.RINGING,
            1,
            CallRingingFrame(callId, chat, "VIDEO", caller, "Wanjiru"),
            CallRingingFrame.serializer(),
        )

    @Test
    fun `an offline iPhone with a PushKit token rings through APNs VoIP, not FCM too`() =
        runBlocking {
            val push = RecordingPush()
            val voip = RecordingVoip(VoipPushResult.SENT)
            val iphone = IphoneRegistrations()
            val realtime = GatewayRealtime(hub(), push, iphone, voip)
            val (caller, callee) = List(2) { UserId.new() }
            val callId = CallId.new()

            realtime.deliver(callee, ringing(callId, caller))

            val (token, ring) = voip.rang.single()
            assertEquals("ab12cd34ef56ab12cd34", token)
            assertEquals(VoipRing(callId.toString(), chat.toString(), "VIDEO", "Wanjiru"), ring)
            assertTrue(push.sent.isEmpty(), "no FCM ring as well, or the phone would ring twice")
            assertTrue(iphone.forgotten.isEmpty())
        }

    @Test
    fun `an iPhone whose socket still looks open rings through VoIP too, since iOS may have suspended it`() =
        testApplication {
            val push = RecordingPush()
            val voip = RecordingVoip(VoipPushResult.SENT)
            val hub = hub()
            serve(hub)
            val realtime = GatewayRealtime(hub, push, IphoneRegistrations(), voip)
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/v1/ws") {
                authenticate()
                realtime.deliver(user, ringing(CallId.new(), UserId.new()))

                assertEquals(1, voip.rang.size, "a VoIP ring alongside the frame")
                assertTrue(push.sent.isEmpty(), "no FCM push to a phone with a socket")
                // Anything that isn't a ring is the frame alone.
                realtime.deliver(user, frame(5))
                assertEquals(1, voip.rang.size)
            }
        }

    @Test
    fun `an Android phone whose socket still looks open gets the FCM ring too, since it may have just left the app`() =
        testApplication {
            val push = RecordingPush()
            val hub = hub()
            serve(hub)
            val realtime = GatewayRealtime(hub, push, registrations, NoVoip)
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/v1/ws") {
                authenticate()
                realtime.deliver(user, ringing(CallId.new(), UserId.new()))

                val (target, message) = push.sent.single()
                assertEquals(PushPlatform.ANDROID, target.platform)
                assertEquals("call.ringing", message.data.kind)
                // Anything that isn't a ring is the frame alone.
                realtime.deliver(user, frame(5))
                assertEquals(1, push.sent.size)
            }
        }

    @Test
    fun `a PushKit token APNs refuses is forgotten and the ring falls back to FCM`() =
        runBlocking {
            val push = RecordingPush()
            val voip = RecordingVoip(VoipPushResult.TOKEN_INVALID)
            val iphone = IphoneRegistrations()
            val realtime = GatewayRealtime(hub(), push, iphone, voip)
            val (caller, callee) = List(2) { UserId.new() }

            realtime.deliver(callee, ringing(CallId.new(), caller))

            assertEquals(1, voip.rang.size)
            assertEquals(listOf("ab12cd34ef56ab12cd34"), iphone.forgotten)
            val (target, message) = push.sent.single()
            assertEquals(PushPlatform.IOS, target.platform)
            assertEquals("fcm-$callee", target.token)
            assertEquals("call.ringing", message.data.kind)

            // the next ring has no PushKit token left, so it goes straight to FCM
            realtime.deliver(callee, ringing(CallId.new(), caller))
            assertEquals(1, voip.rang.size)
            assertEquals(2, push.sent.size)
        }

    @Test
    fun `a VoIP send that fails for another reason keeps the token and falls back to FCM`() =
        runBlocking {
            val push = RecordingPush()
            val voip = RecordingVoip(VoipPushResult.FAILED)
            val iphone = IphoneRegistrations()
            val realtime = GatewayRealtime(hub(), push, iphone, voip)
            val (caller, callee) = List(2) { UserId.new() }

            realtime.deliver(callee, ringing(CallId.new(), caller))

            assertEquals(1, voip.rang.size)
            assertTrue(iphone.forgotten.isEmpty())
            assertEquals(
                "call.ringing",
                push.sent
                    .single()
                    .second.data.kind,
            )
        }

    @Test
    fun `without a PushKit token, with APNs off, or for anything but a ring, iPhones get FCM as before`() =
        runBlocking {
            val (caller, callee) = List(2) { UserId.new() }

            // no PushKit token
            val push = RecordingPush()
            val voip = RecordingVoip()
            GatewayRealtime(hub(), push, IphoneRegistrations(voipToken = null), voip).deliver(
                callee,
                ringing(CallId.new(), caller),
            )
            assertTrue(voip.rang.isEmpty())
            assertEquals(
                "call.ringing",
                push.sent
                    .single()
                    .second.data.kind,
            )

            // APNs not configured
            val offPush = RecordingPush()
            GatewayRealtime(
                hub(),
                offPush,
                IphoneRegistrations(),
                NoVoip,
            ).deliver(callee, ringing(CallId.new(), caller))
            assertEquals(
                "call.ringing",
                offPush.sent
                    .single()
                    .second.data.kind,
            )

            // a missed call is FCM's, token or not
            val missedPush = RecordingPush()
            val missedVoip = RecordingVoip()
            val callId = CallId.new()
            GatewayRealtime(hub(), missedPush, IphoneRegistrations(), missedVoip).deliver(
                callee,
                RealtimeEnvelope.of(
                    CallFrames.MODULE,
                    CallFrames.ENDED,
                    2,
                    CallSnapshot(
                        callId = callId,
                        chatId = chat,
                        kind = "VOICE",
                        state = "ENDED",
                        startedBy = caller,
                        createdAt = "2026-10-29T10:00:00Z",
                        endReason = "MISSED",
                        participants =
                            listOf(
                                CallParticipantSnapshot(caller, "Wanjiru", "LEFT", true, false, emptyList()),
                                CallParticipantSnapshot(callee, "Otieno", "MISSED", true, false, emptyList()),
                            ),
                    ),
                    CallSnapshot.serializer(),
                ),
            )
            assertTrue(missedVoip.rang.isEmpty())
            assertEquals(
                "call.missed",
                missedPush.sent
                    .single()
                    .second.data.kind,
            )
        }

    @Test
    fun `wallet frames push the end of a payment, money received and a setup request, never an amount`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)
            val user = UserId.new()
            val amount = WalletAmount("USDC", "20000000", "20")
            val paidBy = TransferId.new()

            fun transfer(state: String) =
                RealtimeEnvelope.of(
                    WalletFrames.MODULE,
                    WalletFrames.TRANSFER_UPDATED,
                    1,
                    TransferUpdatedFrame(TransferId.new(), state, "BASE", amount),
                    TransferUpdatedFrame.serializer(),
                )
            realtime.deliver(user, transfer("SUBMITTED"))
            realtime.deliver(user, transfer("CONFIRMED"))
            realtime.deliver(user, transfer("FAILED"))
            realtime.deliver(
                user,
                RealtimeEnvelope.of(
                    WalletFrames.MODULE,
                    WalletFrames.PAYMENT_RECEIVED,
                    2,
                    PaymentReceivedFrame(
                        "t-1",
                        "BASE",
                        amount,
                        UserId.new(),
                        "Amina",
                        transferId = paidBy,
                        chatId = "c-1",
                    ),
                    PaymentReceivedFrame.serializer(),
                ),
            )
            realtime.deliver(
                user,
                RealtimeEnvelope.of(
                    WalletFrames.MODULE,
                    WalletFrames.SETUP_REQUESTED,
                    3,
                    SetupRequestedFrame(UserId.new(), "Amina"),
                    SetupRequestedFrame.serializer(),
                ),
            )
            realtime.deliver(
                user,
                RealtimeEnvelope.of(
                    WalletFrames.MODULE,
                    WalletFrames.WALLET_READY,
                    4,
                    WalletReadyFrame("BASE"),
                    WalletReadyFrame.serializer(),
                ),
            )

            assertEquals(
                listOf(
                    "Payment sent",
                    "Payment failed",
                    "Amina sent you money",
                    "Amina wants to send you money. Set up your wallet",
                ),
                push.sent.map { it.second.body },
            )
            assertTrue(push.sent.none { "20" in it.second.body || "20" in it.second.title })
            // Ids only, for the phone to word the amount itself and open the chat at the card (2026-11-06).
            val received = push.sent[2].second.data
            assertEquals("payment.received", received.kind)
            assertEquals(paidBy.toString(), received.transferId)
            assertEquals("t-1", received.transactionId)
            assertEquals("c-1", received.chatId)
            assertEquals(listOf("transfer.updated", "transfer.updated"), push.sent.take(2).map { it.second.data.kind })
            assertTrue(push.sent.take(2).all { it.second.data.transferId != null })
            assertEquals(
                "wallet.setup",
                push.sent[3]
                    .second.data.kind,
            )
        }

    @Test
    fun `a sale's frames push the payout, the refund on its way and back, and a timeout, never an amount`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)
            val user = UserId.new()
            val orderId = RampOrderId.new()
            val pay = RampAmount("USDC", "7800000", "7.8")
            val receive = RampAmount("KES", "100000", "1000")

            fun sale(state: String) =
                RealtimeEnvelope.of(
                    RampFrames.MODULE,
                    RampFrames.ORDER_UPDATED,
                    1,
                    OrderUpdatedFrame(orderId, "OFF_RAMP", state, "BASE", pay, receive),
                    OrderUpdatedFrame.serializer(),
                )
            listOf(
                "AWAITING_TRANSFER",
                "FUNDED",
                "PAYING_OUT",
                "COMPLETED",
                "REVIEW",
                "REFUNDING",
                "REFUNDED",
                "EXPIRED",
            ).forEach { realtime.deliver(user, sale(it)) }

            assertEquals(
                listOf(
                    "Your M-Pesa payment has been sent",
                    "We couldn't pay you out. Your USDC is on its way back.",
                    "Your USDC is back in your wallet",
                    "Your sale timed out before your USDC arrived",
                ),
                push.sent.map { it.second.body },
            )
            assertTrue(push.sent.none { "1000" in it.second.body || "7.8" in it.second.body })
            assertTrue(push.sent.all { it.second.data.kind == "ramp.order" && it.second.data.orderId == "$orderId" })
        }

    @Test
    fun `a purchase through a payment partner asks whether they paid, and never says nothing was taken`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)
            val user = UserId.new()

            fun purchase(state: String, reminder: String? = null) =
                RealtimeEnvelope.of(
                    RampFrames.MODULE,
                    RampFrames.ORDER_UPDATED,
                    1,
                    OrderUpdatedFrame(
                        orderId = RampOrderId.new(),
                        direction = "ON_RAMP",
                        state = state,
                        blockchain = "BASE",
                        pay = RampAmount("KES", "130000", "1300"),
                        receive = RampAmount("USDC", "9800000", "9.8"),
                        route = OrderUpdatedFrame.PARTNER,
                        reminder = reminder,
                    ),
                    OrderUpdatedFrame.serializer(),
                )
            listOf("AWAITING_PAYMENT", "CHECKING", "PAID", "DELAYED", "REVIEW", "CANCELLED", "COMPLETED")
                .forEach { realtime.deliver(user, purchase(it)) }
            assertTrue(push.sent.isEmpty(), "the payment that arrives is what is pushed")

            realtime.deliver(user, purchase("AWAITING_PAYMENT", OrderUpdatedFrame.DID_YOU_PAY))
            listOf("EXPIRED", "REFUNDING", "REFUNDED").forEach { realtime.deliver(user, purchase(it)) }
            assertEquals(
                listOf(
                    "Did you pay? Open Circaso to finish your top-up.",
                    "Your top-up wasn't completed. Open Circaso to see what happened.",
                    "Your USDC couldn't be sent. Your M-Pesa payment is on its way back.",
                    "Your M-Pesa payment has been sent back",
                ),
                push.sent.map { it.second.body },
            )
        }

    @Test
    fun `ramp frames push the end of a purchase and of an identity check, never an amount or a reason`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)
            val user = UserId.new()
            val orderId = RampOrderId.new()
            val pay = RampAmount("KES", "130000", "1300")
            val receive = RampAmount("USDC", "9800000", "9.8")

            fun order(state: String) =
                RealtimeEnvelope.of(
                    RampFrames.MODULE,
                    RampFrames.ORDER_UPDATED,
                    1,
                    OrderUpdatedFrame(orderId, "ON_RAMP", state, "BASE", pay, receive),
                    OrderUpdatedFrame.serializer(),
                )

            fun kyc(
                status: String,
                reason: String? = null,
                canStart: Boolean = false,
            ) = RealtimeEnvelope.of(
                RampFrames.MODULE,
                RampFrames.KYC_UPDATED,
                2,
                KycUpdatedFrame("TESTNET", status, required = true, canStart = canStart, reason = reason),
                KycUpdatedFrame.serializer(),
            )
            realtime.deliver(user, order("PAID"))
            realtime.deliver(user, order("COMPLETED"))
            realtime.deliver(user, order("FAILED"))
            // A check still running, in review or simply left unfinished pushes nothing.
            realtime.deliver(user, kyc("PENDING", canStart = true))
            realtime.deliver(user, kyc("IN_REVIEW"))
            realtime.deliver(user, kyc("EXPIRED", "session_expired", canStart = true))
            realtime.deliver(user, kyc("VERIFIED"))
            realtime.deliver(user, kyc("DECLINED", "face_match", canStart = true))
            realtime.deliver(user, kyc("DECLINED", "identity_in_use"))
            realtime.deliver(user, kyc("PENDING", "resubmission_requested", canStart = true))
            realtime.deliver(user, kyc("EXPIRED", "document_expired", canStart = true))

            assertEquals(
                listOf(
                    "Your USDC has arrived",
                    "Your top-up didn't go through",
                    "You're verified. You can add money now.",
                    "We couldn't verify your identity yet. Open Circaso to see what to do next.",
                    "We couldn't verify your identity yet. Open Circaso to see what to do next.",
                    "We need one more thing to finish verifying you. Open Circaso to continue.",
                    "Your ID has expired. Open Circaso to verify again.",
                ),
                push.sent.map { it.second.body },
            )
            assertTrue(push.sent.none { "1300" in it.second.body || "face" in it.second.body })
            assertEquals(listOf("ramp.order", "ramp.order"), push.sent.take(2).map { it.second.data.kind })
            assertEquals(
                orderId.toString(),
                push.sent
                    .first()
                    .second.data.orderId,
            )
            val verified = push.sent[2].second.data
            assertEquals("ramp.kyc" to "TESTNET", verified.kind to verified.network)
            assertTrue(push.sent.drop(2).all { it.second.data.kind == "ramp.kyc" })
        }

    @Test
    fun `group money pushes are data-only with ids, so the phone names the group and the amount`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)
            val member = UserId.new()
            val contributor = UserId.new()
            val chat = ChatId.new()
            val requestId =
                com.circaso.chama.api.RequestId
                    .new()
            val amount = WalletAmount("USDC", "20000000", "20")
            realtime.deliver(
                member,
                RealtimeEnvelope.of(
                    com.circaso.chama.api.ChamaFrames.MODULE,
                    com.circaso.chama.api.ChamaFrames.CONTRIBUTION_ADDED,
                    1,
                    com.circaso.chama.api.ContributionAddedFrame(
                        chat,
                        contributor,
                        "Wanjiru",
                        "Holiday Fund",
                        amount,
                        amount,
                        amount,
                    ),
                    com.circaso.chama.api.ContributionAddedFrame
                        .serializer(),
                ),
            )
            realtime.deliver(
                member,
                RealtimeEnvelope.of(
                    com.circaso.chama.api.ChamaFrames.MODULE,
                    com.circaso.chama.api.ChamaFrames.REQUEST_UPDATED,
                    2,
                    com.circaso.chama.api.RequestUpdatedFrame(
                        requestId,
                        chat,
                        "PENDING",
                        contributor,
                        "Otieno",
                        "Holiday Fund",
                        amount,
                        0,
                        1,
                        waitingOn = listOf(member),
                    ),
                    com.circaso.chama.api.RequestUpdatedFrame
                        .serializer(),
                ),
            )

            val (contribution, request) = push.sent.map { it.second }
            assertTrue(contribution.dataOnly && request.dataOnly)
            assertEquals("chama.contribution", contribution.data.kind)
            assertEquals(chat.toString(), contribution.data.chatId)
            assertEquals(contributor.toString(), contribution.data.userId)
            assertEquals("chama.request.pending", request.data.kind)
            assertEquals(requestId.toString(), request.data.requestId)
            assertTrue(push.sent.none { "20" in it.second.body || "20" in it.second.title })
        }

    @Test
    fun `a moment reaction pushes data-only with who, the moment and the emoji, never a view or a cleared one`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)
            val poster = UserId.new()
            val momentId = MomentId.new()
            val at = Instant.parse("2026-11-03T09:00:00Z")
            val amina = UserId.new()
            val baraka = UserId.new()
            val unnamed = UserId.new()

            fun viewed(
                seq: Long,
                viewer: UserId,
                reaction: String?,
                name: String?,
            ) = RealtimeEnvelope.of(
                StatusFrames.MODULE,
                StatusFrames.VIEWED,
                seq,
                MomentViewedFrame(momentId, viewer, at, reaction != null, viewerName = name, reaction = reaction),
                MomentViewedFrame.serializer(),
            )
            realtime.deliver(poster, viewed(1, amina, null, null)) // a plain view
            realtime.deliver(poster, viewed(2, amina, "😂", "Amina"))
            realtime.deliver(poster, viewed(3, amina, null, null)) // cleared
            realtime.deliver(poster, viewed(4, unnamed, "🔥", null)) // no name: the phone names them from their id
            realtime.deliver(poster, viewed(5, baraka, "\u2764\uFE0F", "Baraka"))

            assertEquals(
                listOf(
                    "Amina reacted 😂 to your moment",
                    "Someone reacted 🔥 to your moment",
                    "Baraka reacted \u2764\uFE0F to your moment",
                ),
                push.sent.map { it.second.body },
            )
            assertEquals(listOf(amina, unnamed, baraka).map { it.toString() }, push.sent.map { it.second.data.userId })
            assertEquals(listOf("😂", "🔥", "\u2764\uFE0F"), push.sent.map { it.second.data.reaction })
            assertTrue(
                push.sent.all {
                    it.second.title == "Circaso" &&
                        it.second.data.kind == "moment.loved" &&
                        it.second.data.momentId == momentId.toString() &&
                        it.second.dataOnly
                },
            )
        }

    @Test
    fun `a key request wakes the offline poster silently with the requester's id, and lives an hour`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)
            val poster = UserId.new()
            val requester = UserId.new()

            realtime.deliver(
                poster,
                RealtimeEnvelope.of(
                    StatusFrames.MODULE,
                    StatusFrames.KEY_REQUESTED,
                    1,
                    MomentKeyRequestedFrame(requester),
                    MomentKeyRequestedFrame.serializer(),
                ),
            )

            val sent = push.sent.single().second
            assertTrue(sent.silent, "nothing is shown: the phone only seals copies")
            assertEquals("moment.keys_requested", sent.data.kind)
            assertEquals(requester.toString(), sent.data.userId)
            assertEquals(3_600L, sent.ttlSeconds)
        }

    @Test
    fun `a group key request wakes offline members silently with the chat and the asker, online ones get the frame`() =
        runBlocking {
            val redis = MemoryRedis()
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(redis), push, registrations, NoVoip)
            val asker = UserId.new()
            val members = List(2) { UserId.new() }

            realtime.deliverMany(
                members,
                typed(
                    MessageNewFrame.TYPE,
                    MessageNewFrame.serializer(),
                    MessageNewFrame(
                        messageId,
                        chat,
                        asker,
                        MessageKind.SENDER_KEY,
                        sentAt = Instant.now(),
                        keyRequest = true,
                    ),
                ),
            )

            assertEquals(members.map { "token-$it" }.toSet(), push.sent.map { it.first.token }.toSet())
            push.sent.map { it.second }.forEach { sent ->
                assertTrue(sent.silent, "nothing is shown: the phone only answers with the key")
                assertEquals("chat.meta_key_requested", sent.data.kind)
                assertEquals(chat.toString(), sent.data.chatId)
                assertEquals(asker.toString(), sent.data.userId)
                assertEquals(3_600L, sent.ttlSeconds)
            }
        }

    @Test
    fun `a sender key copy that is not a key request still wakes nobody`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)

            realtime.deliverMany(
                List(2) { UserId.new() },
                typed(
                    MessageNewFrame.TYPE,
                    MessageNewFrame.serializer(),
                    MessageNewFrame(messageId, chat, UserId.new(), MessageKind.SENDER_KEY, sentAt = Instant.now()),
                ),
            )

            assertTrue(push.sent.isEmpty())
        }

    @Test
    fun `space pushes - post text only for public spaces, and money into a space wallet names the space`() =
        runBlocking {
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(), push, registrations, NoVoip)
            val member = UserId.new()
            val spaceId =
                com.circaso.spaces.api.SpaceId
                    .new()

            fun posted(visibility: String) =
                RealtimeEnvelope.of(
                    com.circaso.spaces.api.SpacesFrames.MODULE,
                    com.circaso.spaces.api.SpacesFrames.POST_NEW,
                    1,
                    com.circaso.spaces.api.PostNewFrame(
                        spaceId,
                        "Book Club",
                        com.circaso.spaces.api.FramePost(
                            postId =
                                com.circaso.spaces.api.PostId
                                    .new(),
                            spaceId = spaceId,
                            author =
                                com.circaso.spaces.api
                                    .FramePerson(UserId.new(), "Njeri"),
                            text = "Chapter 7 tonight",
                            createdAt = "2026-11-05T09:00:00Z",
                        ),
                        notify = true,
                        visibility = visibility,
                    ),
                    com.circaso.spaces.api.PostNewFrame
                        .serializer(),
                )
            realtime.deliver(member, posted("PUBLIC"))
            realtime.deliver(member, posted("MEMBERS_ONLY"))
            realtime.deliver(member, posted("INVITE_ONLY"))
            val amount = WalletAmount("USDC", "20000000", "20")
            realtime.deliver(
                member,
                RealtimeEnvelope.of(
                    WalletFrames.MODULE,
                    WalletFrames.PAYMENT_RECEIVED,
                    2,
                    PaymentReceivedFrame(
                        "t-1",
                        "BASE",
                        amount,
                        UserId.new(),
                        "Amina",
                        com.circaso.wallet.api.WalletId
                            .new(),
                        "SPACE",
                        "Sneaker Drop",
                    ),
                    PaymentReceivedFrame.serializer(),
                ),
            )

            assertEquals(
                listOf(
                    "Njeri: Chapter 7 tonight",
                    "New post in Book Club",
                    "New post in Book Club",
                    "Amina paid Sneaker Drop",
                ),
                push.sent.map { it.second.body },
            )
        }

    /** Two nodes sharing [redis], both listening, served at `/one/ws` and `/two/ws`. */
    private fun ApplicationTestBuilder.twoNodes(redis: MemoryRedis): Pair<SocketHub, SocketHub> {
        val nodeOne = hub(redis, nodeId = "node-1")
        val nodeTwo = hub(redis, nodeId = "node-2")
        nodeOne.start()
        nodeTwo.start()
        application {
            install(WebSockets)
            routing {
                route("/one") { nodeOne.routes(this) }
                route("/two") { nodeTwo.routes(this) }
            }
        }
        return nodeOne to nodeTwo
    }

    @Test
    fun `a stopped ring sends an iPhone an ended VoIP push, socket or not, and nothing to Android`() =
        runBlocking {
            val callId = CallId.new()
            val stopped =
                RealtimeEnvelope.of(
                    CallFrames.MODULE,
                    CallFrames.RING_STOPPED,
                    3,
                    com.circaso.calls.api
                        .CallRingStoppedFrame(callId, chat, "CANCELLED"),
                    com.circaso.calls.api.CallRingStoppedFrame
                        .serializer(),
                )
            val callee = UserId.new()

            val push = RecordingPush()
            val voip = RecordingVoip()
            GatewayRealtime(hub(), push, IphoneRegistrations(), voip).deliver(callee, stopped)
            val (token, ended) = voip.ended.single()
            assertEquals("ab12cd34ef56ab12cd34", token)
            assertEquals(VoipRingEnded(callId.toString(), chat.toString(), "CANCELLED"), ended)
            assertTrue(push.sent.isEmpty(), "no FCM for it: call.ended brings that")

            val many = RecordingVoip()
            GatewayRealtime(hub(), RecordingPush(), IphoneRegistrations(), many).deliverMany(listOf(callee), stopped)
            assertEquals(1, many.ended.size)

            val android = RecordingVoip()
            val androidPush = RecordingPush()
            GatewayRealtime(hub(), androidPush, registrations, android).deliver(callee, stopped)
            assertTrue(android.ended.isEmpty())
            assertTrue(androidPush.sent.isEmpty())

            val gone = IphoneRegistrations()
            GatewayRealtime(
                hub(),
                RecordingPush(),
                gone,
                RecordingVoip(VoipPushResult.TOKEN_INVALID),
            ).deliver(callee, stopped)
            assertEquals(listOf("ab12cd34ef56ab12cd34"), gone.forgotten.toList(), "a token APNs refuses is forgotten")
        }

    @Test
    fun `a member whose socket is open but whose app is in the background gets the push too, in the same one read`() =
        runBlocking {
            val redis = MemoryRedis()
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(redis), push, registrations, NoVoip)
            val (looking, away, offline) = List(3) { UserId.new() }
            redis.values["conn:$looking"] = "node-2"
            redis.values["conn:$away"] = "node-2;bg"

            realtime.deliverMany(listOf(looking, away, offline), newMessage(pushable = true))

            assertEquals(setOf("token-$away", "token-$offline"), push.sent.map { it.first.token }.toSet())
            assertEquals(1, redis.pipelinedReads.get(), "sockets and app states in one pipelined lookup")
            assertEquals(0, redis.singleReads.get())
            val frame = CircasoJson.decodeFromString(NodeMessage.serializer(), redis.published.single().second)
            assertEquals(
                listOf(looking, away, offline),
                (frame as NodeMessage.Frames).userIds,
                "the frame still goes to every socket",
            )
            push.sent.forEach { (_, message) ->
                assertEquals(messageId.toString(), message.data.messageId, "the phone de-duplicates by message id")
            }
        }

    @Test
    fun `one person in the background gets the frame and the push, in front only the frame`() =
        runBlocking {
            val redis = MemoryRedis()
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(redis), push, registrations, NoVoip)
            redis.values["conn:$user"] = "node-2"

            realtime.deliver(user, newMessage(pushable = true))
            assertTrue(push.sent.isEmpty(), "in front: the socket shows it")

            redis.values["conn:$user"] = "node-2;bg"
            realtime.deliver(user, newMessage(pushable = true))

            assertEquals(1, push.sent.size)
            assertEquals(2, redis.published.count { it.first == "node:node-2" }, "both frames went to the socket")
        }

    @Test
    fun `in the background a silent key request, a sign-out and a ring are not pushed again`() =
        runBlocking {
            val redis = MemoryRedis()
            val push = RecordingPush()
            val realtime = GatewayRealtime(hub(redis), push, registrations, NoVoip)
            redis.values["conn:$user"] = "node-2;bg"

            realtime.deliver(
                user,
                typed(
                    MessageNewFrame.TYPE,
                    MessageNewFrame.serializer(),
                    MessageNewFrame(
                        messageId,
                        chat,
                        otherUser,
                        MessageKind.SENDER_KEY,
                        sentAt = Instant.now(),
                        keyRequest = true,
                    ),
                ),
            )
            realtime.deliver(user, frame(3, "system", "session.revoked"))
            assertTrue(push.sent.isEmpty(), "the open socket carries both")

            realtime.deliver(user, ringing(CallId.new(), UserId.new()))
            assertEquals(listOf("call.ringing"), push.sent.map { it.second.data.kind }, "a ring is pushed once")
        }

    @Test
    fun `the phone's app state marks its socket in rt conn, never reaches a module, and goes with the socket`() =
        testApplication {
            val redis = MemoryRedis()
            val messaging = RecordingInbound()
            serve(hub(redis, inbound = listOf(RealtimeInboundModule("messaging", messaging))))
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/v1/ws") {
                authenticate()
                assertEquals("node-1", redis.values["conn:$user"])

                send(Frame.Text("""{"module":"system","type":"app.state","data":{"state":"background"}}"""))
                redis.awaitReady("node:node-1", 0, "conn:$user", "node-1;bg")

                send(Frame.Text("""{"module":"system","type":"app.state","data":{"state":"sideways"}}"""))
                send(Frame.Text("""{"module":"system","type":"app.state","data":{"state":"foreground"}}"""))
                redis.awaitReady("node:node-1", 0, "conn:$user", "node-1")

                send(Frame.Text("""{"module":"system","type":"app.state","data":{"state":"background"}}"""))
                redis.awaitReady("node:node-1", 0, "conn:$user", "node-1;bg")
                assertNull(withTimeoutOrNull(200) { messaging.received.receive() }, "the gateway keeps it")

                // A frame to a backgrounded socket on this node still reaches it.
                val hub = hub(redis)
                assertEquals(com.circaso.gateway.realtime.SocketPresence.BACKGROUND, hub.deliverTo(user, frame(9)))
                close(CloseReason(CloseReason.Codes.NORMAL, "bye"))
            }
            withTimeout(3000) { while (redis.values.containsKey("conn:$user")) delay(20) }
        }

    @Test
    fun `a push to a backgrounded phone writes push sent with the message id, the reason and how long it took`() {
        val captured = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger("com.circaso.gateway.realtime.GatewayRealtime") as LogbackLogger
        logger.addAppender(captured)
        try {
            runBlocking {
                val redis = MemoryRedis()
                val realtime = GatewayRealtime(hub(redis), RecordingPush(), registrations, NoVoip)
                redis.values["conn:$user"] = "node-2;bg"
                realtime.deliver(user, newMessage(pushable = true))
            }
        } finally {
            logger.detachAppender(captured)
        }
        val line =
            captured.list
                .single { it.message == "push.sent" }
                .argumentArray
                .joinToString(" ") { it.toString() }
        listOf(
            "messageId=$messageId",
            "reason=background",
            "afterFrameMs=",
            "afterSentMs=",
            "sendMs=",
            "platform=android",
        ).forEach { assertTrue(it in line, "$it in: $line") }
    }
}
