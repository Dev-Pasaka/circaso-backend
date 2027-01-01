package com.circaso.ops

import com.circaso.ops.domain.models.AuditOutcome
import com.circaso.ops.domain.models.Staff
import com.circaso.ramp.api.OpsHoldCause
import com.circaso.ramp.api.OpsOtherAccount
import com.circaso.ramp.api.OpsPersonHold
import com.circaso.shared.StaffRole
import com.circaso.shared.UserId
import com.circaso.shared.Uuid7
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An admin looks at why a verified person is held back from a payment partner, and clears it. */
class PersonHoldRoutesTest {
    private val harness = OpsHarness()
    private val ramp = harness.ramp
    private val at = Instant.parse("2027-01-01T08:00:00Z")
    private val founder = OpsHarness.BOOTSTRAP

    private fun colleague(
        role: StaffRole = StaffRole.ADMIN,
        active: Boolean = true,
        changedDaysAgo: Long = 30,
    ): Staff {
        val changed = Instant.now().minus(Duration.ofDays(changedDaysAgo))
        val joined = Instant.now().minus(Duration.ofDays(60))
        return Staff(Uuid7.generate(), "second@circaso.com", role, active, "config", joined, changed).also {
            harness.staff.rows[it.id] = it
        }
    }

    private fun held(
        person: UserId,
        type: String = "MERCHANT",
        other: UUID = Uuid7.generate(),
        obstacle: String? = null,
    ) {
        val account = OpsOtherAccount(type, other, isRecovery = false, at, isBlocked = false, isSuspended = true)
        val cause = OpsHoldCause("DUPLICATE", "SELFIE", true, false, account)
        ramp.holds[person] =
            OpsPersonHold(person, true, "seen_elsewhere", "v1", at, at, listOf(cause), obstacle, null)
    }

    private suspend fun ApplicationTestBuilder.read(person: UserId, by: String = founder): HttpResponse =
        client.get("/v1/ops/ramp/users/$person/person-hold") { header(OpsHarness.STAFF_HEADER, by) }

    private suspend fun ApplicationTestBuilder.clear(
        person: UserId,
        by: String = founder,
        version: String = "v1",
        reason: String = "The same man in both checks",
    ): HttpResponse =
        client.post("/v1/ops/ramp/users/$person/person-hold/clear") {
            header(OpsHarness.STAFF_HEADER, by)
            header("Idempotency-Key", "key-1")
            contentType(ContentType.Application.Json)
            setBody("""{"version":"$version","reason":"$reason"}""")
        }

    private fun lines(action: String) = harness.audit.entries.filter { it.action == action }

    @Test
    fun `an admin sees why, in kinds and our own ids, and clears it with a reason, both audited`() =
        testApplication {
            application { harness.install(this) }
            val person = harness.accounts.add()
            val merchant = ramp.add().value
            held(person, other = merchant)

            val body = read(person).bodyAsText()
            val cause =
                """{"kind":"DUPLICATE","check":"SELFIE","clearable":true,"hidden":false,"other":{"type":"MERCHANT",""" +
                    """"id":"$merchant","recovery":false,"verifiedAt":"$at","blocked":false,"suspended":true}}"""
            assertTrue(cause in body, body)
            assertTrue("\"held\":true" in body && "\"ownAccount\":false,\"objection\":null" in body, body)
            assertEquals("seen_elsewhere", lines("user.ramp_person_hold_read").single().detail)

            assertEquals(HttpStatusCode.BadRequest, clear(person, reason = "").status)
            val stale = clear(person, version = "v0")
            assertTrue("ramp.person_hold_changed" in stale.bodyAsText())
            assertTrue(ramp.cleared.isEmpty())

            val done = clear(person)
            assertEquals(HttpStatusCode.OK, done.status, done.bodyAsText())
            assertTrue("\"held\":false" in done.bodyAsText())
            val line = lines("user.ramp_person_hold_clear").last()
            assertEquals(person.toString() to AuditOutcome.SUCCEEDED, line.targetId to line.outcome)
            assertEquals("The same man in both checks", line.reason)
            assertEquals("cleared DUPLICATE SELFIE MERCHANT $merchant", line.detail)
        }

    @Test
    fun `only an admin looks or clears, and only for somebody there is`() =
        testApplication {
            application { harness.install(this) }
            val person = harness.accounts.add()
            held(person)
            for (role in listOf(StaffRole.FINANCE, StaffRole.SUPPORT)) {
                val other = colleague(role)
                assertEquals(HttpStatusCode.Forbidden, read(person, other.email).status)
                assertEquals(HttpStatusCode.Forbidden, clear(person, other.email).status)
                harness.staff.rows.clear()
            }
            assertEquals(HttpStatusCode.NotFound, read(UserId.new()).status)
            assertEquals(HttpStatusCode.NotFound, clear(UserId.new()).status)
            assertTrue(harness.audit.entries.isEmpty())
        }

    @Test
    fun `what the ramp refuses is refused, and kept in the audit log`() =
        testApplication {
            application { harness.install(this) }
            val person = harness.accounts.add()
            held(person, obstacle = "ramp.person_not_clearable")
            assertTrue("\"objection\":\"ramp.person_not_clearable\"" in read(person).bodyAsText())
            assertEquals(HttpStatusCode.Conflict, clear(person).status)
            val line = lines("user.ramp_person_hold_clear").single()
            assertEquals(AuditOutcome.FAILED to "ramp.person_not_clearable", line.outcome to line.errorCode)
        }

    @Test
    fun `nobody clears their own account, on either side of the match, while there is another admin`() =
        testApplication {
            application { harness.install(this) }
            val mine = harness.accounts.add().also { harness.accounts.emails[it] = "Founder@circaso.com" }
            val person = harness.accounts.add()
            val shop = ramp.add()
            ramp.merchants.computeIfPresent(shop) { _, it -> it.copy(email = founder) }
            colleague(changedDaysAgo = 1)

            held(mine)
            val body = read(mine).bodyAsText()
            assertTrue("\"ownAccount\":true,\"objection\":\"ops.own_account\"" in body, body)
            assertTrue("ops.own_account" in clear(mine).bodyAsText())
            held(person, "USER", mine.value)
            assertTrue("ops.own_account" in clear(person).bodyAsText())
            held(person, "MERCHANT", shop.value)
            assertTrue("ops.own_account" in clear(person).bodyAsText())
            assertTrue(ramp.cleared.isEmpty())
            assertTrue(lines("user.ramp_person_hold_clear").all { it.errorCode == "ops.own_account" })

            held(mine)
            assertEquals(HttpStatusCode.OK, clear(mine, "second@circaso.com").status)
        }

    @Test
    fun `the only admin may, and the audit line says it was their own`() =
        testApplication {
            application { harness.install(this) }
            val mine = harness.accounts.add().also { harness.accounts.emails[it] = founder }
            val merchant = Uuid7.generate()
            held(mine, other = merchant)
            colleague(StaffRole.SUPPORT)

            assertTrue("\"ownAccount\":true,\"objection\":null" in read(mine).bodyAsText())
            assertEquals(HttpStatusCode.OK, clear(mine).status)
            val line = lines("user.ramp_person_hold_clear").single()
            assertEquals(
                "OWN ACCOUNT, by the only admin: cleared DUPLICATE SELFIE MERCHANT $merchant",
                line.detail,
            )
        }

    @Test
    fun `removing a colleague doesn't make somebody the only admin for a week`() =
        testApplication {
            application { harness.install(this) }
            val mine = harness.accounts.add().also { harness.accounts.emails[it] = founder }
            held(mine)
            colleague(active = false, changedDaysAgo = 2)
            assertTrue("ops.admins_changed_recently" in clear(mine).bodyAsText())
            assertFalse(ramp.cleared.isNotEmpty())
            colleague(active = false, changedDaysAgo = 8)
            harness.staff.rows.values
                .removeIf { it.updatedAt.isAfter(Instant.now().minus(Duration.ofDays(3))) }
            assertEquals(HttpStatusCode.OK, clear(mine).status)
        }
}
