package com.circaso.integrations.impl.fonbnk

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.PaymentPartnerNotifications
import com.circaso.shared.Network
import com.circaso.shared.Resource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FonbnkWebhookTest {
    private val secret = "whsec-test"

    private class Bell(var answer: () -> Resource<Unit> = { Resource.success(Unit) }) : PaymentPartnerNotifications {
        val rung = mutableListOf<List<Any?>>()

        override suspend fun onOrderChanged(
            partner: String,
            network: Network,
            partnerOrderId: String,
            reference: String?,
        ): Resource<Unit> {
            rung += listOf(partner, network, partnerOrderId, reference)
            return answer()
        }
    }

    private fun webhook(bell: PaymentPartnerNotifications?) = FonbnkWebhook(secret) { bell }

    private fun change(
        status: String = "payout_successful",
        updatedAt: String = "2025-12-31T05:46:40.000Z",
        id: String = "o-1",
    ) = (
        """{"event":"order-status-change","data":{"order":{"_id":"$id","merchantOrderParams":"ref-1",""" +
            """"status":"$status","type":"off_ramp","updatedAt":"$updatedAt"},"userKyc":{"passedKycType":"basic"}}}"""
    ).toByteArray()

    private fun signed(body: ByteArray, with: String = secret) =
        mapOf("x-signature" to FonbnkWebhook.signatureOf(body, with))

    @Test
    fun `the plan's test vector verifies, in either case`() =
        runTest {
            val body = """{"event":"order-status-change"}""".toByteArray()
            val signature = "bd71a6391dbd74ba40f860ec8674c1196f7b2088afc378f6389c4f7479499ba8"
            val webhook = webhook(null)
            assertEquals("fonbnk", webhook.name)
            assertTrue(webhook.answersAfterTranslation, "a failure must make Fonbnk deliver again")
            assertTrue(webhook.verifySignature(mapOf("x-signature" to signature), body))
            assertTrue(webhook.verifySignature(mapOf("x-signature" to signature.uppercase()), body))
        }

    @Test
    fun `a changed body, another secret, no signature and no secret are all refused`() =
        runTest {
            val body = change()
            val webhook = webhook(Bell())
            assertTrue(webhook.verifySignature(signed(body), body))
            assertFalse(webhook.verifySignature(signed(body), change(id = "o-2")))
            assertFalse(webhook.verifySignature(signed(body, with = "another"), body))
            assertFalse(webhook.verifySignature(emptyMap(), body))
            assertFalse(webhook.verifySignature(mapOf("x-signature" to ""), body))
            assertFalse(FonbnkWebhook(null) { Bell() }.verifySignature(signed(body, with = ""), body))
        }

    @Test
    fun `a repeat has the same id, and the same status at another time has a new one`() {
        val webhook = webhook(null)
        val first = webhook.deliveryId(emptyMap(), change())
        assertEquals("o-1:payout_successful:2025-12-31T05:46:40.000Z", first)
        assertEquals(first, webhook.deliveryId(emptyMap(), change()))
        assertNotEquals(first, webhook.deliveryId(emptyMap(), change(updatedAt = "2025-12-31T05:50:00.000Z")))
        assertNotEquals(first, webhook.deliveryId(emptyMap(), change(status = "payout_failed")))
        assertNull(webhook.deliveryId(emptyMap(), change(updatedAt = "")), "never one id for two changes")
        assertNull(webhook.deliveryId(emptyMap(), """{"event":"kyc","data":{}}""".toByteArray()))
        assertNull(webhook.sentAt(emptyMap(), change()))
    }

    /** What the gateway does with a delivery: skip an id it has seen, and keep an id once its delivery succeeded. */
    private suspend fun deliver(
        webhook: FonbnkWebhook,
        seen: MutableSet<String>,
        body: ByteArray,
    ) {
        val id = webhook.deliveryId(emptyMap(), body)
        if (id in seen) return
        if (webhook.translate(body) is Resource.Success && id != null) seen += id
    }

    @Test
    fun `another event about the same order never stands in for its change, whichever comes first`() =
        runTest {
            val other = change().decodeToString().replace("order-status-change", "kyc").toByteArray()
            assertNull(webhook(null).deliveryId(emptyMap(), other))
            for (deliveries in listOf(listOf(other, change()), listOf(change(), other))) {
                val bell = Bell()
                val webhook = webhook(bell)
                val seen = mutableSetOf<String>()
                for (body in deliveries + deliveries) deliver(webhook, seen, body)
                assertEquals(1, bell.rung.size, "the change rings, and its repeat doesn't")
            }
        }

    @Test
    fun `a listener's error is passed on without its cause`() =
        runTest {
            val error = IntegrationError.Unavailable("Fonbnk")
            val bell = Bell { Resource.error(error, IllegalStateException("about someone@example.com")) }
            val answer = assertIs<Resource.Error>(webhook(bell).translate(change()))
            assertEquals(error, answer.error)
            assertNull(answer.cause)
        }

    @Test
    fun `an order's change rings with its ids and nothing else`() =
        runTest {
            val bell = Bell()
            assertIs<Resource.Success<Unit>>(webhook(bell).translate(change()))
            assertEquals(listOf(listOf<Any?>("fonbnk", Network.MAINNET, "o-1", "ref-1")), bell.rung)
        }

    @Test
    fun `verification events and unknown ones are acknowledged, whatever they hold`() =
        runTest {
            val bell = Bell()
            for (body in listOf("""{"event":"kyc","data":{"order":7}}""", """{"event":"new","data":[]}""", "{}")) {
                assertIs<Resource.Success<Unit>>(webhook(bell).translate(body.toByteArray()), body)
            }
            assertTrue(bell.rung.isEmpty())
        }

    @Test
    fun `a delivery that fails is refused, and rings again when it comes back`() =
        runTest {
            val bell = Bell { Resource.error(IntegrationError.Unavailable("Fonbnk")) }
            val webhook = webhook(bell)
            assertIs<Resource.Error>(webhook.translate(change()))
            bell.answer = { Resource.success(Unit) }
            assertIs<Resource.Success<Unit>>(webhook.translate(change()))
            assertEquals(2, bell.rung.size)
        }

    @Test
    fun `with nothing listening a delivery is refused so that it comes again`() =
        runTest {
            val error = assertIs<Resource.Error>(webhook(null).translate(change()))
            assertIs<IntegrationError.Unavailable>(error.error)
        }

    @Test
    fun `a listener that throws is a refusal without its exception`() =
        runTest {
            val logs =
                FonbnkSamples.logsOf {
                    val bell = Bell { throw IllegalStateException("about someone@example.com") }
                    assertNull(assertIs<Resource.Error>(webhook(bell).translate(change())).cause)
                }
            assertTrue("IllegalStateException" in logs)
            assertFalse("example.com" in logs)
        }

    @Test
    fun `an order's change that names no order, or isn't JSON, is refused`() =
        runTest {
            val bell = Bell()
            val bodies = listOf("not json", """{"event":"order-status-change"}""", change(id = "").decodeToString())
            for (body in bodies) assertIs<Resource.Error>(webhook(bell).translate(body.toByteArray()), body)
            assertTrue(bell.rung.isEmpty())
        }
}
