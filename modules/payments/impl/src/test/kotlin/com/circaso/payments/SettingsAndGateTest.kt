package com.circaso.payments

import com.circaso.payments.api.OpsOfferedPartner
import com.circaso.payments.api.OpsPaymentSettingsUpdate
import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.OffRampState
import com.circaso.payments.domain.models.OnRampChange
import com.circaso.payments.domain.models.OnRampState
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.PreviewAccess
import com.circaso.payments.domain.ports.UsdcContracts
import com.circaso.payments.domain.support.PartnerReads
import com.circaso.payments.domain.support.PaymentGate
import com.circaso.payments.domain.support.RouteContracts
import com.circaso.payments.domain.support.SettingsBook
import com.circaso.payments.domain.usecases.CheckPartner
import com.circaso.payments.domain.usecases.GetSettings
import com.circaso.payments.domain.usecases.ListPreviewAccess
import com.circaso.payments.domain.usecases.SetPreviewAccess
import com.circaso.payments.domain.usecases.UpdateSettings
import com.circaso.payments.presentation.api.PaymentsAdminImpl
import com.circaso.payments.presentation.services.PaymentsAdminService
import com.circaso.shared.Network
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import com.circaso.shared.getOrNull
import kotlinx.coroutines.test.runTest
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The switch (decision 2026-12-31): off until staff open it, and off whenever nobody can say otherwise. */
class SettingsAndGateTest {
    private val clock = MovableClock()
    private val rows = MemorySettings()
    private val alerts = RecordingAlerts()
    private val preview = MemoryPreview()
    private val acme = FakePaymentPartner(setOf(Network.TESTNET)).also { it.topUps = FakeTopUps() }
    private val partners = FakePartners("acme" to acme)
    private val wordings = topUpWordingsFor("acme" to true)
    private val book = SettingsBook(rows, alerts, clock)
    private val gate = PaymentGate(book, preview)
    private val get = GetSettings(rows, book, partners)
    private val update = UpdateSettings(rows, book, partners, wordings, clock)
    private val user = UserId.new()

    private suspend fun set(state: OffRampState, names: List<String> = listOf("acme")) =
        update(book.of(Network.TESTNET).copy(offRampState = state, offRampPartners = names), null, "staff")

    private fun assertClosed(result: Resource<*>) =
        assertEquals(PaymentsError.Unavailable, assertIs<Resource.Error>(result).error)

    @Test
    fun `each network starts off with no partner, seeded once`() =
        runTest {
            for (network in Network.entries) {
                val settings = book.of(network)
                assertEquals(OffRampState.OFF, settings.offRampState)
                assertTrue(settings.offRampPartners.isEmpty())
                assertClosed(gate.open(user, network))
            }
            assertEquals(Network.entries.toSet(), rows.rows.keys.toSet())
        }

    @Test
    fun `off refuses all, preview takes the list, on takes everybody, and one network says nothing of the other`() =
        runTest {
            preview.grant(PreviewAccess(user, Network.TESTNET, "staff", clock.now))
            assertClosed(gate.open(user, Network.TESTNET))

            set(OffRampState.PREVIEW)
            assertNotNull(gate.open(user, Network.TESTNET).getOrNull())
            assertClosed(gate.open(UserId.new(), Network.TESTNET))
            assertClosed(gate.open(user, Network.MAINNET))

            set(OffRampState.ON)
            assertNotNull(gate.open(UserId.new(), Network.TESTNET).getOrNull())
        }

    @Test
    fun `an unreadable table is off, and one that was read keeps its last word`() =
        runTest {
            rows.isBroken = true
            assertClosed(gate.open(user, Network.TESTNET))
            assertTrue(alerts.lines.single().startsWith("stuck settings"))

            rows.isBroken = false
            set(OffRampState.ON)
            assertNotNull(gate.open(user, Network.TESTNET).getOrNull())
            rows.isBroken = true
            clock.pass(Duration.ofMinutes(5))
            assertNotNull(gate.open(user, Network.TESTNET).getOrNull())
        }

    @Test
    fun `the table is read at most every ten seconds, and a change elsewhere is seen after that`() =
        runTest {
            book.of(Network.TESTNET)
            val before = rows.loads
            book.of(Network.TESTNET)
            assertEquals(before, rows.loads)

            rows.rows[Network.TESTNET] = book.of(Network.TESTNET).copy(offRampState = OffRampState.ON)
            assertEquals(OffRampState.OFF, book.of(Network.TESTNET).offRampState)
            clock.pass(Duration.ofSeconds(10))
            assertEquals(OffRampState.ON, book.of(Network.TESTNET).offRampState)
        }

    @Test
    fun `a saved change is answered even when the database goes away right after it`() =
        runTest {
            val service =
                PaymentsAdminService(
                    get,
                    update,
                    ListPreviewAccess(preview),
                    SetPreviewAccess(preview, clock),
                    CheckPartner(partners, PartnerReads(alerts, clock), RouteContracts(NoContracts)),
                )
            val version = book.of(Network.TESTNET).version
            rows.breaksAfterUpdate = true
            val asked = OpsPaymentSettingsUpdate(Network.TESTNET, "PREVIEW", listOf("acme"), version)
            val change =
                PaymentsAdminImpl(
                    service,
                    PartnerKycHarness().service,
                    clock,
                ).updateSettings(asked, UUID.randomUUID()).getOrNull()
            assertTrue(rows.isBroken)
            assertEquals("OFF" to "PREVIEW", change?.let { it.before.offRampState to it.after.offRampState })
            assertEquals(listOf(OpsOfferedPartner("acme", true)), change?.after?.offered)
        }

    private object NoContracts : UsdcContracts {
        override fun contractOn(network: Network, blockchain: String): String? = null
    }

    @Test
    fun `turning payments off is accepted whatever its partners are, and turning them on again checks them`() =
        runTest {
            set(OffRampState.ON)
            // The server was started again without the partner that staff had chosen.
            rows.rows[Network.TESTNET] = rows.rows.getValue(Network.TESTNET).copy(offRampPartners = listOf("gone"))
            clock.pass(Duration.ofSeconds(10))
            for (names in listOf(listOf("gone"), listOf("gone", "gone"), emptyList())) {
                assertEquals(OffRampState.OFF, set(OffRampState.OFF, names).getOrNull()?.after?.offRampState)
                assertClosed(gate.open(user, Network.TESTNET))
            }
            for (state in listOf(OffRampState.PREVIEW, OffRampState.ON)) {
                val refused = assertIs<Resource.Error>(set(state, listOf("gone")))
                assertIs<PaymentsError.SettingsInvalid>(refused.error)
            }
        }

    @Test
    fun `how many top-ups staff allow is within reason, and left out stays as it is`() =
        runTest {
            set(OffRampState.ON)

            suspend fun allow(orders: Int?) =
                update(rows.rows.getValue(Network.TESTNET), null, "staff", OnRampChange(null, null, orders))

            assertEquals(3, allow(3).getOrNull()?.after?.onRampOrdersAllowed)
            assertEquals(3, allow(null).getOrNull()?.after?.onRampOrdersAllowed)
            for (odd in listOf(-1, 1_000_001)) {
                assertIs<PaymentsError.SettingsInvalid>(assertIs<Resource.Error>(allow(odd)).error)
            }
        }

    private suspend fun setOnRamp(
        state: OnRampState?,
        names: List<String>? = listOf("acme"),
        now: PaymentSettings = rows.rows.getValue(Network.TESTNET),
    ) = update(now, null, "staff", OnRampChange(state, names))

    @Test
    fun `topping up has its own switch and the same preview list, and cashing out says nothing of it`() =
        runTest {
            preview.grant(PreviewAccess(user, Network.TESTNET, "staff", clock.now))
            set(OffRampState.ON)
            assertClosed(gate.openOnRamp(user, Network.TESTNET))

            setOnRamp(OnRampState.PREVIEW)
            val open = assertNotNull(gate.openOnRamp(user, Network.TESTNET).getOrNull())
            assertEquals(OnRampState.PREVIEW to listOf("acme"), open.onRampState to open.onRampPartners)
            assertClosed(gate.openOnRamp(UserId.new(), Network.TESTNET))
            assertClosed(gate.openOnRamp(user, Network.MAINNET))

            setOnRamp(OnRampState.ON, names = null)
            assertNotNull(gate.openOnRamp(UserId.new(), Network.TESTNET).getOrNull())
            set(OffRampState.OFF)
            val kept = assertNotNull(gate.openOnRamp(UserId.new(), Network.TESTNET).getOrNull(), "left out, left as is")
            assertEquals(listOf("acme"), kept.onRampPartners)
        }

    @Test
    fun `either way out can be stopped while the other one's partner is gone, and neither opens with it`() =
        runTest {
            set(OffRampState.ON)
            setOnRamp(OnRampState.ON)
            rows.rows[Network.TESTNET] =
                rows.rows.getValue(Network.TESTNET).copy(
                    offRampPartners = listOf("gone"),
                    onRampPartners = listOf("gone"),
                )
            clock.pass(Duration.ofSeconds(10))
            val stopped = setOnRamp(OnRampState.OFF, listOf("gone")).getOrNull()?.after
            assertEquals(OnRampState.OFF to OffRampState.ON, stopped?.let { it.onRampState to it.offRampState })
            rows.rows[Network.TESTNET] = rows.rows.getValue(Network.TESTNET).copy(onRampState = OnRampState.ON)
            assertEquals(OffRampState.OFF, set(OffRampState.OFF, listOf("gone")).getOrNull()?.after?.offRampState)

            setOnRamp(OnRampState.OFF, null)
            for (names in listOf(listOf("gone"), null, listOf("acme", "acme"))) {
                val refused = assertIs<Resource.Error>(setOnRamp(OnRampState.PREVIEW, names)).error
                assertTrue("onRampPartners" in assertIs<PaymentsError.SettingsInvalid>(refused).message)
            }
        }

    @Test
    fun `settings name only partners this server offers, each once, and a stale version is refused`() =
        runTest {
            for (names in listOf(listOf("nobody"), listOf("acme", "acme"), listOf(""))) {
                assertIs<PaymentsError.SettingsInvalid>(assertIs<Resource.Error>(set(OffRampState.ON, names)).error)
            }
            val read = book.of(Network.TESTNET)
            val change = update(read.copy(offRampPartners = listOf("acme")), null, "staff").getOrNull()
            assertEquals(0L to 1L, change?.let { it.before.version to it.after.version })
            val clash = assertIs<Resource.Error>(update(read.copy(offRampState = OffRampState.ON), null, "other"))
            assertEquals(PaymentsError.SettingsChanged, clash.error)

            val offered = get(Network.MAINNET).getOrNull()?.offered?.single()
            assertEquals("acme" to false, offered?.let { it.name to it.isAvailable })
        }
}
