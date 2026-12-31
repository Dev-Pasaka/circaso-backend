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
import com.circaso.integrations.api.PartnerOrder
import com.circaso.integrations.api.PartnerReply
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PaymentPartners
import com.circaso.integrations.impl.integrationsModule
import com.circaso.shared.Network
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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
        data class Answer(val status: Int, val body: String = "{}") : Act

        /** Closes the connection without a byte of an answer. */
        data object Drop : Act

        /** Never answers. */
        data object Hang : Act

        /** Sends the head and half the body, then nothing. */
        data object Stall : Act
    }

    private val received = CopyOnWriteArrayList<String>()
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
                input.readNBytes(headerOf(head, "content-length")?.toInt() ?: 0)
                received += head
                when (val next = act(head)) {
                    Act.Drop -> return
                    Act.Hang -> input.read()
                    Act.Stall -> write(it, 200, "{\"a\":", length = 100).also { input.read() }
                    is Act.Answer -> write(it, next.status, next.body)
                }
            }
        }

    private fun write(
        socket: Socket,
        status: Int,
        body: String,
        length: Int = body.length,
    ) = with(socket.getOutputStream()) {
        write("HTTP/1.1 $status X\r\nRetry-After: 0\r\nContent-Length: $length\r\n\r\n$body".toByteArray())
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
            val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            root.addAppender(appender)
            val result =
                try {
                    fonbnk.orderByReference(Network.MAINNET, "someone+made.up@example.com")
                } finally {
                    root.detachAppender(appender)
                }
            // Read under the appender's lock: other threads may still be logging to it.
            val logs =
                synchronized(appender) { appender.list.toList() }.joinToString("\n") {
                    it.formattedMessage + it.argumentArray.orEmpty().joinToString() +
                        it.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty()
                }

            assertTrue("example.com" in received.single(), "the email really was in the URL")
            assertNull(assertIs<Resource.Error>(result).cause)
            assertFalse("example.com" in result.toString())
            assertTrue("fonbnk call failed" in logs, logs)
            assertFalse("example.com" in logs, logs)
            assertFalse("orderParams" in logs, logs)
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
        /** Long enough for a repeat by the client underneath to show up. */
        const val SETTLE_MILLIS = 300L
    }
}
