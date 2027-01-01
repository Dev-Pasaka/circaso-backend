package com.circaso.ops

import com.circaso.ops.domain.models.AuditOutcome
import com.circaso.payments.api.OpsPartnerKyc
import com.circaso.shared.Network
import com.circaso.shared.StaffRole
import com.circaso.shared.UserId
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Payments on the ops routes (decision 2026-12-31): FINANCE and ADMIN read, only ADMIN changes, with a reason, audited
 * with who, why and what changed.
 */
class PaymentsRoutesTest {
    private val harness = OpsHarness()
    private val payments = harness.payments
    private val user = harness.accounts.add()

    private fun HttpRequestBuilder.signedIn(role: StaffRole) {
        header(OpsHarness.ROLE_HEADER, role.name)
        header("Idempotency-Key", "key-1")
    }

    private suspend fun ApplicationTestBuilder.read(path: String, role: StaffRole = StaffRole.FINANCE): HttpResponse =
        client.get("/v1/ops/payments$path") { signedIn(role) }

    private suspend fun ApplicationTestBuilder.put(
        path: String,
        body: String,
        role: StaffRole = StaffRole.ADMIN,
    ): HttpResponse =
        client.put("/v1/ops/payments$path") {
            signedIn(role)
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    @Test
    fun `finance reads and never changes, support sees nothing, and the network must be named`() =
        testApplication {
            application { harness.install(this) }
            for (path in listOf("/settings", "/preview", "/partners/acme/check", "/partner-kyc/$user")) {
                assertEquals(HttpStatusCode.OK, read("$path?network=TESTNET").status, path)
                assertEquals(HttpStatusCode.Forbidden, read("$path?network=TESTNET", StaffRole.SUPPORT).status, path)
                val noNetwork = read(path)
                assertEquals(HttpStatusCode.BadRequest, noNetwork.status, path)
                assertTrue("\"field\":\"network\"" in noNetwork.bodyAsText())
            }
            for (role in listOf(StaffRole.FINANCE, StaffRole.SUPPORT)) {
                assertEquals(HttpStatusCode.Forbidden, put(SETTINGS, OPEN, role).status)
                assertEquals(HttpStatusCode.Forbidden, put("/preview/$user?network=TESTNET", GRANT, role).status)
            }
            assertTrue(payments.updates.isEmpty() && payments.people.isEmpty())
            assertEquals(
                setOf("user.partner_kyc_read"),
                harness.audit.entries
                    .map { it.action }
                    .toSet(),
            )
        }

    @Test
    fun `where a person stands with a partner's check is read as it was stored, and the look is audited`() =
        testApplication {
            application { harness.install(this) }
            val path = "/partner-kyc/$user?network=TESTNET"
            assertTrue(""""network":"TESTNET","partners":[]""" in read(path).bodyAsText())
            val at = FakePaymentsAdmin.AT
            val asked = OpsPartnerKyc("acme", null, at, "acme-v1", at, null)
            val passed = asked.copy(partner = "zeta", state = "PASSED", passedAt = at)
            payments.standings += listOf(asked, passed).map { Triple(user, Network.TESTNET, it) }
            val body = read(path).bodyAsText()
            val times = """"agreedAt":"$at","consentVersion":"acme-v1","checkedAt":"$at""""
            assertTrue("""{"partner":"acme","state":null,$times,"passedAt":null}""" in body, body)
            assertTrue("""{"partner":"zeta","state":"PASSED",$times,"passedAt":"$at"}""" in body, body)
            assertTrue(""""partners":[]""" in read("/partner-kyc/$user?network=MAINNET").bodyAsText())

            val line = harness.audit.entries.first()
            assertEquals("user" to user.toString(), line.targetType to line.targetId)
            assertEquals("TESTNET", line.detail)
            val looks = harness.audit.entries.size
            assertEquals(HttpStatusCode.NotFound, read("/partner-kyc/${UserId.new()}?network=TESTNET").status)
            assertEquals(HttpStatusCode.BadRequest, read("/partner-kyc/nobody?network=TESTNET").status)
            assertEquals(looks, harness.audit.entries.size)
        }

    @Test
    fun `a change of settings needs a reason, is audited with what changed, and a clash comes through`() =
        testApplication {
            application { harness.install(this) }
            assertTrue(
                """"offRampState":"OFF","offRampPartners":[],"ordersAllowed":0,""" +
                    """"offered":[{"name":"acme","available":true}],""" +
                    """"version":0""" in read("/settings?network=TESTNET").bodyAsText(),
            )
            val noReason = put(SETTINGS, OPEN.replace("first look", " "))
            assertTrue("ops.reason_required" in noReason.bodyAsText())
            assertTrue(harness.audit.entries.isEmpty())

            val changed = put(SETTINGS, OPEN)
            assertEquals(HttpStatusCode.OK, changed.status, changed.bodyAsText())
            assertTrue(""""offRampState":"PREVIEW","offRampPartners":["acme"]""" in changed.bodyAsText())
            val line = harness.audit.entries.single()
            assertEquals("payments_settings.update", line.action)
            assertEquals("payments_settings" to "TESTNET", line.targetType to line.targetId)
            assertEquals("first look", line.reason)
            assertEquals("v0→v1; offRampState OFF→PREVIEW; offRampPartners none→acme", line.detail)
            assertEquals(harness.ids.getValue(StaffRole.ADMIN), line.actorId)

            val allowed = put(SETTINGS, OPEN.replace(""""version":0""", """"version":1,"ordersAllowed":1"""))
            assertTrue(""""ordersAllowed":1""" in allowed.bodyAsText())
            assertEquals(
                "v1→v2; ordersAllowed 0→1",
                harness.audit.entries
                    .maxBy { it.id }
                    .detail,
            )

            val clash = put(SETTINGS, OPEN)
            assertEquals(HttpStatusCode.Conflict, clash.status)
            assertTrue("payments.settings_changed" in clash.bodyAsText())
            assertEquals(listOf(null, 1), payments.updates.map { it.ordersAllowed })
        }

    @Test
    fun `topping up has its own switch, and a page that doesn't know of it changes nothing of it`() =
        testApplication {
            application { harness.install(this) }
            val closed = read("/settings?network=TESTNET").bodyAsText()
            assertTrue(""""onRampState":"OFF","onRampPartners":[]""" in closed, closed)
            val both =
                OPEN.replace(
                    """"version":0""",
                    """"version":0,"onRampState":"on","onRampPartners":[" acme"],"onRampOrdersAllowed":2""",
                )
            val opened = """"onRampState":"ON","onRampPartners":["acme"],"onRampOrdersAllowed":2"""
            assertTrue(opened in put(SETTINGS, both).bodyAsText())
            assertEquals(
                "v0→v1; offRampState OFF→PREVIEW; offRampPartners none→acme; " +
                    "onRampState OFF→ON; onRampPartners none→acme; onRampOrdersAllowed 0→2",
                harness.audit.entries
                    .single()
                    .detail,
            )
            assertTrue(opened in put(SETTINGS, OPEN.replace(""""version":0""", """"version":1""")).bodyAsText())
            assertEquals(listOf("ON", null), payments.updates.map { it.onRampState })
        }

    @Test
    fun `the preview list changes with a reason for a person who exists, and is audited`() =
        testApplication {
            application { harness.install(this) }
            val path = "/preview/$user?network=TESTNET"
            assertTrue("ops.reason_required" in put(path, """{"enabled":true}""").bodyAsText())
            val nobody = put("/preview/${UserId.new()}?network=TESTNET", GRANT)
            assertEquals(HttpStatusCode.NotFound, nobody.status)
            assertTrue(payments.people.isEmpty() && harness.audit.entries.isEmpty())

            val granted = put(path, GRANT)
            assertEquals(HttpStatusCode.OK, granted.status, granted.bodyAsText())
            assertTrue("\"userId\":\"$user\"" in granted.bodyAsText())
            assertEquals(Network.TESTNET, payments.people.single().network)

            put(path, """{"enabled":false,"reason":"done testing"}""")
            assertTrue(payments.people.isEmpty())
            val lines = harness.audit.entries.sortedBy { it.id }
            assertEquals(listOf("grant TESTNET", "revoke TESTNET"), lines.map { it.detail })
            assertTrue(lines.all { it.action == "user.payments_preview_access" && it.targetId == user.toString() })
            assertTrue(lines.all { it.outcome == AuditOutcome.SUCCEEDED })
        }

    @Test
    fun `a check shows the partner's routes, whether its USDC is ours, and its limits`() =
        testApplication {
            application { harness.install(this) }
            val body = read("/partners/acme/check?network=MAINNET").bodyAsText()
            assertTrue(
                """"operator":"SAFARICOM","carrier":"mpesa","tokenAddress":"0xabc","contract":"DIFFERS",""" +
                    """"closed":"CONTRACT_DIFFERS"""" in body,
                body,
            )
            assertTrue(
                """"operator":null,"carrier":"new-code","tokenAddress":"0xabc","contract":"MATCHES",""" +
                    """"closed":"OPERATOR_UNKNOWN"""" in body,
                body,
            )
            assertTrue(
                """"limits":{"payMinMinor":"1000000","payMaxMinor":"500000000","receiveMinMinor":"10000",""" +
                    """"receiveMaxMinor":"6000000","receiveStepMinor":"100"}""" in body,
                body,
            )
            assertTrue(
                """"topUps":{"problem":null,"oneTimeCode":"POSSIBLE","routes":[{"blockchain":"BASE"""" in body,
                body,
            )
            assertTrue(
                """"limits":{"payMinMinor":"10000","payMaxMinor":"6000000","payStepMinor":"100",""" +
                    """"receiveMinMinor":"1000000","receiveMaxMinor":"500000000"}""" in body,
                body,
            )
            assertEquals(listOf("acme" to Network.MAINNET), payments.checks.toList())

            val unknown = read("/partners/nobody/check?network=MAINNET")
            assertEquals(HttpStatusCode.NotFound, unknown.status)
            assertTrue("payments.partner_unknown" in unknown.bodyAsText())
        }

    private companion object {
        const val SETTINGS = "/settings?network=TESTNET"
        const val OPEN =
            """{"offRampState":"preview","offRampPartners":["acme"],"version":0,"reason":"first look"}"""
        const val GRANT = """{"enabled":true,"reason":"staff tester"}"""
    }
}
