package com.circaso.app

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.circaso.infrastructure.api.Config
import com.circaso.infrastructure.api.Environment
import com.circaso.infrastructure.api.HttpClients
import com.circaso.infrastructure.api.Secrets
import com.circaso.infrastructure.api.VendorHttpConfig
import com.circaso.infrastructure.impl.http.VendorHttpClients
import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.NewPartnerOrder
import com.circaso.integrations.api.NewTopUpOrder
import com.circaso.integrations.api.PartnerCustomer
import com.circaso.integrations.api.PartnerNeed
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerQuote
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.api.PayoutAmount
import com.circaso.integrations.api.PayoutAsk
import com.circaso.integrations.api.PayoutDestination
import com.circaso.integrations.api.PayoutKind
import com.circaso.integrations.api.PayoutRoute
import com.circaso.integrations.api.TopUpAmount
import com.circaso.integrations.api.TopUpAsk
import com.circaso.integrations.api.TopUpNeed
import com.circaso.integrations.api.TopUpOrder
import com.circaso.integrations.api.TopUpQuote
import com.circaso.integrations.impl.integrationsModule
import com.circaso.shared.Asset
import com.circaso.shared.FiatAmount
import com.circaso.shared.Money
import com.circaso.shared.Network
import com.circaso.shared.PhoneNumber
import com.circaso.shared.Resource
import io.ktor.client.HttpClient
import kotlinx.coroutines.runBlocking
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * **No POST to Fonbnk is ever sent twice**, by our code or by the HTTP client under it. A create sent twice is two
 * orders. The real [VendorHttpClients] and the JDK's client against a local socket, because the promise is about what
 * goes over the wire; it lives here because only `app` sees both infrastructure and the integrations.
 */
class FonbnkSendsOnceTest {
    /** What the server does with a request once it has read all of it. */
    private sealed interface Act {
        data class Answer(val status: Int, val body: String = "{}", val location: String? = null) : Act

        /** Closes the connection without a byte of an answer. */
        data object Drop : Act

        /** Never answers. */
        data object Hang : Act

        /** Sends the head and half the body, then nothing. */
        data object Stall : Act
    }

    private val received = CopyOnWriteArrayList<String>()
    private val bodies = CopyOnWriteArrayList<String>()
    private val connections = AtomicInteger()
    private val open = CopyOnWriteArrayList<Socket>()
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

    @Volatile private var act: (String) -> Act = { Act.Answer(200) }

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                connections.incrementAndGet()
                open += socket
                thread(isDaemon = true) { runCatching { serve(socket) } }
            }
        }
    }

    private fun serve(socket: Socket): Unit =
        socket.use {
            val input = BufferedInputStream(it.getInputStream())
            while (true) {
                val head = readHead(input) ?: return
                bodies += input.readNBytes(headerOf(head, "content-length")?.toInt() ?: 0).decodeToString()
                received += head
                when (val next = act(head)) {
                    Act.Drop -> return
                    Act.Hang -> input.read()
                    Act.Stall -> write(it, 200, "{\"a\":", length = 100).also { input.read() }
                    is Act.Answer -> write(it, next.status, next.body, location = next.location)
                }
            }
        }

    private fun write(
        socket: Socket,
        status: Int,
        body: String,
        length: Int = body.length,
        location: String? = null,
    ) = with(socket.getOutputStream()) {
        val extra = location?.let { "Location: $it\r\n" }.orEmpty()
        write("HTTP/1.1 $status X\r\n${extra}Retry-After: 0\r\nContent-Length: $length\r\n\r\n$body".toByteArray())
        flush()
    }

    private fun readHead(input: InputStream): String? {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0) return null
            head.append(byte.toChar())
        }
        return head.toString()
    }

    private fun headerOf(head: String, name: String): String? =
        head
            .lineSequence()
            .firstOrNull { it.startsWith("$name:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()

    private val posts get() = received.count { it.startsWith("POST ") }

    @AfterTest
    fun stop() {
        server.close()
        open.forEach { runCatching { it.close() } }
    }

    /** The app's own wiring of Fonbnk, its clients pointed at [server] and, for a timeout, made impatient. */
    private fun withFonbnk(timeout: Duration? = null, test: suspend (PaymentPartner) -> Unit) =
        VendorHttpClients(retryBaseMillis = 1).use { real ->
            val local =
                object : HttpClients {
                    override fun named(name: String, configure: VendorHttpConfig.() -> Unit): HttpClient =
                        real.named(name) {
                            configure()
                            baseUrl = "http://127.0.0.1:${server.localPort}"
                            timeout?.let { requestTimeout = it }
                        }
                }
            val app =
                koinApplication {
                    modules(integrationsModule(NoSettings, MadeUpKeys), module { single<HttpClients> { local } })
                }
            try {
                runBlocking { test(app.koin.get<PaymentPartners>().named("fonbnk")!!) }
            } finally {
                app.close()
            }
        }

    private suspend fun PaymentPartner.create(): PartnerReply<PartnerOrder> {
        val route =
            PayoutRoute(
                "BASE",
                Asset.USDC,
                "0xc0",
                PayoutKind.MOBILE_MONEY,
                "KE",
                "KES",
                MobileOperator.SAFARICOM,
                "ke_safaricom",
            )
        val receive = FiatAmount.ofWholeUnits(500, "KES")
        return createOrder(
            Network.MAINNET,
            NewPartnerOrder(
                reference = "our-order-1",
                quote =
                    PartnerQuote(
                        partnerQuoteId = "quote-1",
                        expiresAt = Instant.EPOCH,
                        pay = Money(4_012_345, Asset.USDC),
                        receive = receive,
                        fees = emptyList(),
                        needs = setOf(PartnerNeed.PAYEE_PHONE, PartnerNeed.REFUND_ADDRESS),
                    ),
                ask = PayoutAsk(route, PayoutAmount.Receive(receive)),
                destination = PayoutDestination.MobileMoney(PhoneNumber.parse("+254700000001")!!),
                customer = PartnerCustomer(EMAIL, "KE", IP, WALLET),
            ),
        )
    }

    /** Everything logged anywhere while [work] runs, fields and stack traces included. */
    private suspend fun logsOf(work: suspend () -> Unit): String {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            work()
        } finally {
            root.detachAppender(appender)
        }
        // Read under the appender's lock: other threads may still be logging to it.
        return synchronized(appender) { appender.list.toList() }.joinToString("\n") {
            it.formattedMessage + it.argumentArray.orEmpty().joinToString() +
                it.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty()
        }
    }

    private suspend fun PaymentPartner.confirm(): PartnerReply<PartnerOrder> =
        confirmDeposit(Network.MAINNET, "order-1", "0xabc")

    @Test
    fun `a reused connection dropped after the POST shows one POST, and the outcome is unknown`() =
        withFonbnk { fonbnk ->
            act = { Act.Answer(400) }
            assertIs<PartnerReply.Refused>(fonbnk.confirm())
            assertEquals(1, connections.get())

            act = { Act.Drop }
            assertEquals(PartnerReply.Unknown, fonbnk.confirm())
            Thread.sleep(SETTLE_MILLIS)

            assertEquals(1, connections.get(), "the second POST went out on the first one's connection")
            assertEquals(2, posts, "one POST for each call, and none of them again")
        }

    @Test
    fun `a new connection dropped after the POST shows one POST too`() =
        withFonbnk { fonbnk ->
            act = { Act.Drop }
            assertEquals(PartnerReply.Unknown, fonbnk.cancel(Network.MAINNET, "order-1"))
            Thread.sleep(SETTLE_MILLIS)
            assertEquals(1, posts)
        }

    @Test
    fun `a 429, a 503 and any other failure are asked once and are unknown`() =
        withFonbnk { fonbnk ->
            for ((index, status) in listOf(429, 503, 408, 500).withIndex()) {
                act = { Act.Answer(status) }
                assertEquals(PartnerReply.Unknown, fonbnk.confirm(), "$status")
                assertEquals(index + 1, posts, "$status")
            }
        }

    @Test
    fun `no answer in time, and an answer that stops half way, are asked once and are unknown`() =
        withFonbnk(timeout = Duration.ofMillis(700)) { fonbnk ->
            for ((index, next) in listOf(Act.Hang, Act.Stall).withIndex()) {
                act = { next }
                assertEquals(PartnerReply.Unknown, fonbnk.confirm(), "$next")
                Thread.sleep(SETTLE_MILLIS)
                assertEquals(index + 1, posts, "$next")
            }
        }

    @Test
    fun `nobody there is not sent, and so is an open circuit, which reads never open`() =
        withFonbnk { fonbnk ->
            act = { Act.Answer(500) }
            repeat(6) { fonbnk.payoutRoutes(Network.MAINNET) }
            assertEquals(5, received.size, "the reads' circuit is open")
            assertEquals(PartnerReply.Unknown, fonbnk.confirm(), "a confirm still goes out")
            assertEquals(1, posts)

            repeat(4) { fonbnk.confirm() }
            assertEquals(PartnerReply.NotSent, fonbnk.confirm(), "its own circuit is open")
            assertEquals(5, posts)
        }

    @Test
    fun `a refused connection is not sent`() =
        withFonbnk { fonbnk ->
            server.close()
            assertEquals(PartnerReply.NotSent, fonbnk.confirm())
        }

    @Test
    fun `a read that times out with an email in its URL leaves the email out of the result and the logs`() =
        withFonbnk(timeout = Duration.ofMillis(300)) { fonbnk ->
            act = { Act.Hang }
            var result: Resource<PartnerOrder?>? = null
            val logs = logsOf { result = fonbnk.orderByReference(Network.MAINNET, EMAIL) }

            assertTrue("example.com" in received.single(), "the email really was in the URL")
            assertNull(assertIs<Resource.Error>(result).cause)
            assertFalse("example.com" in result.toString())
            assertTrue("fonbnk call failed" in logs, logs)
            assertFalse("example.com" in logs, logs)
            assertFalse("orderParams" in logs, logs)
        }

    @Test
    fun `a create that times out is sent once, and leaves nothing about the person in the logs`() =
        withFonbnk(timeout = Duration.ofMillis(700)) { fonbnk ->
            act = { Act.Hang }
            val logs = logsOf { assertEquals(PartnerReply.Unknown, fonbnk.create()) }
            Thread.sleep(SETTLE_MILLIS)

            assertEquals(1, posts)
            val personal = listOf(EMAIL, IP, WALLET, "254700000001")
            for (value in personal) assertTrue(value in bodies.single(), "it really was sent: $value")
            assertTrue("operation=create_order" in logs, logs)
            for (value in personal) assertFalse(value in logs, "'$value' was logged:\n$logs")
        }

    @Test
    fun `a create dropped on a reused connection shows one POST`() =
        withFonbnk { fonbnk ->
            act = { Act.Answer(400) }
            assertIs<PartnerReply.Refused>(fonbnk.create())
            act = { Act.Drop }
            assertEquals(PartnerReply.Unknown, fonbnk.create())
            Thread.sleep(SETTLE_MILLIS)
            assertEquals(1, connections.get(), "on the first one's connection")
            assertEquals(2, posts, "one POST for each call")
        }

    @Test
    fun `a top-up's create, prompt, confirm and cancel are each asked once, whatever happens to them`() =
        withFonbnk(timeout = Duration.ofMillis(700)) { fonbnk ->
            val topUps = fonbnk.topUps!!
            val net = Network.MAINNET
            val calls: List<suspend () -> PartnerReply<TopUpOrder>> =
                listOf(
                    { topUps.create(net, topUp()) },
                    { topUps.prompt(net, "order-1") },
                    { topUps.confirm(net, "order-1") },
                    { topUps.cancel(net, "order-1") },
                )
            for (call in calls) {
                // Each on its own, or one call's failures would open the circuit for the next.
                for (next in listOf(Act.Drop, Act.Hang, Act.Answer(503))) {
                    act = { Act.Answer(400) }
                    assertIs<PartnerReply.Refused>(call())
                    act = { next }
                    val before = posts
                    assertEquals(PartnerReply.Unknown, call(), "$next")
                    Thread.sleep(SETTLE_MILLIS)
                    assertEquals(before + 1, posts, "$next")
                }
            }
        }

    private fun topUp(): NewTopUpOrder {
        val pay = FiatAmount.ofWholeUnits(650, "KES")
        val kind = PayoutKind.MOBILE_MONEY
        val safaricom = MobileOperator.SAFARICOM
        val route = PayoutRoute("BASE", Asset.USDC, "0xc0", kind, "KE", "KES", safaricom, "ke_safaricom")
        return NewTopUpOrder(
            reference = "our-top-up-1",
            quote =
                TopUpQuote(
                    partnerQuoteId = "quote-1",
                    expiresAt = Instant.EPOCH,
                    pay = pay,
                    receive = Money(4_850_000, Asset.USDC),
                    fees = emptyList(),
                    coinFees = emptyList(),
                    needs = TopUpNeed.entries.toSet(),
                    depositUsd = null,
                    payoutUsd = null,
                ),
            ask = TopUpAsk(route, TopUpAmount.Pay(pay)),
            payer = PhoneNumber.parse("+254700000001")!!,
            customer = PartnerCustomer(EMAIL, "KE", IP, WALLET),
        )
    }

    @Test
    fun `the signature is over the request line as it went over the wire`() =
        withFonbnk { fonbnk ->
            fonbnk.orderByReference(Network.MAINNET, "a+b c&d=e/\u00e9@x")
            fonbnk.create()
            fonbnk.confirm()

            assertEquals(3, received.size)
            assertTrue("a%2Bb" in received.first().lines().first())
            val key = SecretKeySpec("secret-test".toByteArray(), "HmacSHA256")
            for (head in received) {
                val target = head.lines().first().split(' ')[1]
                val signed = "${headerOf(head, "x-timestamp")}:$target".toByteArray()
                val expected = Mac.getInstance("HmacSHA256").apply { init(key) }.doFinal(signed)
                assertEquals(Base64.getEncoder().encodeToString(expected), headerOf(head, "x-signature"), target)
            }
        }

    @Test
    fun `a redirect is an answer and is never followed, with a Location or without`() =
        withFonbnk { fonbnk ->
            val elsewhere = "http://localhost:${server.localPort}/elsewhere"
            for (location in listOf(null, elsewhere)) {
                act = { Act.Answer(302, location = location) }
                received.clear()
                val logs =
                    logsOf {
                        val read = fonbnk.orderByReference(Network.MAINNET, EMAIL)
                        assertIs<IntegrationError.Unavailable>(assertIs<Resource.Error>(read).error)
                    }
                assertEquals(1, received.size, "asked once, location=$location")
                assertFalse("example.com" in logs, logs)
                assertFalse("orderParams" in logs, logs)

                assertEquals(PartnerReply.Unknown, fonbnk.confirm())
                assertEquals(1, posts)
            }
        }

    private object NoSettings : Config {
        override val environment = Environment.PRODUCTION

        override fun string(key: String): String? = null

        override fun section(prefix: String): Config = this
    }

    private object MadeUpKeys : Secrets {
        private val keys = mapOf("fonbnk.client-id" to "client-made-up", "fonbnk.api-secret" to "c2VjcmV0LXRlc3Q")

        override fun get(name: String): String? = keys[name]
    }

    private companion object {
        const val EMAIL = "someone+made.up@example.com"
        const val IP = "203.0.113.7"
        const val WALLET = "0x00000000000000000000000000000000000000aa"

        /** Long enough for a repeat by the client underneath to show up. */
        const val SETTLE_MILLIS = 300L
    }
}
