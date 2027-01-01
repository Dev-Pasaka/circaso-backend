package com.circaso.ops

import com.circaso.ops.presentation.dto.PaymentOrdersResponse
import com.circaso.shared.CircasoJson
import com.circaso.shared.StaffRole
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Cash-outs on the ops routes (E3): FINANCE and ADMIN read; only ADMIN asks for a new read, and it is audited. */
class PaymentOrdersRoutesTest {
    private val harness = OpsHarness()
    private val orders = harness.paymentOrders

    private suspend fun ApplicationTestBuilder.read(path: String, role: StaffRole = StaffRole.FINANCE): HttpResponse =
        client.get("/v1/ops/payments/orders$path") { header(OpsHarness.ROLE_HEADER, role.name) }

    private suspend fun ApplicationTestBuilder.check(orderId: UUID, role: StaffRole = StaffRole.ADMIN): HttpResponse =
        client.post("/v1/ops/payments/orders/$orderId/check") {
            header(OpsHarness.ROLE_HEADER, role.name)
            header("Idempotency-Key", "key-$orderId")
        }

    private suspend fun HttpResponse.page(): PaymentOrdersResponse {
        val data = CircasoJson.parseToJsonElement(bodyAsText()).jsonObject.getValue("data")
        return CircasoJson.decodeFromJsonElement(PaymentOrdersResponse.serializer(), data)
    }

    @Test
    fun `the list pages newest first with the money that is out, and narrows to a state`() =
        testApplication {
            application { harness.install(this) }
            val oldest = orders.add("COMPLETED", 0)
            orders.add("REVIEW", 1)
            orders.add("FUNDED", 2)
            val first = read("?network=TESTNET&limit=2").page()
            assertEquals(listOf("FUNDED", "REVIEW"), first.items.map { it.state })
            assertEquals(1 to "10000000", first.ordersAtRisk to first.atRiskMinor)
            val second = read("?network=TESTNET&limit=2&cursor=${first.nextCursor}").page()
            assertEquals(listOf(oldest.orderId.toString()), second.items.map { it.orderId })
            assertNull(second.nextCursor)
            val review = read("?network=TESTNET&state=review").page().items.single()
            assertEquals("REVIEW" to "transfer_mismatch", review.state to review.failureReason)
            assertEquals(review.createdAt, review.partnerMissingSince)
            assertTrue(review.partnerMissingAt != null && first.items.first().partnerMissingAt == null)

            for (path in listOf("", "?network=TESTNET&cursor=x")) {
                assertEquals(HttpStatusCode.BadRequest, read(path).status, path)
            }
            assertEquals(HttpStatusCode.Forbidden, read("?network=TESTNET", StaffRole.SUPPORT).status)
        }

    @Test
    fun `one order shows its history and what was sent to the partner`() =
        testApplication {
            application { harness.install(this) }
            val body = read("/${orders.add("FUNDED", 0).orderId}").bodyAsText()
            assertTrue(""""to":"CREATING"""" in body && """"kind":"CREATE_ORDER","outcome":"ACCEPTED"""" in body, body)
            assertEquals(HttpStatusCode.NotFound, read("/${UUID.randomUUID()}").status)
            assertEquals(HttpStatusCode.BadRequest, read("/nothing").status)
        }

    @Test
    fun `only an admin has an order read again, and it is audited`() =
        testApplication {
            application { harness.install(this) }
            val order = orders.add("FUNDED", 0)
            assertEquals(HttpStatusCode.Forbidden, check(order.orderId, StaffRole.FINANCE).status)
            assertTrue(orders.checked.isEmpty() && harness.audit.entries.isEmpty())

            val answer = check(order.orderId)
            assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
            assertEquals(listOf(order.orderId), orders.checked.toList())
            val line = harness.audit.entries.single()
            assertEquals("payments_order.check" to order.orderId.toString(), line.action to line.targetId)

            val over = check(orders.add("COMPLETED", 1).orderId)
            assertEquals(HttpStatusCode.Conflict, over.status)
            assertTrue("payments.order_over" in over.bodyAsText())
        }
}
