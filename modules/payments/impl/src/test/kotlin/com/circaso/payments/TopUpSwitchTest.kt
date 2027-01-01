package com.circaso.payments

import com.circaso.payments.domain.errors.PaymentsError
import com.circaso.payments.domain.models.OffRampState
import com.circaso.payments.domain.models.OnRampChange
import com.circaso.payments.domain.models.OnRampState
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.support.SettingsBook
import com.circaso.payments.domain.usecases.UpdateSettings
import com.circaso.shared.Network
import com.circaso.shared.Resource
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/** `ON` closes the merchants to everybody, so it takes a partner that can let people in (2027-01-01). */
class TopUpSwitchTest {
    private val clock = MovableClock()
    private val rows = MemorySettings()
    private val book = SettingsBook(rows, RecordingAlerts(), clock)
    private val partners =
        FakePartners(
            "ready" to takesTopUps(Network.TESTNET),
            "draft" to takesTopUps(Network.TESTNET),
            "cash-only" to FakePaymentPartner(setOf(Network.TESTNET)),
            "elsewhere" to takesTopUps(Network.MAINNET),
        )
    private val wordings =
        topUpWordingsFor("ready" to true, "draft" to false, "cash-only" to true, "elsewhere" to true)
    private val update = UpdateSettings(rows, book, partners, wordings, clock)

    private fun takesTopUps(network: Network) = FakePaymentPartner(setOf(network)).also { it.topUps = FakeTopUps() }

    private suspend fun now(): PaymentSettings {
        book.of(Network.TESTNET)
        return rows.rows.getValue(Network.TESTNET)
    }

    private suspend fun set(state: OnRampState?, names: List<String>?) =
        update(now(), null, "staff", OnRampChange(state, names))

    private suspend fun assertRefused(state: OnRampState?, names: List<String>?) {
        val before = now()
        val error = assertIs<Resource.Error>(set(state, names), "$state $names").error
        assertEquals(PaymentsError.TopUpWordingNotApproved, error, "$state $names")
        assertEquals(before, now(), "nothing was saved")
    }

    @Test
    fun `topping up isn't opened to everybody while none of its partners could let anybody in`() =
        runTest {
            for (names in listOf(emptyList(), listOf("draft"), listOf("cash-only"), listOf("elsewhere", "draft"))) {
                assertRefused(OnRampState.ON, names)
            }
        }

    @Test
    fun `one partner with approved words is enough, and an open switch isn't left without one`() =
        runTest {
            assertIs<Resource.Success<*>>(set(OnRampState.ON, listOf("draft", "ready")))
            assertRefused(null, listOf("draft"))
            assertRefused(null, emptyList())
            assertIs<Resource.Success<*>>(set(null, listOf("ready")))
        }

    @Test
    fun `the preview list may be shown words nobody approved, which opens them to nobody else`() =
        runTest {
            assertIs<Resource.Success<*>>(set(OnRampState.PREVIEW, listOf("draft")))
            assertRefused(OnRampState.ON, null)
        }

    @Test
    fun `words that lost their approval keep nobody from stopping either way`() =
        runTest {
            rows.rows[Network.TESTNET] =
                now().copy(
                    onRampState = OnRampState.ON,
                    onRampPartners = listOf("draft"),
                    offRampState = OffRampState.ON,
                    offRampPartners = listOf("ready"),
                )
            val closed = update(now().copy(offRampState = OffRampState.OFF), null, "staff")
            assertEquals(OffRampState.OFF, assertNotNull((closed as? Resource.Success)?.data).after.offRampState)
            assertIs<Resource.Success<*>>(set(OnRampState.OFF, null))
        }
}
