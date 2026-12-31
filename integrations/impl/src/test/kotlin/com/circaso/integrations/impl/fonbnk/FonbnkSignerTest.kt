package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.impl.FakeHttpClients
import com.circaso.integrations.impl.FakeHttpClients.Companion.json
import com.circaso.shared.Network
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FonbnkSignerTest {
    private val vector = "IulZ47hiHUzr8QnG9vNef2Mzk2iLRugIx9K1muKce2g="

    @Test
    fun `it signs the plan's test vector`() {
        val signer = assertNotNull(FonbnkSigner.of("c2VjcmV0LXRlc3Q"))
        assertEquals(vector, signer.sign(1_767_160_000_000, "/api/v2/order?orderId=665"))
    }

    @Test
    fun `the secret may come with its padding, without it, or with spaces around it`() {
        for (secret in listOf("c2VjcmV0LXRlc3Q=", " c2VjcmV0LXRlc3Q\n")) {
            assertEquals(vector, FonbnkSigner.of(secret)?.sign(1_767_160_000_000, "/api/v2/order?orderId=665"))
        }
    }

    @Test
    fun `a secret that isn't base64 makes no signer, and a signer doesn't print its key`() {
        assertNull(FonbnkSigner.of("not base64!"))
        assertNull(FonbnkSigner.of(""))
        assertEquals("FonbnkSigner(***)", FonbnkSigner.of("c2VjcmV0LXRlc3Q").toString())
    }

    @Test
    fun `what is signed is the path and query that were sent, with a plus and every other special character in it`() =
        runTest {
            val clients = FakeHttpClients { json("{}", 500) }
            val partner = FonbnkSamples.partner(clients)

            partner.orderByReference(Network.MAINNET, "a+b c&d=e/é@x")
            partner.limits(Network.MAINNET, FonbnkSamples.route)
            partner.payoutRoutes(Network.MAINNET)
            partner.quote(Network.MAINNET, FonbnkSamples.receive500)
            partner.cancel(Network.MAINNET, "order-1")

            assertEquals(5, clients.requests.size)
            assertTrue(
                "a%2Bb" in
                    clients.requests
                        .first()
                        .url.encodedQuery,
                "the plus is encoded",
            )
            for (request in clients.requests) {
                val sent = request.url.encodedPathAndQuery
                assertEquals("api.fonbnk.com", request.url.host)
                assertEquals(FonbnkSamples.CLIENT_ID, request.headers["x-client-id"])
                assertEquals("1767160000000", request.headers["x-timestamp"])
                val expected = FonbnkSigner.of(FonbnkSamples.API_SECRET)!!.sign(1_767_160_000_000, sent)
                assertEquals(expected, request.headers["x-signature"], request.url.encodedPath)
            }
        }
}
