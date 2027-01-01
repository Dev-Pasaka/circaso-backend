package com.circaso.payments

import com.circaso.infrastructure.api.Database
import com.circaso.infrastructure.testing.TestPostgres
import com.circaso.payments.data.repositories.PreviewAccessRepositoryImpl
import com.circaso.payments.data.repositories.SettingsRepositoryImpl
import com.circaso.payments.di.paymentsDatabaseSpec
import com.circaso.payments.domain.models.OffRampState
import com.circaso.payments.domain.models.OnRampChange
import com.circaso.payments.domain.models.OnRampState
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.models.PreviewAccess
import com.circaso.shared.Network
import com.circaso.shared.UserId
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Payments' settings and preview list on PostgreSQL, migrated by the module's own scripts. */
class SettingsDataTest {
    private val database: Database = TestPostgres.database(paymentsDatabaseSpec)
    private val settings = SettingsRepositoryImpl(database)
    private val preview = PreviewAccessRepositoryImpl(database)
    private val now: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)

    @BeforeTest
    fun clean() = runBlocking<Unit> { TestPostgres.truncate("payments") }

    @Test
    fun `a network is seeded once and changed only from the version it is at`() =
        runBlocking {
            assertTrue(settings.load().isEmpty(), "the migration opens nothing by itself")
            val closed = PaymentSettings.closed(Network.TESTNET, now)
            settings.seed(closed)
            settings.seed(closed.copy(offRampState = OffRampState.ON))
            assertEquals(closed, settings.load().values.single())

            val wanted = closed.copy(offRampState = OffRampState.PREVIEW, offRampPartners = listOf("b", "a"))
            val after = assertNotNull(settings.update(wanted, null, "staff", now))
            assertEquals(wanted.copy(version = 1, updatedBy = "staff"), after)
            assertEquals(after, settings.load()[Network.TESTNET])
            assertNull(settings.update(wanted, null, "other", now), "the version has moved on")
            assertNull(settings.update(wanted.copy(network = Network.MAINNET), null, "staff", now))
        }

    @Test
    fun `topping up changes only as asked, and starts off`() =
        runBlocking {
            settings.seed(PaymentSettings.closed(Network.TESTNET, now))
            val row = settings.load().getValue(Network.TESTNET)
            assertEquals(OnRampState.OFF to emptyList(), row.onRampState to row.onRampPartners)
            val change = OnRampChange(OnRampState.PREVIEW, listOf("b", "a"))
            val opened = assertNotNull(settings.update(row, null, "staff", now, change))
            assertEquals(OnRampState.PREVIEW to listOf("b", "a"), opened.onRampState to opened.onRampPartners)
            val closed = PaymentSettings.closed(Network.TESTNET, now).copy(version = 1)
            assertEquals(opened.copy(version = 2), settings.update(closed, null, "staff", now))
        }

    @Test
    fun `of two staff saving at once one is told the settings changed`() =
        runBlocking {
            val row = PaymentSettings.closed(Network.MAINNET, now)
            settings.seed(row)
            val saved = listOf("one", "two").map { by -> async { settings.update(row, null, by, now) } }.awaitAll()
            assertEquals(1, saved.count { it != null })
        }

    @Test
    fun `each order takes one allowance, never below none, and saving without a number leaves what is left`() =
        runBlocking {
            val row = PaymentSettings.closed(Network.TESTNET, now)
            settings.seed(row)
            assertFalse(settings.takeAllowance(Network.TESTNET), "nobody may start before staff allow it")
            val opened = assertNotNull(settings.update(row, 2, "staff", now))
            val taken = List(5) { async { settings.takeAllowance(Network.TESTNET) } }.awaitAll()
            assertEquals(2, taken.count { it })

            // Orders made since staff read the settings don't stand in the way of a stop.
            val stopped = settings.update(opened.copy(offRampState = OffRampState.OFF), null, "staff", now)
            assertEquals(0, stopped?.ordersAllowed)
        }

    @Test
    fun `top-ups have an allowance of their own, and taking one leaves cash-out's alone`() =
        runBlocking {
            settings.seed(PaymentSettings.closed(Network.TESTNET, now))
            val row = settings.load().getValue(Network.TESTNET)
            assertFalse(settings.takeOnRampAllowance(Network.TESTNET), "nobody may start before staff allow it")
            assertNotNull(settings.update(row, 1, "staff", now, OnRampChange(OnRampState.ON, listOf("a"), 2)))
            val taken = List(5) { async { settings.takeOnRampAllowance(Network.TESTNET) } }.awaitAll()
            assertEquals(2, taken.count { it })
            val left = settings.load().getValue(Network.TESTNET)
            assertEquals(1 to 0, left.ordersAllowed to left.onRampOrdersAllowed)
        }

    @Test
    fun `the preview list is per person and network, newest first`() =
        runBlocking {
            val (early, late) = List(2) { UserId.new() }
            assertTrue(preview.grant(PreviewAccess(early, Network.TESTNET, "staff", now.minusSeconds(60))))
            assertTrue(preview.grant(PreviewAccess(late, Network.TESTNET, null, now)))
            assertFalse(preview.grant(PreviewAccess(late, Network.TESTNET, "staff", now)))

            assertTrue(preview.has(early, Network.TESTNET))
            assertFalse(preview.has(early, Network.MAINNET))
            assertEquals(listOf(late, early), preview.list(Network.TESTNET, 10).map { it.userId })
            assertTrue(preview.revoke(early, Network.TESTNET))
            assertFalse(preview.revoke(early, Network.TESTNET))
            assertEquals(listOf(late), preview.list(Network.TESTNET, 10).map { it.userId })
        }
}
