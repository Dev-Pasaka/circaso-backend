package com.circaso.ops

import com.circaso.messaging.api.ChatId
import com.circaso.messaging.api.OpsGroup
import com.circaso.ops.domain.models.Permission
import com.circaso.shared.StaffRole
import com.circaso.shared.UserId
import com.circaso.shared.Uuid7
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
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
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Every staff route, called as every role (decision 2026-11-08): a role the [Permission] table doesn't allow is
 * refused with 403 `ops.role_forbidden` before anything is read; a role it allows gets through to the route. This is
 * the server-side gate; the portal's menu only mirrors it.
 */
class RolesTest {
    private val harness = OpsHarness()
    private val user = harness.accounts.add()
    private val ticket = harness.desk.open(user)
    private val chat = ChatId(Uuid7.generate())
    private val transfer = Uuid7.generate()
    private val otherStaff = Uuid7.generate()
    private val droppedCall = harness.calls.dropped(user, UserId.new())
    private val log = harness.logs.add(user)
    private val feeDestination = Uuid7.generate()
    private val merchant = harness.ramp.add()
    private val paymentOrder = harness.paymentOrders.add("FUNDED", 0).orderId
    private val topUpOrder = harness.topUpOrders.add("PAID", 0).orderId

    init {
        harness.groups.groups[chat] = OpsGroup(chat, 3, user, EPOCH)
    }

    private data class Call(
        val method: String,
        val path: String,
        val permission: Permission,
        val body: String? = null,
    )

    private val calls =
        listOf(
            Call("GET", "/v1/ops/me", Permission.USERS_READ),
            Call("GET", "/v1/ops/dashboard", Permission.DASHBOARD_USERS),
            Call("GET", "/v1/ops/users?q=", Permission.USERS_READ),
            Call("GET", "/v1/ops/users/$user", Permission.USERS_READ),
            Call("GET", "/v1/ops/users/$user/groups", Permission.USERS_READ),
            Call("GET", "/v1/ops/users/$user/devices", Permission.USERS_DEVICES),
            Call("GET", "/v1/ops/users/$user/tickets", Permission.USERS_TICKETS),
            Call("GET", "/v1/ops/users/$user/wallets", Permission.USERS_MONEY),
            Call("GET", "/v1/ops/users/$user/transfers", Permission.USERS_MONEY),
            Call("POST", "/v1/ops/users/$user/suspend", Permission.USERS_SUSPEND, """{"reason":"fraud report"}"""),
            Call("POST", "/v1/ops/users/$user/unsuspend", Permission.USERS_SUSPEND, """{"reason":"cleared"}"""),
            Call(
                "POST",
                "/v1/ops/users/$user/network-access",
                Permission.USERS_NETWORK,
                """{"network":"TESTNET","enabled":true,"reason":"pilot tester"}""",
            ),
            Call("GET", "/v1/ops/wallet/networks", Permission.WALLET_SETTINGS),
            Call(
                "PUT",
                "/v1/ops/wallet/networks/MAINNET",
                Permission.WALLET_SETTINGS,
                """{"state":"OFF","defaultChain":"BASE","chains":[{"blockchain":"BASE","assets":""" +
                    """[{"symbol":"USDC","tokenAddress":null,"decimals":6,"usd":true}]}],"reason":"first settings"}""",
            ),
            Call("GET", "/v1/ops/transactions?network=MAINNET", Permission.TRANSACTIONS_READ),
            Call("GET", "/v1/ops/finance?network=TESTNET", Permission.FINANCE_READ),
            Call("GET", "/v1/ops/transactions", Permission.TRANSACTIONS_READ),
            Call("GET", "/v1/ops/transactions/$transfer", Permission.TRANSACTIONS_READ),
            Call("GET", "/v1/ops/finance", Permission.FINANCE_READ),
            Call("GET", "/v1/ops/ai-usage", Permission.AI_USAGE_READ),
            Call("GET", "/v1/ops/groups", Permission.GROUPS_READ),
            Call("GET", "/v1/ops/groups/${chat.value}", Permission.GROUPS_READ),
            Call("GET", "/v1/ops/users/$user/calls", Permission.CALLS_READ),
            Call("GET", "/v1/ops/calls/$droppedCall", Permission.CALLS_READ),
            Call("GET", "/v1/ops/diagnostics?userId=$user", Permission.DIAGNOSTICS_READ),
            Call("GET", "/v1/ops/diagnostics/${log.logId}", Permission.DIAGNOSTICS_READ),
            Call("GET", "/v1/ops/tickets", Permission.TICKETS_READ),
            Call("GET", "/v1/ops/tickets/$ticket", Permission.TICKETS_READ),
            Call("POST", "/v1/ops/tickets/$ticket/replies", Permission.TICKETS_WRITE, """{"body":"On it."}"""),
            Call("POST", "/v1/ops/tickets/$ticket/notes", Permission.TICKETS_WRITE, """{"body":"Checked Circle."}"""),
            Call("POST", "/v1/ops/tickets/$ticket/assign", Permission.TICKETS_WRITE, """{"staffId":null}"""),
            Call("POST", "/v1/ops/tickets/$ticket/status", Permission.TICKETS_WRITE, """{"status":"RESOLVED"}"""),
            Call("GET", "/v1/ops/staff", Permission.STAFF_MANAGE),
            Call("POST", "/v1/ops/staff", Permission.STAFF_MANAGE, """{"email":"new@circaso.com","role":"SUPPORT"}"""),
            Call("PATCH", "/v1/ops/staff/$otherStaff", Permission.STAFF_MANAGE, """{"active":false}"""),
            Call("GET", "/v1/ops/audit", Permission.AUDIT_READ),
            Call("GET", "/v1/ops/support-accounts", Permission.SUPPORT_ACCOUNTS_MANAGE),
            Call("GET", "/v1/ops/fees/rules", Permission.FEES_READ),
            Call("GET", "/v1/ops/fees/bounds", Permission.FEES_READ),
            Call("GET", "/v1/ops/limits/rules", Permission.FEES_READ),
            Call("POST", "/v1/ops/fees/rules", Permission.FEES_MANAGE, NEW_FEE_RULE),
            Call("POST", "/v1/ops/fees/rules/$FEE_RULE/versions", Permission.FEES_MANAGE, FEE_CHANGE),
            Call("POST", "/v1/ops/fees/rules/$FEE_RULE/end", Permission.FEES_MANAGE, RULE_END),
            Call(
                "PATCH",
                "/v1/ops/fees/bounds",
                Permission.FEES_MANAGE,
                """{"minRateBps":0,"maxRateBps":250,"reason":"Q4 review"}""",
            ),
            Call("POST", "/v1/ops/limits/rules", Permission.FEES_MANAGE, NEW_LIMIT_RULE),
            Call("POST", "/v1/ops/limits/rules/$LIMIT_RULE/versions", Permission.FEES_MANAGE, LIMIT_CHANGE),
            Call("POST", "/v1/ops/limits/rules/$LIMIT_RULE/end", Permission.FEES_MANAGE, RULE_END),
            Call(
                "POST",
                "/v1/ops/support-accounts",
                Permission.SUPPORT_ACCOUNTS_MANAGE,
                """{"displayName":"Circaso","handle":"circaso"}""",
            ),
            Call("GET", "/v1/ops/fee-wallets?network=MAINNET", Permission.FEES_WALLET_READ),
            Call("GET", "/v1/ops/fee-wallets/destinations", Permission.FEES_WALLET_READ),
            Call("GET", "/v1/ops/fee-wallets/withdrawals?network=TESTNET", Permission.FEES_WALLET_READ),
            Call(
                "POST",
                "/v1/ops/fee-wallets/destinations",
                Permission.FEES_WITHDRAW,
                """{"network":"MAINNET","blockchain":"BASE","address":"0x00000000000000000000000000000000000000aa",""" +
                    """"label":"Treasury","reason":"Company treasury"}""",
            ),
            Call("DELETE", "/v1/ops/fee-wallets/destinations/$feeDestination", Permission.FEES_WITHDRAW),
            Call("GET", "/v1/ops/email-templates", Permission.EMAIL_TEMPLATES_READ),
            Call(
                "PUT",
                "/v1/ops/email-templates/WELCOME",
                Permission.EMAIL_TEMPLATES_MANAGE,
                """{"providerTemplateId":"tpl_welcome","reason":"published in Resend"}""",
            ),
            Call("GET", "/v1/ops/payments/settings?network=TESTNET", Permission.PAYMENTS_READ),
            Call("GET", "/v1/ops/payments/preview?network=TESTNET", Permission.PAYMENTS_READ),
            Call("GET", "/v1/ops/payments/partners/acme/check?network=TESTNET", Permission.PAYMENTS_READ),
            Call("GET", "/v1/ops/payments/partner-kyc/$user?network=TESTNET", Permission.PAYMENTS_READ),
            Call("GET", "/v1/ops/payments/orders?network=TESTNET", Permission.PAYMENTS_READ),
            Call("GET", "/v1/ops/payments/orders/$paymentOrder", Permission.PAYMENTS_READ),
            Call("POST", "/v1/ops/payments/orders/$paymentOrder/check", Permission.PAYMENTS_MANAGE),
            Call("GET", "/v1/ops/payments/top-ups?network=TESTNET", Permission.PAYMENTS_READ),
            Call("GET", "/v1/ops/payments/top-ups/$topUpOrder", Permission.PAYMENTS_READ),
            Call("POST", "/v1/ops/payments/top-ups/$topUpOrder/check", Permission.PAYMENTS_MANAGE),
            Call(
                "PUT",
                "/v1/ops/payments/settings?network=TESTNET",
                Permission.PAYMENTS_MANAGE,
                """{"offRampState":"PREVIEW","offRampPartners":["acme"],"version":0,"reason":"first look"}""",
            ),
            Call(
                "PUT",
                "/v1/ops/payments/preview/$user?network=TESTNET",
                Permission.PAYMENTS_MANAGE,
                """{"enabled":true,"reason":"staff tester"}""",
            ),
            Call("GET", "/v1/ops/ramp/merchants", Permission.RAMP_READ),
            Call("GET", "/v1/ops/ramp/settings?network=TESTNET", Permission.RAMP_READ),
            Call("GET", "/v1/ops/ramp/preview-access?network=TESTNET", Permission.RAMP_READ),
            Call("GET", "/v1/ops/ramp/orders?state=REVIEW", Permission.RAMP_READ),
            Call("GET", "/v1/ops/ramp/overview?network=TESTNET", Permission.RAMP_READ),
            Call("GET", "/v1/ops/ramp/merchants/$merchant/summary?network=TESTNET", Permission.RAMP_READ),
            Call("GET", "/v1/ops/ramp/merchants/$merchant/orders?network=TESTNET", Permission.RAMP_READ),
            Call("POST", "/v1/ops/ramp/merchants/$merchant/approve", Permission.RAMP_MANAGE, """{"reason":"vetted"}"""),
            Call("POST", "/v1/ops/ramp/merchants/$merchant/suspend", Permission.RAMP_MANAGE, """{"reason":"paused"}"""),
            Call("PUT", "/v1/ops/ramp/settings?network=TESTNET", Permission.RAMP_MANAGE, RAMP_SETTINGS),
            Call(
                "POST",
                "/v1/ops/ramp/preview-access",
                Permission.RAMP_MANAGE,
                """{"userId":"$user","network":"TESTNET","enabled":true,"reason":"staff tester"}""",
            ),
            Call(
                "POST",
                "/v1/ops/fee-wallets/withdrawals",
                Permission.FEES_WITHDRAW,
                """{"network":"MAINNET","blockchain":"BASE","asset":"USDC","amountMinor":"1000000",""" +
                    """"destinationId":"$feeDestination","reason":"Monthly sweep"}""",
            ),
        )

    private suspend fun ApplicationTestBuilder.send(call: Call, role: StaffRole?): HttpResponse {
        val build: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
            role?.let { header(OpsHarness.ROLE_HEADER, it.name) }
            header("Idempotency-Key", "roles-test")
            call.body?.let {
                contentType(ContentType.Application.Json)
                setBody(it)
            }
        }
        return when (call.method) {
            "GET" -> client.get(call.path, build)
            "POST" -> client.post(call.path, build)
            "PUT" -> client.put(call.path, build)
            "DELETE" -> client.delete(call.path, build)
            else -> client.patch(call.path, build)
        }
    }

    @Test
    fun `each role is refused exactly what the permission table doesn't give it`() =
        testApplication {
            application { harness.install(this) }

            for (call in calls) {
                for (role in StaffRole.entries) {
                    val response = send(call, role)
                    if (call.permission.allows(role)) {
                        assertNotEquals(
                            HttpStatusCode.Forbidden,
                            response.status,
                            "$role should reach ${call.method} ${call.path}: ${response.bodyAsText()}",
                        )
                    } else {
                        assertEquals(
                            HttpStatusCode.Forbidden,
                            response.status,
                            "$role must not reach ${call.method} ${call.path}",
                        )
                        assertTrue(response.bodyAsText().contains("ops.role_forbidden"))
                    }
                }
            }
        }

    @Test
    fun `nobody signed in is refused every route with ops sign_in_required`() =
        testApplication {
            application { harness.install(this) }

            for (call in calls) {
                val response = send(call, role = null)
                assertEquals(HttpStatusCode.Unauthorized, response.status, "${call.method} ${call.path}")
                assertTrue(response.bodyAsText().contains("ops.sign_in_required"))
            }
        }

    @Test
    fun `the table gives SUPPORT no money and FINANCE no people's devices, tickets or suspensions`() {
        val support = Permission.of(StaffRole.SUPPORT)
        val finance = Permission.of(StaffRole.FINANCE)

        assertTrue(
            support.none {
                it in
                    setOf(
                        Permission.USERS_MONEY,
                        Permission.TRANSACTIONS_READ,
                        Permission.FINANCE_READ,
                        Permission.AI_USAGE_READ,
                    )
            },
        )
        assertTrue(
            finance.none {
                it in
                    setOf(
                        Permission.USERS_DEVICES,
                        Permission.USERS_TICKETS,
                        Permission.USERS_SUSPEND,
                        Permission.TICKETS_READ,
                    )
            },
        )
        assertTrue(finance.none { it == Permission.STAFF_MANAGE || it == Permission.AUDIT_READ })
        assertEquals(Permission.entries.toSet(), Permission.of(StaffRole.ADMIN).toSet())
    }

    @Test
    fun `me lists the caller's permissions by their wire names`() =
        testApplication {
            application { harness.install(this) }
            val body = client.get("/v1/ops/me") { header(OpsHarness.ROLE_HEADER, "FINANCE") }.bodyAsText()

            assertTrue(body.contains("\"finance.read\""))
            assertTrue(!body.contains("\"tickets.read\""))
            assertTrue(body.contains("\"role\":\"FINANCE\""))
        }

    @Test
    fun `calls are read by SUPPORT and ADMIN, and me lists calls read for them`() =
        testApplication {
            application { harness.install(this) }
            assertEquals(setOf(StaffRole.ADMIN, StaffRole.SUPPORT), Permission.CALLS_READ.roles)
            for (role in listOf("SUPPORT", "ADMIN")) {
                val body = client.get("/v1/ops/me") { header(OpsHarness.ROLE_HEADER, role) }.bodyAsText()
                assertTrue(body.contains("\"calls.read\""), role)
            }
            val finance = client.get("/v1/ops/me") { header(OpsHarness.ROLE_HEADER, "FINANCE") }.bodyAsText()
            assertTrue(!finance.contains("\"calls.read\""))
        }

    @Test
    fun `fees are read by FINANCE and ADMIN and changed by ADMIN alone`() {
        assertEquals(setOf(StaffRole.ADMIN, StaffRole.FINANCE), Permission.FEES_READ.roles)
        assertEquals(setOf(StaffRole.ADMIN), Permission.FEES_MANAGE.roles)
    }

    @Suppress("unused")
    private val unusedUser: UserId = user

    private companion object {
        const val FEE_RULE = "0195f2f0-0000-7000-8000-000000000001"
        const val LIMIT_RULE = "0195f2f0-0000-7000-8000-000000000101"
        const val TERMS = """{"rateBps":75,"capBaseUsdMicros":10000000000,"gasShareMaxBps":2500,"gasMarginBps":2000}"""
        const val RAMP_SETTINGS =
            """{"state":"PREVIEW","chains":["BASE-SEPOLIA"],"orderMinMinor":"1000","orderMaxMinor":"500000",""" +
                """"dailyLimitMinor":"2000000","promptsPerHour":5,"feeBps":150,"merchantShareBps":7000,""" +
                """"feeSettleHourUtc":21,"quoteSeconds":60,"paymentWindowSeconds":120,"kycRequired":false,""" +
                """"callbackBaseUrl":"https://api.circaso.com","collectionsProvider":"payhero",""" +
                """"reason":"opening the testnet"}"""
        const val NEW_FEE_RULE =
            """{"scope":{"kind":"EXTERNAL","blockchain":"BASE"},"terms":$TERMS,"reason":"Base launch"}"""
        const val FEE_CHANGE = """{"baseVersion":1,"terms":$TERMS,"reason":"Q4 pricing"}"""
        const val RULE_END = """{"baseVersion":1,"reason":"Retired"}"""
        const val LIMIT_TERMS =
            """{"perPaymentMaxUsdMicros":1000000000,""" + """"dailyMaxUsdMicros":2000000000,"windowHours":24}"""
        const val NEW_LIMIT_RULE =
            """{"scope":{"ownerType":"GROUP","asset":"USDC"},"terms":$LIMIT_TERMS,"reason":"Groups"}"""
        const val LIMIT_CHANGE = """{"baseVersion":1,"terms":$LIMIT_TERMS,"reason":"KYC tier 1"}"""
    }
}
