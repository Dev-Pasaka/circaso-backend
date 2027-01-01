package com.circaso.infrastructure.impl.http

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.circaso.infrastructure.api.CircuitOpenException
import com.circaso.infrastructure.api.IDEMPOTENCY_KEY_HEADER
import com.circaso.infrastructure.api.operation
import com.circaso.observability.api.Metrics
import com.circaso.observability.api.Telemetry
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VendorHttpClientsTest {
    private class Recording : Telemetry {
        val records = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()

        override fun count(
            metric: String,
            labels: Map<String, String>,
            by: Long,
        ) = Unit

        override fun record(
            metric: String,
            value: Double,
            labels: Map<String, String>,
        ) {
            records += metric to labels
        }

        override fun gauge(
            metric: String,
            labels: Map<String, String>,
            supplier: () -> Double,
        ) = Unit

        override suspend fun <T> span(
            name: String,
            attributes: Map<String, String>,
            block: suspend () -> T,
        ): T = block()

        override fun traceparent(): String? = null
    }

    private val calls = CopyOnWriteArrayList<HttpRequestData>()
    private val telemetry = Recording()
    private val logs = ListAppender<ILoggingEvent>()
    private val vendorLog = LoggerFactory.getLogger("com.circaso.infrastructure.impl.http.Vendor") as Logger

    @BeforeTest
    fun listen() {
        logs.start()
        vendorLog.addAppender(logs)
        vendorLog.level = ch.qos.logback.classic.Level.DEBUG
    }

    @AfterTest
    fun stop() {
        vendorLog.detachAppender(logs)
    }

    /** A client whose engine answers from [script] in turn; the last step repeats. */
    private fun clients(vararg script: MockRequestHandleScope.(HttpRequestData) -> Any): VendorHttpClients {
        val engine =
            MockEngine { request ->
                calls += request
                val step = script[(calls.size - 1).coerceAtMost(script.size - 1)]
                @Suppress("UNCHECKED_CAST")
                step(request) as HttpResponseData
            }
        return VendorHttpClients(telemetry, { engine }, retryBaseMillis = 1)
    }

    private fun MockRequestHandleScope.ok() = respond("ok", HttpStatusCode.OK)

    private fun MockRequestHandleScope.status(code: HttpStatusCode, vararg headers: Pair<String, String>) =
        respond("", code, headersOf(*headers.map { it.first to listOf(it.second) }.toTypedArray()))

    private fun timeout(): MockRequestHandleScope.(HttpRequestData) -> Any =
        {
            throw HttpRequestTimeoutException("http://vendor/x", 1000)
        }

    private suspend fun HttpResponse.text() = bodyAsText()

    // ---- the retry table ---------------------------------------------------------------------------------

    @Test
    fun `a connection that failed before reaching the vendor is retried, even for a POST without a key`() =
        runBlocking<Unit> {
            val client =
                clients({
                    throw ConnectException("refused")
                }, { throw ConnectTimeoutException("slow") }, { ok() }).named("v")

            val response = client.post("http://vendor/sms") { setBody("hello") }

            assertEquals("ok", response.text())
            assertEquals(3, calls.size)
        }

    @Test
    fun `429 and 503 are retried, and 429 waits for Retry-After`() =
        runBlocking<Unit> {
            val client =
                clients({
                    status(HttpStatusCode.TooManyRequests, HttpHeaders.RetryAfter to "1")
                }, { status(HttpStatusCode.ServiceUnavailable) }, { ok() }).named("v")

            val started = System.currentTimeMillis()
            val response = client.get("http://vendor/x")
            val waited = System.currentTimeMillis() - started

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(3, calls.size)
            assertTrue(waited >= 900, "the first retry must wait out Retry-After: 1 (waited ${waited}ms)")
        }

    @Test
    fun `a client of one attempt sends a POST answered 503 or 429 once, so a payment prompt is never repeated`() =
        runBlocking<Unit> {
            val client =
                clients(
                    { status(HttpStatusCode.ServiceUnavailable) },
                    { status(HttpStatusCode.TooManyRequests) },
                    { ok() },
                ).named("v") { maxAttempts = 1 }

            val unavailable = client.post("http://vendor/pay") { setBody("{}") }
            val tooMany = client.post("http://vendor/pay") { setBody("{}") }

            assertEquals(HttpStatusCode.ServiceUnavailable, unavailable.status)
            assertEquals(HttpStatusCode.TooManyRequests, tooMany.status)
            assertEquals(2, calls.size)
        }

    @Test
    fun `other server errors and client errors are not retried`() =
        runBlocking<Unit> {
            for (code in listOf(
                HttpStatusCode.InternalServerError,
                HttpStatusCode.BadGateway,
                HttpStatusCode.BadRequest,
                HttpStatusCode.NotFound,
            )) {
                calls.clear()
                val response = clients({ status(code) }).named("v-${code.value}").get("http://vendor/x")

                assertEquals(code, response.status)
                assertEquals(1, calls.size, "$code must not be retried")
            }
        }

    @Test
    fun `GET, PUT and DELETE that time out are retried`() =
        runBlocking<Unit> {
            for ((index, send) in listOf<suspend (HttpClient) -> HttpResponse>(
                { it.get("http://vendor/x") },
                { it.put("http://vendor/x") },
                { it.delete("http://vendor/x") },
            ).withIndex()) {
                calls.clear()
                val client = clients(timeout(), { ok() }).named("v-$index")

                assertEquals(HttpStatusCode.OK, send(client).status)
                assertEquals(2, calls.size)
            }
        }

    @Test
    fun `a POST that times out is not retried when it has no idempotency key`() =
        runBlocking<Unit> {
            val client = clients(timeout(), { ok() }).named("v")

            assertFailsWith<HttpRequestTimeoutException> { client.post("http://vendor/send-sms") { setBody("code") } }

            assertEquals(1, calls.size, "a slow network must never send the same SMS twice")
        }

    @Test
    fun `a POST that times out is retried with the same key when it carries one`() =
        runBlocking<Unit> {
            val client = clients(timeout(), { ok() }).named("v")

            val response =
                client.post("http://vendor/transfer") {
                    header(IDEMPOTENCY_KEY_HEADER, "key-1")
                    setBody("pay")
                }

            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(listOf("key-1", "key-1"), calls.map { it.headers[IDEMPOTENCY_KEY_HEADER] })
        }

    @Test
    fun `attempts are capped at the configured number`() =
        runBlocking<Unit> {
            val client = clients({ status(HttpStatusCode.ServiceUnavailable) }).named("v")

            val response = client.get("http://vendor/x")

            assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
            assertEquals(3, calls.size, "three attempts in all, the first included")
        }

    @Test
    fun `backoff grows with each retry and stays inside its jitter band`() {
        for (retry in 1..4) {
            val step = minOf(5_000L, 200L * (1L shl (retry - 1)))
            repeat(50) { assertTrue(RetryPolicy.backoffMillis(retry, 200) in step / 2..step) }
        }
        assertTrue(RetryPolicy.backoffMillis(30, 200) <= 5_000, "capped")
    }

    // ---- the circuit breaker -----------------------------------------------------------------------------

    @Test
    fun `five failures in a row open the circuit and the next call fails without reaching the vendor`() =
        runBlocking<Unit> {
            val client = clients({ status(HttpStatusCode.InternalServerError) }).named("v") { maxAttempts = 1 }

            repeat(5) { client.get("http://vendor/x") }
            assertEquals(5, calls.size)

            assertFailsWith<CircuitOpenException> { client.get("http://vendor/x") }
            assertEquals(5, calls.size, "an open circuit must not call the vendor")
        }

    @Test
    fun `every retried attempt counts toward the failures in a row`() =
        runBlocking<Unit> {
            val client =
                clients(
                    { status(HttpStatusCode.ServiceUnavailable) },
                ).named("v") { circuitFailureThreshold = 3 }

            client.get("http://vendor/x") // 3 attempts, all failing

            assertFailsWith<CircuitOpenException> { client.get("http://vendor/x") }
            assertEquals(3, calls.size)
        }

    @Test
    fun `after the open time one probe goes through, and success closes the circuit`() =
        runBlocking<Unit> {
            val client =
                clients(
                    { status(HttpStatusCode.InternalServerError) },
                    { status(HttpStatusCode.InternalServerError) },
                    { ok() },
                ).named("v") {
                    maxAttempts = 1
                    circuitFailureThreshold = 2
                    circuitOpenFor = Duration.ofMillis(300)
                }
            repeat(2) { client.get("http://vendor/x") }
            assertFailsWith<CircuitOpenException> { client.get("http://vendor/x") }

            delay(400)
            val probe = client.get("http://vendor/x")

            assertEquals(HttpStatusCode.OK, probe.status)
            assertEquals(HttpStatusCode.OK, client.get("http://vendor/x").status, "closed again")
        }

    @Test
    fun `a failed probe opens the circuit again`() =
        runBlocking<Unit> {
            val client =
                clients({ status(HttpStatusCode.InternalServerError) })
                    .named("v") {
                        maxAttempts = 1
                        circuitFailureThreshold = 1
                        circuitOpenFor = Duration.ofMillis(300)
                    }
            client.get("http://vendor/x")
            delay(400)

            client.get("http://vendor/x") // the probe, fails
            assertFailsWith<CircuitOpenException> { client.get("http://vendor/x") }
        }

    /** A circuit opened by one failure whose wait is over, so the next call is its probe; [probe] is what that meets. */
    private fun halfOpen(probe: suspend MockRequestHandleScope.() -> HttpResponseData): HttpClient {
        val engine =
            MockEngine { request ->
                calls += request
                when (calls.size) {
                    1 -> status(HttpStatusCode.InternalServerError)
                    2 -> probe()
                    else -> ok()
                }
            }
        return VendorHttpClients(telemetry, { engine }, clock, retryBaseMillis = 1).named("v") {
            maxAttempts = 1
            requestTimeout = Duration.ofMillis(200)
            circuitFailureThreshold = 1
            circuitOpenFor = Duration.ofSeconds(30)
        }
    }

    private class MovableClock(var now: Instant = Instant.EPOCH) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    private val clock = MovableClock()

    private fun waitOutTheCircuit() {
        clock.now = clock.now.plusSeconds(31)
    }

    @Test
    fun `a probe that times out opens the circuit again, and a later call gets through`() =
        runBlocking<Unit> {
            val client = halfOpen { awaitCancellation() }
            client.get("http://vendor/x")
            waitOutTheCircuit()

            assertFails { client.get("http://vendor/x") }
            assertFailsWith<CircuitOpenException>("a timeout is a failure") { client.get("http://vendor/x") }
            assertEquals(2, calls.size)
            waitOutTheCircuit()

            assertEquals("ok", client.get("http://vendor/x").text())
        }

    @Test
    fun `a probe whose caller goes away counts for nothing, and the next call is the probe`() =
        runBlocking<Unit> {
            val isAsked = CompletableDeferred<Unit>()
            val client =
                halfOpen {
                    isAsked.complete(Unit)
                    awaitCancellation()
                }
            client.get("http://vendor/x")
            waitOutTheCircuit()

            val probe = launch { runCatching { client.get("http://vendor/x") } }
            isAsked.await()
            assertFailsWith<CircuitOpenException>("one probe at a time") { client.get("http://vendor/x") }
            // As when a request beside it timed out and took the whole scope down: still not this vendor's failure.
            probe.cancel(CancellationException("gone", HttpRequestTimeoutException("http://other/y", 200)))
            probe.join()

            assertEquals("ok", client.get("http://vendor/x").text())
            assertEquals("ok", client.get("http://vendor/x").text(), "and the circuit is closed")
        }

    /** A caller that goes away once its request has arrived, which [arrived] counts. */
    private suspend fun leaveOnceAsked(
        client: HttpClient,
        url: String,
        arrived: () -> Int,
    ) = coroutineScope {
        val before = arrived()
        val call = launch { runCatching { client.get(url) { timeout { requestTimeoutMillis = 60_000 } } } }
        withTimeout(30_000) { while (arrived() == before) delay(5) }
        call.cancelAndJoin()
    }

    @Test
    fun `timeouts in a row open the circuit, and callers going away don't`() =
        runBlocking<Unit> {
            val engine =
                MockEngine { request ->
                    calls += request
                    awaitCancellation()
                }
            val client =
                VendorHttpClients(telemetry, { engine }, clock, retryBaseMillis = 1).named("v") {
                    maxAttempts = 1
                    requestTimeout = Duration.ofMillis(200)
                    circuitFailureThreshold = 2
                }
            repeat(3) { leaveOnceAsked(client, "http://vendor/x") { calls.size } }
            repeat(2) { assertFalse(assertFails { client.get("http://vendor/x") } is CircuitOpenException) }
            assertFailsWith<CircuitOpenException> { client.get("http://vendor/x") }
            assertEquals(5, calls.size)
        }

    /** A server that answers every request with [start] and then nothing more, and how many it was sent. */
    private class SilentServer(private val start: String = "") : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val open = CopyOnWriteArrayList<Socket>()
        val requests = AtomicInteger()
        val url = "http://127.0.0.1:${server.localPort}/x"

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    open += socket
                    thread(isDaemon = true) { runCatching { swallow(socket) } }
                }
            }
        }

        private fun swallow(socket: Socket) =
            socket.getInputStream().bufferedReader().forEachLine { line ->
                if (line.endsWith(" HTTP/1.1")) {
                    requests.incrementAndGet()
                    socket.getOutputStream().write(start.toByteArray())
                }
            }

        override fun close() {
            server.close()
            open.forEach { it.close() }
        }
    }

    @Test
    fun `a call that times out is sent once and is one failure, with the default attempts and threshold`() =
        runBlocking<Unit> {
            val sends =
                mapOf<String, suspend (HttpClient, String) -> HttpResponse>(
                    "GET" to { client, url -> client.get(url) },
                    "POST with a key" to { client, url ->
                        client.post(url) {
                            header(IDEMPOTENCY_KEY_HEADER, "key-1")
                            setBody("pay")
                        }
                    },
                )
            for ((name, send) in sends) {
                SilentServer().use { server ->
                    VendorHttpClients(telemetry, retryBaseMillis = 1).use { clients ->
                        val client = clients.named("v") { requestTimeout = Duration.ofMillis(300) }
                        repeat(5) { call ->
                            assertFailsWith<HttpRequestTimeoutException>("$name, call ${call + 1}") {
                                send(client, server.url)
                            }
                        }
                        assertFailsWith<CircuitOpenException>(name) { send(client, server.url) }
                        assertEquals(5, server.requests.get(), name)
                    }
                }
            }
        }

    @Test
    fun `an answer that stops halfway is a timeout too, and one failure`() =
        runBlocking<Unit> {
            SilentServer("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nhalf").use { server ->
                VendorHttpClients(telemetry, retryBaseMillis = 1).use { clients ->
                    val client =
                        clients.named("v") {
                            requestTimeout = Duration.ofMillis(300)
                            circuitFailureThreshold = 2
                        }
                    repeat(3) { leaveOnceAsked(client, server.url) { server.requests.get() } }
                    repeat(2) { assertFailsWith<HttpRequestTimeoutException> { client.get(server.url) } }
                    assertFailsWith<CircuitOpenException> { client.get(server.url) }
                    assertEquals(5, server.requests.get(), "the three whose caller left count for nothing")
                }
            }
        }

    @Test
    fun `a Retry-After longer than the call has left is not waited for, and the caller gets the vendor's answer`() =
        runBlocking<Unit> {
            for (retryAfter in listOf("3", "3600", "${Long.MAX_VALUE}")) {
                calls.clear()
                val client =
                    clients(
                        { status(HttpStatusCode.ServiceUnavailable, HttpHeaders.RetryAfter to retryAfter) },
                        { ok() },
                    ).named("v") {
                        requestTimeout = Duration.ofSeconds(2)
                        circuitFailureThreshold = 2
                    }

                val answer = withTimeoutOrNull(1_500) { client.get("http://vendor/x") }

                assertEquals(HttpStatusCode.ServiceUnavailable, answer?.status, "Retry-After: $retryAfter")
                assertEquals(1, calls.size)
                assertEquals("ok", client.get("http://vendor/x").text(), "one failure, so still closed")
            }
        }

    @Test
    fun `a call's own time limit decides how long a Retry-After may be`() =
        runBlocking<Unit> {
            val client =
                clients(
                    { status(HttpStatusCode.TooManyRequests, HttpHeaders.RetryAfter to "1") },
                    { ok() },
                ).named("v")

            val answer = client.get("http://vendor/x") { timeout { requestTimeoutMillis = 900 } }

            assertEquals(HttpStatusCode.TooManyRequests, answer.status)
            assertEquals(1, calls.size)
        }

    @Test
    fun `a failed connection is not tried again when the wait would outlast the call`() =
        runBlocking<Unit> {
            val engine =
                MockEngine { request ->
                    calls += request
                    throw ConnectException("refused")
                }
            val client =
                VendorHttpClients(telemetry, { engine }, retryBaseMillis = 4_000).named("v") {
                    requestTimeout = Duration.ofSeconds(1)
                }

            assertFailsWith<ConnectException> { client.get("http://vendor/x") }

            assertEquals(1, calls.size)
        }

    @Test
    fun `a request that has already timed out is neither sent nor counted`() =
        runBlocking<Unit> {
            val client = clients({ ok() }).named("v") { circuitFailureThreshold = 1 }

            assertFails {
                client.get("http://vendor/x") {
                    executionContext.cancel(CancellationException("late", HttpRequestTimeoutException("x", 1)))
                }
            }

            assertEquals(0, calls.size)
            assertEquals("ok", client.get("http://vendor/x").text(), "still closed")
        }

    @Test
    fun `a 503 that is retried counts once for each attempt, and a success among them starts the count again`() =
        runBlocking<Unit> {
            val unwell: MockRequestHandleScope.(HttpRequestData) -> Any =
                { status(HttpStatusCode.ServiceUnavailable) }
            val recovers = clients(unwell, unwell, { ok() }, unwell).named("v")
            assertEquals("ok", recovers.get("http://vendor/x").text())
            assertEquals(3, calls.size)
            assertEquals(HttpStatusCode.ServiceUnavailable, recovers.get("http://vendor/x").status)
            assertEquals(6, calls.size, "three failures since the success: closed")

            assertFailsWith<CircuitOpenException> { recovers.get("http://vendor/x") }
            assertEquals(8, calls.size, "the fifth failure cuts the retries off")
        }

    @Test
    fun `an Error during a probe gives its turn back`() =
        runBlocking<Unit> {
            val client = halfOpen { throw NoClassDefFoundError("ours, not the vendor's") }
            client.get("http://vendor/x")
            waitOutTheCircuit()

            assertFailsWith<NoClassDefFoundError> { client.get("http://vendor/x") }

            assertEquals("ok", client.get("http://vendor/x").text())
        }

    @Test
    fun `of two calls at once after the open time, one is the probe`() =
        runBlocking<Unit> {
            val bothAsked = CompletableDeferred<Unit>()
            val client =
                halfOpen {
                    bothAsked.await()
                    ok()
                }
            client.get("http://vendor/x")
            waitOutTheCircuit()

            val outcomes = Channel<Result<HttpResponse>>(2)
            repeat(2) { launch(Dispatchers.Default) { outcomes.send(runCatching { client.get("http://vendor/x") }) } }

            assertTrue(outcomes.receive().exceptionOrNull() is CircuitOpenException, "refused while the probe is out")
            bothAsked.complete(Unit)
            assertEquals("ok", outcomes.receive().getOrThrow().text())
            assertEquals(2, calls.size)
        }

    @Test
    fun `an older call that ends badly during a probe doesn't let a second probe start`() {
        val breaker = CircuitBreaker("v", threshold = 1, openFor = Duration.ofSeconds(30), clock = clock)
        val older = List(2) { breaker.beforeCall() }
        breaker.onFailure(breaker.beforeCall())
        waitOutTheCircuit()
        val probe = breaker.beforeCall()

        breaker.onFailure(older[0])
        breaker.onAbandoned(older[1])
        waitOutTheCircuit()
        assertFailsWith<CircuitOpenException>("the probe is still out") { breaker.beforeCall() }

        breaker.onFailure(probe)
        assertFailsWith<CircuitOpenException>("open again") { breaker.beforeCall() }
        waitOutTheCircuit()
        breaker.onAbandoned(breaker.beforeCall())
        breaker.beforeCall()
        breaker.onSuccess()
        assertFalse(breaker.isOpen)
    }

    @Test
    fun `a success in between resets the count of failures in a row`() =
        runBlocking<Unit> {
            val client =
                clients({
                    status(HttpStatusCode.InternalServerError)
                }, {
                    status(
                        HttpStatusCode.InternalServerError,
                    )
                }, { ok() }, { status(HttpStatusCode.InternalServerError) })
                    .named("v") {
                        maxAttempts = 1
                        circuitFailureThreshold = 3
                    }

            repeat(4) { client.get("http://vendor/x") }

            assertEquals(4, calls.size)
            assertEquals(
                HttpStatusCode.InternalServerError,
                client.get("http://vendor/x").status,
                "still closed: only one failure since the success",
            )
        }

    // ---- logging, metrics, configuration -------------------------------------------------------------------

    @Test
    fun `an attempt is logged and measured without its query, body or headers`() =
        runBlocking<Unit> {
            val client = clients({ ok() }).named("africastalking")

            client.post("http://vendor/messaging?phone=%2B254712345678&code=482913") {
                operation("send_sms")
                header(HttpHeaders.Authorization, "Bearer secret-token")
                setBody("to=+254712345678&message=Your code is 482913")
            }

            val line = logs.list.single { it.message == "attempt" }
            val everything = line.formattedMessage + line.argumentArray.joinToString { it.toString() }
            assertTrue(everything.contains("url.path=/messaging"), everything)
            assertTrue(everything.contains("vendor=africastalking"), everything)
            for (secret in listOf("254712345678", "482913", "secret-token", "phone=")) {
                assertFalse(everything.contains(secret), "'$secret' must not be logged: $everything")
            }
            assertEquals(Metrics.INTEGRATION_DURATION, telemetry.records.single().first)
            assertEquals(
                mapOf("vendor" to "africastalking", "operation" to "send_sms", "outcome" to "ok"),
                telemetry.records.single().second,
            )
        }

    @Test
    fun `a failed attempt logs only the exception class, never its message`() =
        runBlocking<Unit> {
            val client =
                clients({ throw ConnectException("refused connecting to http://vendor/x?code=482913") }).named("v") {
                    maxAttempts =
                        1
                }

            assertFailsWith<ConnectException> { client.get("http://vendor/x") }

            val line = logs.list.single { it.message == "attempt failed" }
            assertFalse(line.argumentArray.joinToString { it.toString() }.contains("482913"))
            assertTrue(line.argumentArray.joinToString { it.toString() }.contains("error=ConnectException"))
            assertEquals("failure", telemetry.records.single().second["outcome"])
        }

    @Test
    fun `a GET follows a redirect unless its client is told not to`() =
        runBlocking<Unit> {
            val moved: MockRequestHandleScope.(HttpRequestData) -> Any =
                { status(HttpStatusCode.Found, HttpHeaders.Location to "http://elsewhere/x") }

            assertEquals("ok", clients(moved, { ok() }).named("v").get("http://vendor/x").text())
            assertEquals(listOf("vendor", "elsewhere"), calls.map { it.url.host })

            calls.clear()
            val client = clients(moved, { ok() }).named("v") { followRedirects = false }
            assertEquals(HttpStatusCode.Found, client.get("http://vendor/x").status)
            assertEquals(listOf("vendor"), calls.map { it.url.host })
        }

    @Test
    fun `the base url is applied to relative paths, and a name always gives the same client`() =
        runBlocking<Unit> {
            val clients = clients({ ok() })
            val client = clients.named("v") { baseUrl = "https://api.vendor.test/v2/" }

            client.get("messages")

            assertEquals("https://api.vendor.test/v2/messages", calls.single().url.toString())
            assertTrue(clients.named("v") === client)
        }
}
