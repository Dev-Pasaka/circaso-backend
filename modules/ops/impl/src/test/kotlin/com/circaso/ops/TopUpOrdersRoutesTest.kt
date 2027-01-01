package com.circaso.ops

import com.circaso.ops.presentation.dto.TopUpOrdersResponse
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Top-ups on the ops routes (2027-01-01), by the cash-outs' rules. */
class TopUpOrdersRoutesTest {
    private val harness = OpsHarness()
    private val orders = harness.topUpOrders

    private suspend fun ApplicationTestBuilder.read(path: String, role: StaffRole = StaffRole.FINANCE): HttpResponse =
        client.get("/v1/ops/payments/top-ups$path") { header(OpsHarness.ROLE_HEADER, role.name) }

    private suspend fun ApplicationTestBuilder.check(orderId: UUID, role: StaffRole = StaffRole.ADMIN): HttpResponse =
        client.post("/v1/ops/payments/top-ups/$orderId/check") {
            header(OpsHarness.ROLE_HEADER, role.name)
            header("Idempotency-Key", "key-$orderId")
        }

    private suspend fun HttpResponse.page(): TopUpOrdersResponse {
        val data = CircasoJson.parseToJsonElement(bodyAsText()).jsonObject.getValue("data")
        return CircasoJson.decodeFromJsonElement(TopUpOrdersResponse.serializer(), data)
    }

    @Test
    fun `the list pages newest first and narrows to a state or to those who say they paid`() =
        testApplication {
            application { harness.install(this) }
            val oldest = orders.add("EXPIRED", 0, isSaidPaid = true)
            orders.add("REVIEW", 1)
            orders.add("PAID", 2)
            val first = read("?network=TESTNET&limit=2").page()
            assertEquals(listOf("PAID", "REVIEW"), first.items.map { it.state })
            assertEquals(1 to "130000", first.ordersAtRisk to first.atRiskMinor)
            val second = read("?network=TESTNET&limit=2&cursor=${first.nextCursor}").page()
            assertEquals(listOf(oldest.orderId.toString()), second.items.map { it.orderId })
            assertNull(second.nextCursor)
            assertEquals(
                "usdc_not_seen",
                read("?network=TESTNET&state=review")
                    .page()
                    .items
                    .single()
                    .failureReason,
            )

            val said = read("?network=TESTNET&saidPaid=true").page().items.single()
            assertEquals(oldest.orderId.toString(), said.orderId)
            assertNotNull(said.watchedUntil)
            assertEquals("130000" to "9980000", said.payMinor to said.receiveMinor)
            assertTrue(said.stateSince != said.updatedAt)

            for (path in listOf("", "?network=TESTNET&cursor=x", "?network=TESTNET&saidPaid=false")) {
                assertEquals(HttpStatusCode.BadRequest, read(path).status, path)
            }
            assertEquals(HttpStatusCode.Forbidden, read("?network=TESTNET", StaffRole.SUPPORT).status)
        }

    @Test
    fun `one order shows its history and which prompt was sent`() =
        testApplication {
            application { harness.install(this) }
            val body = read("/${orders.add("PAID", 0).orderId}").bodyAsText()
            assertTrue(""""to":"CREATING"""" in body && """"kind":"PROMPT_TOP_UP"""" in body, body)
            assertTrue(""""attempt":1""" in body, body)
            assertEquals(HttpStatusCode.NotFound, read("/${UUID.randomUUID()}").status)
        }

    @Test
    fun `only an admin has an order read again, and it is audited`() =
        testApplication {
            application { harness.install(this) }
            val order = orders.add("PAID", 0)
            assertEquals(HttpStatusCode.Forbidden, check(order.orderId, StaffRole.FINANCE).status)
            assertTrue(orders.checked.isEmpty() && harness.audit.entries.isEmpty())

            val answer = check(order.orderId)
            assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
            assertEquals(listOf(order.orderId), orders.checked.toList())
            val line = harness.audit.entries.single()
            assertEquals("payments_top_up.check" to order.orderId.toString(), line.action to line.targetId)
            assertEquals("payments_top_up", line.targetType)

            assertEquals(HttpStatusCode.Conflict, check(orders.add("REFUNDED", 1).orderId).status)
        }
}
