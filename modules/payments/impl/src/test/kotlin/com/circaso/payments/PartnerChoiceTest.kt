package com.circaso.payments

import com.circaso.integrations.api.IntegrationError
import com.circaso.integrations.api.MobileOperator
import com.circaso.integrations.api.PartnerRefusal
import com.circaso.integrations.api.PaymentPartner
import com.circaso.integrations.api.PayoutAmount
import com.circaso.integrations.api.PayoutKind
import com.circaso.integrations.api.PayoutRoute
import com.circaso.payments.FakePaymentPartner.Companion.kes
import com.circaso.payments.FakePaymentPartner.Companion.limits
import com.circaso.payments.FakePaymentPartner.Companion.route
import com.circaso.payments.FakePaymentPartner.Companion.usdc
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.ContractMatch
import com.circaso.payments.domain.models.OffRampState
import com.circaso.payments.domain.models.PartnerPick
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.PayoutWay
import com.circaso.payments.domain.models.RouteClosure
import com.circaso.payments.domain.ports.UsdcContracts
import com.circaso.payments.domain.support.PartnerChoice
import com.circaso.payments.domain.support.PartnerReads
import com.circaso.payments.domain.support.RouteContracts
import com.circaso.payments.domain.support.SettingsBook
import com.circaso.payments.domain.usecases.CheckPartner
import com.circaso.shared.FiatAmount
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.getOrNull
import kotlinx.coroutines.test.runTest
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Who pays a payout: staff's order, our own USDC contract, and the partner's live limits and no others. */
class PartnerChoiceTest {
    private val clock = MovableClock()
    private val alerts = RecordingAlerts()
    private val rows = MemorySettings()
    private val first = FakePaymentPartner()
    private val second = FakePaymentPartner()
    private val partners = FakePartners("first" to first, "second" to second)
    private val held = mutableMapOf("BASE" to FakePaymentPartner.USDC, "SOLANA" to "SoLAddr")
    private val contracts =
        RouteContracts(
            object : UsdcContracts {
                override fun contractOn(network: Network, blockchain: String): String? = held[blockchain]
            },
        )
    private val reads = PartnerReads(alerts, clock)
    private val wordings = wordingsFor("first", "second")

    private suspend fun choose(
        amount: PayoutAmount = PayoutAmount.Receive(kes(100_000)),
        names: List<String> = listOf("first", "second"),
        network: Network = Network.TESTNET,
        way: PayoutWay = PayoutWay("BASE", PayoutKind.MOBILE_MONEY, MobileOperator.SAFARICOM),
    ): Resource<PartnerPick> {
        rows.rows[network] =
            PaymentSettings
                .closed(network, clock.now)
                .copy(offRampState = OffRampState.ON, offRampPartners = names)
        val choice = PartnerChoice(SettingsBook(rows, alerts, clock), partners, reads, contracts, alerts, wordings)
        return choice.forPayout(network, way, amount)
    }

    private fun assertNobody(result: Resource<*>) =
        assertEquals(PaymentsError.PartnerUnavailable, assertIs<Resource.Error>(result).error)

    private fun assertLimited(result: Resource<*>): PaymentsError.LimitExceeded =
        assertIs<PaymentsError.LimitExceeded>(assertIs<Resource.Error>(result).error)

    @AfterTest
    fun `choosing never posts`() {
        assertTrue(first.posts.isEmpty() && second.posts.isEmpty())
    }

    @Test
    fun `the first partner in staff's order is taken`() =
        runTest {
            assertEquals("first", choose().getOrNull()?.name)
            assertEquals("second", choose(names = listOf("second", "first")).getOrNull()?.name)
        }

    @Test
    fun `one that can't be read, has no such route or no fitting limits gives way to the next`() =
        runTest {
            first.routes = Resource.error(IntegrationError.Unavailable("first"))
            assertEquals("second", choose().getOrNull()?.name)
            first.routes = Resource.success(listOf(route(currency = "TZS"), route(countryIso = "TZ")))
            assertEquals("second", choose().getOrNull()?.name)
            clock.pass(PartnerReads.MAX_AGE)
            first.routes = Resource.success(listOf(route()))
            first.limits = Resource.success(limits(receiveMax = 50_000))
            assertEquals("second", choose().getOrNull()?.name)
        }

    @Test
    fun `nobody set, known or available here means unavailable`() =
        runTest {
            assertNobody(choose(names = emptyList()))
            assertNobody(choose(names = listOf("gone")))
            val testnetOnly: PaymentPartner = FakePaymentPartner(setOf(Network.TESTNET))
            assertTrue(!testnetOnly.isAvailable(Network.MAINNET))
            first.routes = Resource.success(emptyList())
            first.limits = Resource.error(IntegrationError.Unavailable("first"))
            assertNobody(choose(names = listOf("first")))
        }

    @Test
    fun `an amount outside the live limits or off their step is refused with those limits`() =
        runTest {
            second.limits = Resource.success(limits(receiveMax = 9_000_000))
            for (minor in listOf(0L, 9_900L, 100_050L, 10_000_000L)) {
                val error = assertLimited(choose(PayoutAmount.Receive(kes(minor))))
                assertEquals(kes(5_000_000), error.limits.receiveMax, "the first partner's")
                assertTrue("KES 100 to KES 50000" in error.message, error.message)
                assertEquals(
                    "must be 10000 to 5000000, a multiple of 100",
                    error.details
                        ?.fields
                        ?.single()
                        ?.problem,
                )
            }
            for (minor in listOf(10_000L, 5_000_000L)) {
                assertEquals("first", choose(PayoutAmount.Receive(kes(minor))).getOrNull()?.name)
            }
            assertEquals("second", choose(PayoutAmount.Receive(kes(8_000_000))).getOrNull()?.name)
        }

    @Test
    fun `USDC amounts are held to the coin's side of the limits`() =
        runTest {
            assertEquals("first", choose(PayoutAmount.Pay(usdc(400_000_000))).getOrNull()?.name)
            val error = assertLimited(choose(PayoutAmount.Pay(usdc(400_000_001))))
            assertTrue("1 USDC to 400 USDC" in error.message, error.message)
        }

    @Test
    fun `limits in another currency close the route instead of being compared`() =
        runTest {
            first.limits = Resource.success(limits().copy(receiveMax = FiatAmount(5_000_000, "TZS")))
            assertNobody(choose(names = listOf("first")))
        }

    @Test
    fun `a USDC contract that isn't ours closes the route and alerts, whatever else fits`() =
        runTest {
            first.routes = Resource.success(listOf(route(tokenAddress = "0x9999999999999999999999999999999999999999")))
            assertEquals("second", choose().getOrNull()?.name)
            assertEquals("contract first BASE DIFFERS", alerts.lines.single())
            assertTrue(first.reads.none { it.startsWith("limits") })

            held.remove("BASE")
            assertNobody(choose(names = listOf("second")))
            assertEquals("contract second BASE NOT_SET", alerts.lines.last())
        }

    @Test
    fun `of two operators the payee's own is taken, and never the other because an amount fits there`() =
        runTest {
            first.routes =
                Resource.success(listOf(route(operator = MobileOperator.AIRTEL), route(), route(operator = null)))
            first.limitsOf[MobileOperator.AIRTEL] = limits(receiveMax = 50_000)
            val airtel = PayoutWay("BASE", PayoutKind.MOBILE_MONEY, MobileOperator.AIRTEL)
            val only = listOf("first")
            assertEquals(MobileOperator.SAFARICOM, choose(names = only).getOrNull()?.route?.operator)
            val small = choose(PayoutAmount.Receive(kes(50_000)), only, way = airtel)
            assertEquals(MobileOperator.AIRTEL, small.getOrNull()?.route?.operator)

            val over = assertLimited(choose(PayoutAmount.Receive(kes(100_000)), only, way = airtel))
            assertEquals(kes(50_000), over.limits.receiveMax)
            first.routes = Resource.success(listOf(route(), route(operator = null)))
            clock.pass(PartnerReads.MAX_AGE)
            assertNobody(choose(names = only, way = airtel))
            assertTrue(alerts.lines.isEmpty())
        }

    @Test
    fun `of two chains the one the USDC is on is taken`() =
        runTest {
            held["POLYGON"] = "0x7777777777777777777777777777777777777777"
            first.routes = Resource.success(listOf(route("POLYGON", held.getValue("POLYGON")), route()))
            for (chain in listOf("BASE", "POLYGON")) {
                val way = PayoutWay(chain, PayoutKind.MOBILE_MONEY, MobileOperator.SAFARICOM)
                assertEquals(chain, choose(way = way).getOrNull()?.route?.blockchain)
            }
            val solana = PayoutWay("SOLANA", PayoutKind.MOBILE_MONEY, MobileOperator.SAFARICOM)
            assertNobody(choose(way = solana))
        }

    @Test
    fun `a partner that lists the same way twice is not guessed at`() =
        runTest {
            first.routes = Resource.success(listOf(route(), route().copy(carrier = "another-code")))
            assertNobody(choose())
            assertEquals("ambiguous first BASE SAFARICOM", alerts.lines.single())
            assertFailsWith<IllegalArgumentException> { PayoutWay("BASE", PayoutKind.MOBILE_MONEY, null) }
        }

    @Test
    fun `an ambiguous later partner doesn't hide that only the amount was in the way at an earlier one`() =
        runTest {
            first.limits = Resource.success(limits(receiveMax = 50_000))
            second.routes = Resource.success(listOf(route(), route().copy(carrier = "another-code")))
            assertEquals(kes(50_000), assertLimited(choose()).limits.receiveMax)
            assertEquals("ambiguous second BASE SAFARICOM", alerts.lines.single())
        }

    @Test
    fun `case matters in a contract address except on an EVM chain`() {
        val evm = route(tokenAddress = FakePaymentPartner.USDC.lowercase())
        assertEquals(ContractMatch.MATCHES, contracts.match(Network.MAINNET, evm))
        val solana = route("SOLANA", "soladdr")
        assertEquals(ContractMatch.DIFFERS, contracts.match(Network.MAINNET, solana))
        assertEquals(ContractMatch.MATCHES, contracts.match(Network.MAINNET, solana.copy(tokenAddress = "SoLAddr")))
    }

    @Test
    fun `routes and limits are asked for once a minute, and an old answer never stands in for a failed one`() =
        runTest {
            choose()
            choose()
            assertEquals(listOf("routes TESTNET", "limits TESTNET BASE"), first.reads.toList())

            clock.pass(Duration.ofSeconds(60))
            first.limits = Resource.error(IntegrationError.Unavailable("first"))
            assertNobody(choose(names = listOf("first")))
            choose(names = listOf("first"))
            assertEquals(3, first.reads.count { it.startsWith("limits") }, "a failure isn't kept")
        }

    @Test
    fun `a partner that refuses our keys raises an alert`() =
        runTest {
            first.routes = Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.CREDENTIALS))
            second.routes = Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.ACCESS_DENIED))
            assertNobody(choose())
            assertEquals(listOf("credentials first TESTNET", "denied second TESTNET"), alerts.lines.toList())
        }

    @Test
    fun `staff's check asks live, shows every route, and never posts`() =
        runTest {
            val check = CheckPartner(partners, reads, contracts)
            choose(names = listOf("first"))
            first.routes = Resource.success(listOf(route(), route("POLYGON")))
            val seen = check("first", Network.TESTNET).getOrNull()
            assertEquals(listOf(ContractMatch.MATCHES, ContractMatch.NOT_SET), seen?.routes?.map { it.contract })
            assertEquals(limits(), seen?.routes?.first()?.limits)

            first.limits = Resource.error(IntegrationError.PartnerRefused(PartnerRefusal.ROUTE_CLOSED_TO_US))
            val closed = check("first", Network.TESTNET).getOrNull()?.routes?.first()
            assertNull(closed?.limits)
            assertEquals("integrations.partner_refused:ROUTE_CLOSED_TO_US", closed?.problem)

            val unknown = assertIs<Resource.Error>(check("nobody", Network.TESTNET))
            assertEquals(PaymentsError.PartnerUnknown, unknown.error)
        }

    @Test
    fun `staff's check says which routes are closed and why`() =
        runTest {
            val foreign = "0x9999999999999999999999999999999999999999"
            assertEquals(
                listOf(
                    null,
                    RouteClosure.OPERATOR_UNKNOWN,
                    RouteClosure.CONTRACT_DIFFERS,
                    RouteClosure.CHAIN_NOT_USED,
                ),
                closures(route(), route(operator = null), route(tokenAddress = foreign), route("POLYGON")),
            )
            assertEquals(
                listOf(RouteClosure.NOT_USDC_TO_KES, RouteClosure.NOT_USDC_TO_KES, null),
                closures(route(currency = "TZS"), route(countryIso = "TZ"), route()),
            )
            // Another chain's or another currency's twin is no second way out; the very same one is.
            val twin = route().copy(carrier = "another-code")
            assertEquals(listOf(RouteClosure.LISTED_TWICE, RouteClosure.LISTED_TWICE), closures(route(), twin))
            first.limits = Resource.success(limits().copy(receiveMax = FiatAmount(5_000_000, "TZS")))
            assertEquals(listOf(RouteClosure.LIMITS_UNUSABLE), closures(route()))
            held.remove("BASE")
            assertEquals(listOf(RouteClosure.CONTRACT_NOT_SET), closures(route()))
        }

    /** Why each of [listed] is closed, by staff's check on mainnet, whose chain is `BASE`. */
    private suspend fun closures(vararg listed: PayoutRoute): List<RouteClosure?>? {
        first.routes = Resource.success(listed.toList())
        val checked = CheckPartner(partners, reads, contracts)("first", Network.MAINNET)
        return checked.getOrNull()?.routes?.map { it.closed }
    }

    @Test
    fun `a check of a partner without keys here asks nothing`() =
        runTest {
            val keyless = FakePaymentPartner(emptySet())
            val seen = CheckPartner(FakePartners("acme" to keyless), reads, contracts)("acme", Network.MAINNET)
            assertEquals(false, seen.getOrNull()?.isAvailable)
            assertTrue(keyless.reads.isEmpty())
        }
}
