package com.circaso.integrations.impl.fonbnk

import com.circaso.infrastructure.api.CircuitOpenException
import com.circaso.infrastructure.api.HttpClients
import com.circaso.infrastructure.api.VendorHttpConfig
import com.circaso.infrastructure.api.operation
import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.ParametersBuilder
import io.ktor.http.contentType
import io.ktor.http.formUrlEncode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.slf4j.LoggerFactory
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import java.time.Clock
import java.time.Duration

/** What came of one call: an answer to read, or one of the two ways there is none. */
internal sealed interface FonbnkAnswer {
    class Replied(val status: Int, val body: String, val retryAfterSeconds: Long?) : FonbnkAnswer {
        override fun toString(): String = "Replied($status, ***)"
    }

    /** The request provably never left: no connection, no such host, or an open circuit. */
    data class NotSent(val isCircuitOpen: Boolean) : FonbnkAnswer

    /** It left, or may have, and no whole answer came back. */
    data object Lost : FonbnkAnswer
}

/**
 * Signs and sends Fonbnk's calls. **Neither client ever repeats one** (`maxAttempts = 1`): the shared client repeats a
 * POST answered `429` or `503`, and a create sent twice is two orders. [orders] carries only the three calls that move
 * an order, so failing reads never open the circuit in front of a confirm.
 *
 * Nor does either follow a redirect, which would hand our signature to another host.
 *
 * An exception stops here. Its message can hold the URL and so whatever is in the query, which is why only its class is
 * logged and nothing of it is handed on.
 */
internal class FonbnkClient(
    private val reads: HttpClient,
    private val orders: HttpClient,
    private val clientId: String,
    private val signer: FonbnkSigner,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(FonbnkClient::class.java)

    suspend fun read(
        operation: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
    ): FonbnkAnswer {
        val endpoint = endpointOf(path, query)
        return ask(operation) { reads.get(endpoint) { sign(operation, endpoint) } }
    }

    /** A quote is a POST that makes a price and no order: harmless to lose, so it goes with the reads. */
    suspend fun price(
        operation: String,
        path: String,
        body: String,
    ): FonbnkAnswer = post(reads, operation, path, body)

    /** One of the calls that must never be made twice. */
    suspend fun order(
        operation: String,
        path: String,
        body: String,
    ): FonbnkAnswer = post(orders, operation, path, body)

    private suspend fun post(
        client: HttpClient,
        operation: String,
        path: String,
        body: String,
    ): FonbnkAnswer =
        ask(operation) {
            client.post(path) {
                sign(operation, path)
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }

    /** The query is encoded once, here: what is signed is the very text that is sent. */
    private fun endpointOf(path: String, query: List<Pair<String, String>>): String {
        if (query.isEmpty()) return path
        val parameters = ParametersBuilder().apply { query.forEach { (name, value) -> append(name, value) } }
        return "$path?${parameters.build().formUrlEncode()}"
    }

    private fun HttpRequestBuilder.sign(operation: String, endpoint: String) {
        val timestamp = clock.millis()
        operation(operation)
        header(CLIENT_ID_HEADER, clientId)
        header(TIMESTAMP_HEADER, timestamp.toString())
        header(SIGNATURE_HEADER, signer.sign(timestamp, endpoint))
    }

    private suspend fun ask(operation: String, send: suspend () -> HttpResponse): FonbnkAnswer =
        try {
            val response = send()
            FonbnkAnswer.Replied(
                status = response.status.value,
                body = response.bodyAsText(),
                retryAfterSeconds = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull(),
            )
        } catch (e: CancellationException) {
            // Ours when the caller has gone. Otherwise the client gave up while the answer was coming in.
            currentCoroutineContext().ensureActive()
            failed(operation, e)
        } catch (e: Exception) {
            failed(operation, e)
        }

    private fun failed(operation: String, failure: Exception): FonbnkAnswer {
        val causes = generateSequence<Throwable>(failure) { it.cause }.take(CAUSE_DEPTH).toList()
        val neverLeft = causes.any(::isBeforeSending)
        log.warn(
            "fonbnk call failed: operation={} sent={} error={}",
            operation,
            if (neverLeft) "no" else "maybe",
            failure::class.simpleName,
        )
        if (!neverLeft) return FonbnkAnswer.Lost
        return FonbnkAnswer.NotSent(isCircuitOpen = causes.any { it is CircuitOpenException })
    }

    /** Only what fails before a byte of the request is written. A timeout while waiting for the answer is not that. */
    private fun isBeforeSending(failure: Throwable): Boolean =
        failure is CircuitOpenException || failure is ConnectTimeoutException || failure is ConnectException ||
            failure is UnknownHostException || failure is UnresolvedAddressException ||
            failure is NoRouteToHostException

    override fun toString(): String = "FonbnkClient(***)"

    companion object {
        const val BASE_URL = "https://api.fonbnk.com"
        const val READS = "fonbnk"
        const val ORDERS = "fonbnk-orders"
        const val CLIENT_ID_HEADER = "x-client-id"
        const val TIMESTAMP_HEADER = "x-timestamp"
        const val SIGNATURE_HEADER = "x-signature"
        private const val CAUSE_DEPTH = 8

        /** Fonbnk's own sample waits this long. */
        private val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(30)

        fun of(
            clients: HttpClients,
            clientId: String,
            signer: FonbnkSigner,
        ): FonbnkClient {
            val once: VendorHttpConfig.() -> Unit = {
                baseUrl = BASE_URL
                requestTimeout = REQUEST_TIMEOUT
                maxAttempts = 1
                followRedirects = false
            }
            return FonbnkClient(
                reads = clients.named(READS, once),
                orders = clients.named(ORDERS, once),
                clientId = clientId,
                signer = signer,
            )
        }
    }
}
