package com.circaso.ops

import com.circaso.integrations.api.Email
import com.circaso.integrations.api.EmailTemplate
import com.circaso.ops.domain.models.Approval
import com.circaso.ops.domain.models.ApprovalAction
import com.circaso.ops.domain.models.ApprovalState
import com.circaso.ops.domain.models.ApprovalStep
import com.circaso.ops.domain.models.ApprovalSubject
import com.circaso.ops.domain.models.Staff
import com.circaso.ops.domain.ports.ApprovalAlerts
import com.circaso.ops.domain.support.ApprovalNotifier
import com.circaso.ops.domain.support.OpsSettings
import com.circaso.ops.domain.support.StaffRoster
import com.circaso.shared.StaffRole
import com.circaso.shared.UserId
import com.circaso.shared.Uuid7
import kotlinx.coroutines.test.runTest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Who is told what, over the days a single ADMIN's request waits: `ops.approval-notices` at every minute of them. */
class ApprovalNotifierTest {
    private class TestClock(var now: Instant) : Clock() {
        override fun instant() = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId) = this
    }

    private object NoAlerts : ApprovalAlerts {
        override fun waitsForItsRequester(approval: Approval) = Unit

        override fun notApplied(approval: Approval, error: String) = Unit

        override fun adminsNotTold(approval: Approval, error: String) = Unit

        override fun ownerNotTold(approval: Approval, error: String) = Unit
    }

    private val asked = Instant.parse("2027-01-04T07:00:41.123456Z")
    private val clock = TestClock(asked)
    private val settings = OpsSettings()
    private val staff = MemoryStaff()
    private val approvals = MemoryApprovals(staff)
    private val accounts = FakeAccounts()
    private val mail = FakeMail()
    private val notifier =
        ApprovalNotifier(
            approvals,
            StaffRoster(staff, settings),
            accounts,
            FakeRampAdmin(),
            mail,
            settings,
            NoAlerts,
            clock,
        )
    private val owner = UserId.new()
    private val asks = admin("asks@circaso.com")
    private val request =
        Approval(
            id = Uuid7.generate(asked),
            subject = ApprovalSubject(ApprovalAction.RESET_USER_VERIFICATION, owner.toString(), "LIVE", asked),
            requested = ApprovalStep(asks.id, asks.email, asked, "why"),
            waitsUntil = asked.plus(settings.untoldWait),
            expiresAt = asked.plus(settings.untoldWait).plus(settings.soleAdminWindow),
            state = ApprovalState.OPEN,
            decided = null,
            appliedAt = null,
            errorCode = null,
        )
    private val row get() = approvals.rows.getValue(request.id)

    init {
        approvals.rows[request.id] = request
        accounts.emails[owner] = OWNER
    }

    private fun admin(email: String) =
        Staff(Uuid7.generate(), email, StaffRole.ADMIN, true, "config", asked, asked).also { staff.rows[it.id] = it }

    /** The job at every minute, up to [after] the request. */
    private suspend fun runUntil(after: Duration) {
        while (clock.now <= asked.plus(after)) {
            approvals.untold(clock.now, 10).forEach { notifier.tell(it) }
            clock.now = clock.now.plusSeconds(60)
        }
    }

    private fun sentTo(address: String) = mail.sent.filter { it.to == address }.map { it.email }

    /** Every "not before" that anybody was sent. */
    private fun announced(): List<Instant> =
        mail.sent.mapNotNull { (_, email, _) ->
            when (email) {
                is Email.ResetRequestedAdmin -> read(email.confirmableFrom)
                is Email.ResetRequestedOwner -> read(email.confirmableFrom)
                else -> null
            }
        }

    private fun read(words: String): Instant = LocalDateTime.parse(words, WORDS).atZone(NAIROBI).toInstant()

    private fun assertNothingPromisedTooLate() {
        val first = assertNotNull(row.waitsUntil)
        assertTrue(announced().isNotEmpty())
        for (time in announced()) assertTrue(time <= first, "$time was announced, and it can happen from $first")
    }

    @Test
    fun `an owner first told on day six isn't promised a day that is too late`() =
        runTest {
            mail.unset += EmailTemplate.RESET_REQUESTED_ADMIN
            mail.failing += OWNER
            runUntil(Duration.ofDays(6))
            mail.failing.clear()
            runUntil(Duration.ofDays(8))
            assertEquals(request.waitsUntil, row.waitsUntil)
            assertEquals(1, sentTo(OWNER).size)
            assertNothingPromisedTooLate()
        }

    @Test
    fun `admins told on day six learn when it can happen, and that doesn't move it`() =
        runTest {
            mail.unset += EmailTemplate.RESET_REQUESTED_ADMIN
            runUntil(Duration.ofDays(6))
            mail.unset.clear()
            runUntil(Duration.ofDays(6).plusHours(2))
            assertEquals(request.waitsUntil, row.waitsUntil)
            assertEquals(request.expiresAt, row.expiresAt)
            assertNotNull(row.notices.adminsToldAt, "only recorded")
            assertEquals(1, sentTo(asks.email).size)
            assertNothingPromisedTooLate()
        }

    @Test
    fun `no time is ever announced too late, whenever the emails start to go out`() =
        runTest {
            for (hours in 0L..190L step 5) {
                val one = ApprovalNotifierTest()
                one.mail.failing += listOf(one.asks.email, OWNER)
                one.runUntil(Duration.ofHours(hours))
                one.mail.failing.clear()
                one.runUntil(Duration.ofDays(8).minusMinutes(5))
                assertTrue(assertNotNull(one.row.waitsUntil) <= one.request.waitsUntil, "never longer than 7 days")
                one.assertNothingPromisedTooLate()
            }
        }

    @Test
    fun `one address that never works doesn't bring the others an email every hour`() =
        runTest {
            val other = admin("other@circaso.com")
            val broken = admin("broken@circaso.com")
            mail.failing += broken.email
            runUntil(Duration.ofDays(8))
            assertNull(row.notices.adminsToldAt)
            assertEquals(request.waitsUntil, row.waitsUntil)
            for (admin in listOf(asks, other)) {
                assertTrue(sentTo(admin.email).size in 1..2, "${sentTo(admin.email).size} to ${admin.email}")
                val last = sentTo(admin.email).last() as Email.ResetRequestedAdmin
                assertEquals(row.waitsUntil?.epochSecond?.div(60), read(last.confirmableFrom).epochSecond / 60)
            }
            assertEquals(1, sentTo(OWNER).size)
            assertNothingPromisedTooLate()
        }

    @Test
    fun `who was told too early a time is told the real one once the last admin is reached`() =
        runTest {
            val late = admin("late@circaso.com")
            mail.failing += late.email
            runUntil(Duration.ofDays(1))
            mail.failing.clear()
            runUntil(Duration.ofDays(8))
            val told = assertNotNull(row.notices.adminsToldAt)
            assertTrue(assertNotNull(row.waitsUntil) >= told.plus(settings.soleAdminWait))
            assertEquals(1, sentTo(late.email).size)
            assertEquals(2, sentTo(asks.email).size)
            assertEquals(sentTo(late.email).last(), sentTo(asks.email).last(), "the same times")
            assertNothingPromisedTooLate()
        }

    @Test
    fun `the admin who asks isn't kept waiting by a slow email service, and the job sends the rest`() =
        runTest {
            val others = List(4) { admin("admin$it@circaso.com") }
            mail.pause = Duration.ofSeconds(4)
            val answered = notifier.tellBriefly(request)
            assertEquals(settings.noticeLimit.toMillis(), testScheduler.currentTime)
            assertNull(answered.notices.adminsToldAt)
            assertEquals(2, mail.sent.size)

            mail.pause = Duration.ZERO
            runUntil(Duration.ofHours(1))
            assertNotNull(row.notices.adminsToldAt)
            for (admin in others + asks) assertEquals(1, sentTo(admin.email).size)
            assertEquals(1, sentTo(OWNER).size)
        }

    private companion object {
        const val OWNER = "owner@example.com"
        val NAIROBI: ZoneId = ZoneId.of("Africa/Nairobi")
        val WORDS: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm 'EAT'", Locale.ENGLISH)
    }
}
