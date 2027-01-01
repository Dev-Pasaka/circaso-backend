package com.circaso.ops

import com.circaso.integrations.api.Email
import com.circaso.integrations.api.EmailTemplate
import com.circaso.ops.domain.models.ApprovalState
import com.circaso.ops.domain.models.AuditOutcome
import com.circaso.ops.domain.models.Staff
import com.circaso.ops.domain.support.StaffRoster
import com.circaso.ops.presentation.services.ApprovalService
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.api.OpsRampVerification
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
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Decisions that take two ADMINs (2027-01-01): the reset of an account that was verified before. */
class ApprovalsTest {
    private val harness = OpsHarness(env = emptyMap())
    private val ramp = harness.ramp
    private val rows = harness.approvals.rows
    private val at = Instant.parse("2026-11-22T12:00:00.123456Z")

    private val asks = member("first@circaso.com")
    private val confirms = member("second@circaso.com")

    private fun member(
        email: String,
        role: StaffRole = StaffRole.ADMIN,
        days: Long = 30,
    ): Staff {
        val since = Instant.now().minus(Duration.ofDays(days))
        return Staff(Uuid7.generate(), email, role, true, "config", since, since).also {
            harness.staff.rows[it.id] = it
        }
    }

    private fun verified() =
        OpsRampVerification(
            environment = "LIVE",
            status = "VERIFIED",
            reason = null,
            provider = "didit",
            attempts = 1,
            hasIdentity = true,
            startedAt = at,
            verifiedAt = at,
            updatedAt = at,
            canKeepOwner = false,
            resetNeedsApproval = true,
        )

    private suspend fun ApplicationTestBuilder.post(
        path: String,
        by: Staff,
        body: String = """{"reason":"Seen in the console, the same person"}""",
    ): HttpResponse =
        client.post("/v1/ops$path") {
            header(OpsHarness.STAFF_HEADER, by.email)
            header("Idempotency-Key", "key-1")
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private suspend fun ApplicationTestBuilder.list(by: Staff, query: String = ""): HttpResponse =
        client.get("/v1/ops/approvals$query") { header(OpsHarness.STAFF_HEADER, by.email) }

    private fun reset(updatedAt: String = "$at", reason: String = "The first reading was wrong") =
        """{"environment":"live","updatedAt":"$updatedAt","reason":"$reason"}"""

    private suspend fun ApplicationTestBuilder.request(
        user: UserId,
        by: Staff = asks,
        body: String = reset(),
    ): HttpResponse = post("/ramp/users/$user/verification/reset-request", by, body)

    private suspend fun HttpResponse.refusedWith(code: String, status: HttpStatusCode = HttpStatusCode.Conflict) {
        val body = bodyAsText()
        assertEquals(status, this.status, body)
        assertTrue("\"$code\"" in body, "$code in $body")
    }

    private suspend fun HttpResponse.state(): String {
        assertEquals(HttpStatusCode.OK, status, bodyAsText())
        return Regex("\"state\":\"([A-Z]+)\"").find(bodyAsText())!!.groupValues[1]
    }

    private fun lines(action: String) = harness.audit.entries.filter { it.action == action }

    private fun scenario(block: suspend ApplicationTestBuilder.(UserId) -> Unit) =
        testApplication {
            application { harness.install(this) }
            val user = harness.accounts.add()
            ramp.verifications[user] = listOf(verified())
            block(user)
        }

    @Test
    fun `one admin asks, nothing happens, another confirms, and the account is reset`() =
        scenario { user ->
            val alone = post("/ramp/users/$user/verification/reset", asks, reset())
            alone.refusedWith("ramp.verification_reset_needs_approval")

            val asked = request(user)
            assertEquals("OPEN", asked.state())
            assertTrue("\"isMine\":true,\"canConfirm\":false" in asked.bodyAsText())
            assertTrue("\"path\":\"SECOND_ADMIN\"" in asked.bodyAsText())
            assertTrue("\"targetUpdatedAt\":\"$at\"" in asked.bodyAsText(), "to the microsecond")
            assertTrue(ramp.resets.isEmpty() && user in ramp.verifications.keys, "nothing happened yet")
            val waiting = list(confirms).bodyAsText()
            assertTrue("\"isMine\":false,\"canConfirm\":true" in waiting, waiting)
            assertTrue(harness.waiting.isEmpty(), "somebody else decides")

            val id = rows.keys.single()
            assertEquals("APPLIED", post("/approvals/$id/confirm", confirms).state())

            assertTrue(user !in ramp.verifications.keys)
            assertTrue("\"approvals\":[]" in list(confirms).bodyAsText())
            assertTrue("\"state\":\"APPLIED\"" in list(confirms, "?state=all").bodyAsText())
            val request = lines("approval.request").single()
            assertEquals(asks.id to "The first reading was wrong", request.actorId to request.reason)
            assertEquals("user.ramp_verification_reset LIVE $user, SECOND_ADMIN", request.detail)
            assertEquals(confirms.id, lines("approval.confirm").single().actorId)
            val done = lines("user.ramp_verification_reset").last()
            assertEquals(user.toString() to confirms.id, done.targetId to done.actorId)
            assertEquals("reset LIVE: removed, approval $id", done.detail)
        }

    @Test
    fun `a merchant who was verified before is reset the same way`() =
        scenario {
            val merchant = ramp.add()
            ramp.merchantVerifications[merchant] = listOf(verified())
            val path = "/ramp/merchants/$merchant/verification"
            post("$path/reset", asks, reset()).refusedWith("ramp.verification_reset_needs_approval")
            assertEquals("OPEN", post("$path/reset-request", asks, reset()).state())
            assertEquals("APPLIED", post("/approvals/${rows.keys.single()}/confirm", confirms).state())
            assertTrue(merchant !in ramp.merchantVerifications.keys)
            assertEquals(merchant.toString(), lines("ramp_merchant.verification_reset").last().targetId)

            post("/ramp/merchants/${MerchantId.new()}/verification/reset-request", asks, reset())
                .refusedWith("ramp.merchant_not_found", HttpStatusCode.NotFound)
        }

    @Test
    fun `an account that was never verified is still reset by one admin, and can't be asked for`() =
        scenario { user ->
            ramp.verifications[user] =
                listOf(verified().copy(status = "DECLINED", verifiedAt = null, resetNeedsApproval = false))
            request(user).refusedWith("ramp.verification_approval_not_needed")
            assertTrue(rows.isEmpty())
            assertEquals(HttpStatusCode.OK, post("/ramp/users/$user/verification/reset", asks, reset()).status)
            assertTrue(user !in ramp.verifications.keys)
        }

    @Test
    fun `nobody confirms or refuses their own request, even under a second staff id`() =
        scenario { user ->
            request(user)
            val id = rows.keys.single()
            post("/approvals/$id/confirm", asks).refusedWith("ops.approval_other_admin_required")
            post("/approvals/$id/refuse", asks).refusedWith("ops.approval_own")
            harness.staff.rows.remove(asks.id)
            val sameEmail = member(asks.email)
            post("/approvals/$id/confirm", sameEmail).refusedWith("ops.approval_other_admin_required")
            assertEquals(ApprovalState.OPEN, rows.getValue(id).state)
            assertTrue(ramp.resets.isEmpty())
            assertEquals(2, lines("approval.confirm").count { it.outcome == AuditOutcome.FAILED })
        }

    /** The only eligible ADMIN is [asks]; nobody's row was touched lately. */
    private fun alone(block: suspend ApplicationTestBuilder.(UserId) -> Unit) =
        scenario { user ->
            harness.staff.rows.remove(confirms.id)
            block(user)
        }

    /** As if [by] more time had passed since the only request was made. */
    private fun waited(by: Duration) {
        val row = rows.values.single()
        rows[row.id] =
            row.copy(
                requested = row.requested.copy(at = row.requested.at.minus(by)),
                waitsUntil = row.waitsUntil?.minus(by),
                expiresAt = row.expiresAt.minus(by),
                notices = row.notices.copy(announcedFrom = row.notices.announcedFrom?.minus(by)),
            )
        harness.approvals.announced.replaceAll { _, from -> from.minus(by) }
    }

    @Test
    fun `a single admin asks, waits 48 hours, and confirms it themselves`() =
        alone { user ->
            member("finance@circaso.com", StaffRole.FINANCE)
            val asked = request(user)
            assertEquals("OPEN", asked.state())
            assertTrue("\"path\":\"WAIT\"" in asked.bodyAsText() && "\"canConfirm\":false" in asked.bodyAsText())
            val row = rows.values.single()
            val wait = Duration.between(row.requested.at, row.waitsUntil)
            assertTrue(wait >= Duration.ofHours(48) && wait < Duration.ofHours(48).plusMinutes(16), "$wait")
            assertEquals(Duration.ofHours(24), Duration.between(row.waitsUntil, row.expiresAt))
            assertTrue("\"confirmableFrom\":\"${row.waitsUntil}\"" in asked.bodyAsText())
            assertEquals(listOf(row.id), harness.waiting.toList(), "the people on call are told")
            assertEquals("user.ramp_verification_reset LIVE $user, WAIT", lines("approval.request").single().detail)

            post("/approvals/${row.id}/confirm", asks).refusedWith("ops.approval_too_early")
            waited(wait.minusMinutes(1))
            post("/approvals/${row.id}/confirm", asks).refusedWith("ops.approval_too_early")
            assertTrue(user in ramp.verifications.keys)
            waited(Duration.ofMinutes(1))
            assertTrue("\"canConfirm\":true" in list(asks).bodyAsText())
            assertEquals("APPLIED", post("/approvals/${row.id}/confirm", asks).state())
            assertTrue(user !in ramp.verifications.keys)
        }

    /** The time an email gives, as the emails write it. */
    private fun words(at: Instant?) =
        DateTimeFormatter
            .ofPattern("d MMM yyyy, HH:mm 'EAT'", Locale.ENGLISH)
            .format(at!!.atZone(ZoneId.of("Africa/Nairobi")))

    /** The next try of `ops.approval-notices`, as if its pause were over. */
    private suspend fun tryAgain() {
        harness.approvals.due.clear()
        harness.koin.get<ApprovalService>().tell()
    }

    @Test
    fun `the owner and every admin are told of a wait, and it runs from there`() =
        alone { user ->
            harness.accounts.emails[user] = "owner@example.com"
            member("new@circaso.com", days = 0)
            member("gone@circaso.com").also { harness.staff.rows[it.id] = it.copy(active = false) }
            member("finance@circaso.com", StaffRole.FINANCE)
            val asked = request(user).bodyAsText()

            val row = rows.values.single()
            assertEquals(row.waitsUntil, row.notices.announcedFrom)
            assertTrue(row.waitsUntil!! >= row.notices.adminsToldAt!!.plus(Duration.ofHours(48)))
            assertEquals(
                setOf("first@circaso.com", "new@circaso.com"),
                harness.mail.to(EmailTemplate.RESET_REQUESTED_ADMIN).toSet(),
            )
            assertEquals(
                Email.ResetRequestedAdmin(asks.email, words(row.waitsUntil), words(row.expiresAt)),
                harness.mail.sent
                    .first()
                    .email,
            )
            val owner = harness.mail.sent.single { it.to == "owner@example.com" }
            assertEquals(Email.ResetRequestedOwner(words(row.waitsUntil)), owner.email)
            assertTrue("\"adminsToldAt\":\"${row.notices.adminsToldAt}\"" in asked, asked)
            assertTrue("\"ownerToldAt\":\"${row.notices.ownerToldAt}\"" in asked, asked)
            assertTrue("example.com" !in asked && "example.com" !in "${harness.audit.entries}", "staff never see it")

            tryAgain()
            assertEquals(3, harness.mail.sent.size, "once")
        }

    @Test
    fun `with two admins nothing waits, and the owner reads that it can happen at any time`() =
        scenario {
            val merchant = ramp.add()
            ramp.merchantVerifications[merchant] = listOf(verified())
            harness.mail.failing += confirms.email
            post("/ramp/merchants/$merchant/verification/reset-request", asks, reset())
            val row = rows.values.single()
            val owner = harness.mail.sent.single { it.email == Email.ResetRequestedOwnerNow }
            assertEquals(ramp.merchants.getValue(merchant).email, owner.to)
            assertEquals(null, row.notices.adminsToldAt, "one of the two wasn't")
            assertEquals("APPLIED", post("/approvals/${row.id}/confirm", confirms).state(), "but nobody waits for it")
        }

    @Test
    fun `without a template for the admins the wait is seven days, and the owner is told all the same`() =
        alone { user ->
            harness.accounts.emails[user] = "owner@example.com"
            harness.mail.unset += EmailTemplate.RESET_REQUESTED_ADMIN
            assertTrue("\"adminsToldAt\":null" in request(user).bodyAsText())
            val row = rows.values.single()
            assertEquals(Duration.ofDays(7), Duration.between(row.requested.at, row.waitsUntil))
            val owner =
                harness.mail.sent
                    .single()
                    .email as Email.ResetRequestedOwner
            assertEquals(words(row.notices.announcedFrom), owner.confirmableFrom)
            assertTrue(row.notices.announcedFrom!! < row.waitsUntil, "still true: not before")
            assertEquals("admins", harness.untold.single().first)

            waited(Duration.ofDays(7).minusMinutes(1))
            post("/approvals/${row.id}/confirm", asks).refusedWith("ops.approval_too_early")
            waited(Duration.ofMinutes(1))
            assertEquals("APPLIED", post("/approvals/${row.id}/confirm", asks).state(), "never impossible for ever")
        }

    @Test
    fun `a wait starts when the last admin's email is taken, with a time that is still right`() =
        alone { user ->
            val new = member("new@circaso.com", days = 0)
            harness.mail.failing += new.email
            request(user)
            assertEquals(
                null,
                rows.values
                    .single()
                    .notices.adminsToldAt,
                "one missing is not everybody",
            )

            // A day later the time in the first emails no longer leaves 48 hours.
            waited(Duration.ofDays(1))
            val saidFirst =
                rows.values
                    .single()
                    .notices.announcedFrom
            harness.mail.failing.clear()
            tryAgain()
            val told = rows.values.single()
            assertTrue(told.waitsUntil!! >= told.notices.adminsToldAt!!.plus(Duration.ofHours(48)))
            assertTrue(told.waitsUntil!! > saidFirst, "later than anybody was told")
            assertEquals(2, harness.mail.sent.count { it.to == asks.email }, "told again, because the time changed")

            tryAgain()
            assertEquals(told.waitsUntil, rows.values.single().waitsUntil, "and it never moves again")
        }

    @Test
    fun `an owner who can't be told is no obstacle, and whoever confirms sees it`() =
        alone { user ->
            request(user)
            assertEquals(listOf("owner" to "no address"), harness.untold.toList())
            waited(Duration.ofHours(49))
            assertTrue("\"ownerToldAt\":null" in list(asks).bodyAsText())

            // Late, but told: by now it can happen at any time.
            harness.accounts.emails[user] = "owner@example.com"
            tryAgain()
            assertEquals(
                Email.ResetRequestedOwnerNow,
                harness.mail.sent
                    .last()
                    .email,
            )
            assertEquals("APPLIED", post("/approvals/${rows.keys.single()}/confirm", asks).state())
        }

    @Test
    fun `nobody is told of a request that is over`() =
        alone { user ->
            harness.mail.unset += EmailTemplate.entries
            request(user)
            post("/approvals/${rows.keys.single()}/withdraw", asks)
            harness.mail.unset.clear()
            tryAgain()
            assertTrue(harness.mail.sent.isEmpty())
        }

    @Test
    fun `a single admin's request ends 24 hours after the wait, and can be withdrawn before`() =
        alone { user ->
            request(user)
            assertEquals("WITHDRAWN", post("/approvals/${rows.keys.single()}/withdraw", asks).state())
            rows.clear()
            request(user)
            waited(Duration.ofHours(73))
            post("/approvals/${rows.keys.single()}/confirm", asks).refusedWith("ops.approval_closed")
            assertTrue(user in ramp.verifications.keys)
        }

    /** [this] as somebody who joined and was last changed that many days ago. */
    private fun Staff.lately(joined: Long, changed: Long = joined): Staff {
        val now = Instant.now()
        return copy(createdAt = now.minus(Duration.ofDays(joined)), updatedAt = now.minus(Duration.ofDays(changed)))
            .also { harness.staff.rows[id] = it }
    }

    @Test
    fun `an admin who becomes eligible during the wait must confirm, but not before the time that was said`() =
        alone { user ->
            val nearly = member("new@circaso.com", days = 6)
            val asked = request(user)
            assertTrue("\"path\":\"WAIT\"" in asked.bodyAsText(), "too new to count")
            val id = rows.keys.single()
            val expiresAt = rows.getValue(id).expiresAt
            nearly.lately(joined = 8)

            val early = list(nearly).bodyAsText()
            assertTrue("\"path\":\"SECOND_ADMIN\"" in early, early)
            assertTrue("\"confirmableFrom\":\"${rows.getValue(id).waitsUntil}\"" in early, early)
            assertTrue("\"expiresAt\":\"$expiresAt\"" in early, "neither time moves")
            assertTrue("\"cannotConfirmReason\":\"ops.approval_too_early\"" in early, early)
            post("/approvals/$id/confirm", nearly).refusedWith("ops.approval_too_early")

            waited(Duration.ofHours(50))
            post("/approvals/$id/confirm", asks).refusedWith("ops.approval_other_admin_required")
            assertTrue("\"canConfirm\":true,\"cannotConfirmReason\":null" in list(nearly).bodyAsText())
            assertEquals("APPLIED", post("/approvals/$id/confirm", nearly).state())
        }

    @Test
    fun `an admin removed during the wait still counts for seven days, and the list says why nobody can confirm`() =
        alone { user ->
            val other = member("new@circaso.com", days = 6)
            request(user)
            val id = rows.keys.single()
            waited(Duration.ofHours(50))
            other.copy(active = false).lately(joined = 30, changed = 0)
            post("/approvals/$id/confirm", asks).refusedWith("ops.admins_changed_recently")
            val seen = list(asks).bodyAsText()
            assertTrue("\"path\":\"WAIT\"" in seen, "there is no other admin to wait for: $seen")
            assertTrue("\"cannotConfirmReason\":\"ops.admins_changed_recently\"" in seen, seen)
        }

    @Test
    fun `somebody made an admin, or switched on again, today confirms nothing and blocks a new request`() =
        alone { user ->
            val colleague = member("colleague@circaso.com", StaffRole.SUPPORT, days = 300)
            val before =
                listOf("promoted" to colleague, "switched on again" to colleague.copy(role = StaffRole.ADMIN))
            for ((what, was) in before) {
                val now = was.copy(role = StaffRole.ADMIN, active = true).lately(joined = 300, changed = 0)
                request(user).refusedWith("ops.admins_changed_recently")
                request(user, by = now).refusedWith("ops.approver_not_eligible")
                assertTrue(rows.isEmpty(), what)

                was.copy(active = what == "promoted").lately(joined = 300)
                request(user)
                val id = rows.keys.single()
                waited(Duration.ofHours(50))
                now.lately(joined = 300, changed = 6)
                post("/approvals/$id/confirm", now).refusedWith("ops.approver_not_eligible")
                post("/approvals/$id/confirm", asks).refusedWith("ops.admins_changed_recently")
                now.lately(joined = 300, changed = 7)
                post("/approvals/$id/confirm", asks).refusedWith("ops.approval_other_admin_required")
                rows.clear()
            }
            assertTrue(ramp.resets.isEmpty())
        }

    @Test
    fun `whoever can't confirm is told why`() =
        scenario { user ->
            val new = member("new@circaso.com", days = 1)
            request(user)

            suspend fun reasonFor(who: Staff, query: String = ""): String? =
                Regex("\"cannotConfirmReason\":(null|\"([a-z._]+)\")")
                    .find(list(who, query).bodyAsText())!!
                    .groupValues[2]
                    .ifEmpty { null }
            assertEquals("ops.approval_other_admin_required", reasonFor(asks))
            assertEquals("ops.approver_not_eligible", reasonFor(new))
            assertEquals(null, reasonFor(confirms))
            asks.copy(active = false).lately(joined = 30, changed = 0)
            assertEquals("ops.approval_requester_gone", reasonFor(confirms))
            post("/approvals/${rows.keys.single()}/refuse", confirms)
            assertEquals("ops.approval_closed", reasonFor(confirms, "?state=ALL"))
        }

    @Test
    fun `removing or demoting the other admin doesn't make a shorter path`() =
        scenario { user ->
            val now = Instant.now()
            val changes =
                listOf(
                    confirms.copy(active = false, updatedAt = now),
                    confirms.copy(role = StaffRole.SUPPORT, updatedAt = now),
                    confirms.copy(role = StaffRole.SUPPORT, updatedAt = now.minus(Duration.ofDays(6))),
                )
            for (changed in changes) {
                harness.staff.rows[confirms.id] = changed
                request(user).refusedWith("ops.admins_changed_recently")
            }
            assertTrue(rows.isEmpty() && harness.waiting.isEmpty())

            // Asked for while there were two: it stays the other's, however long ago they went.
            harness.staff.rows[confirms.id] = confirms
            request(user)
            harness.staff.rows[confirms.id] = changes.last().copy(updatedAt = now.minus(Duration.ofDays(8)))
            post("/approvals/${rows.keys.single()}/confirm", asks).refusedWith("ops.approval_other_admin_required")
            post("/approvals/${rows.keys.single()}/withdraw", asks)
            assertTrue("\"path\":\"WAIT\"" in request(user).bodyAsText(), "after seven days they no longer count")
            assertTrue(ramp.resets.isEmpty())
        }

    @Test
    fun `a new admin can't confirm a single admin's request, but can refuse it`() =
        alone { user ->
            request(user)
            val id = rows.keys.single()
            val new = member("new@circaso.com", days = 0)
            post("/approvals/$id/confirm", new).refusedWith("ops.approver_not_eligible")
            assertEquals("REFUSED", post("/approvals/$id/refuse", new).state())
        }

    @Test
    fun `an account that moves during the wait isn't reset`() =
        alone { user ->
            request(user)
            waited(Duration.ofHours(49))
            ramp.verifications[user] = listOf(verified().copy(updatedAt = at.plusSeconds(1)))
            val answer = post("/approvals/${rows.keys.single()}/confirm", asks)
            assertEquals("FAILED", answer.state())
            assertTrue("ramp.verification_changed" in answer.bodyAsText() && user in ramp.verifications.keys)
        }

    @Test
    fun `an admin who joined within seven days neither asks nor confirms`() =
        scenario { user ->
            val new = member("new@circaso.com", days = 6)
            request(user, by = new).refusedWith("ops.approver_not_eligible")
            request(user)
            post("/approvals/${rows.keys.single()}/confirm", new).refusedWith("ops.approver_not_eligible")
            assertTrue(ramp.resets.isEmpty())
        }

    @Test
    fun `whoever asked must still be an active admin when it is confirmed`() =
        scenario { user ->
            request(user)
            val id = rows.keys.single()
            for (gone in listOf(asks.copy(active = false), asks.copy(role = StaffRole.SUPPORT))) {
                harness.staff.rows[asks.id] = gone
                post("/approvals/$id/confirm", confirms).refusedWith("ops.approval_requester_gone")
            }
            harness.staff.rows.remove(asks.id)
            post("/approvals/$id/confirm", confirms).refusedWith("ops.approval_requester_gone")
            assertEquals(ApprovalState.OPEN, rows.getValue(id).state)
            assertTrue(ramp.resets.isEmpty())
            assertEquals("REFUSED", post("/approvals/$id/refuse", confirms).state(), "and it can be cleared away")
        }

    @Test
    fun `an account that moved since it was read isn't asked for, nor reset`() =
        scenario { user ->
            request(user, body = reset(updatedAt = "2026-11-22T12:00:00Z")).refusedWith("ramp.verification_changed")
            request(user, body = reset(updatedAt = "yesterday"))
                .refusedWith("request.malformed", HttpStatusCode.BadRequest)
            request(user, body = reset(reason = "")).refusedWith("ops.reason_required", HttpStatusCode.BadRequest)
            assertTrue(rows.isEmpty())

            request(user)
            ramp.verifications[user] = listOf(verified().copy(updatedAt = at.plusSeconds(1)))
            val answer = post("/approvals/${rows.keys.single()}/confirm", confirms)
            assertEquals("FAILED", answer.state())
            assertTrue("\"errorCode\":\"ramp.verification_changed\"" in answer.bodyAsText())
            assertTrue(user in ramp.verifications.keys)
            assertEquals("OPEN", request(user, body = reset(updatedAt = "${at.plusSeconds(1)}")).state(), "ask again")
        }

    @Test
    fun `a held account is never reset, whoever agrees`() =
        scenario { user ->
            request(user)
            ramp.verifications[user] = listOf(verified().copy(canKeepOwner = true, resetNeedsApproval = false))
            val answer = post("/approvals/${rows.keys.single()}/confirm", confirms)
            assertEquals("FAILED", answer.state())
            assertTrue("ramp.verification_held" in answer.bodyAsText())
            request(user).refusedWith("ramp.verification_held")
        }

    @Test
    fun `a process that stops after the reset leaves it confirmed, and applying it again settles it`() =
        scenario { user ->
            request(user)
            val id = rows.keys.single()
            post("/approvals/$id/apply", confirms).refusedWith("ops.approval_not_confirmed")
            harness.approvals.crash = IllegalStateException("stopped")
            assertEquals("CONFIRMED", post("/approvals/$id/confirm", confirms).state())
            assertTrue(user !in ramp.verifications.keys, "it was done")
            harness.approvals.crash = null

            assertTrue("\"state\":\"CONFIRMED\"" in list(asks).bodyAsText(), "still waiting for somebody")
            post("/approvals/$id/confirm", confirms).refusedWith("ops.approval_closed")
            assertEquals("APPLIED", post("/approvals/$id/apply", asks).state())
            assertEquals("APPLIED", post("/approvals/$id/apply", asks).state(), "and stays so")
            assertEquals(
                "reset LIVE: nothing to remove, approval $id",
                lines("user.ramp_verification_reset").last().detail,
            )
        }

    @Test
    fun `a ramp that can't answer is asked again, while both who agreed are still admins`() =
        scenario { user ->
            request(user)
            val id = rows.keys.single()
            ramp.crash = IllegalStateException("no database")
            val answer = post("/approvals/$id/confirm", confirms)
            assertEquals("CONFIRMED", answer.state())
            assertTrue("\"errorCode\":\"internal.error\"" in answer.bodyAsText())
            assertEquals("CONFIRMED", post("/approvals/$id/apply", asks).state())
            ramp.crash = null

            harness.staff.rows[confirms.id] = confirms.copy(active = false)
            val over = post("/approvals/$id/apply", asks)
            assertEquals("FAILED", over.state())
            assertTrue("ops.approval_requester_gone" in over.bodyAsText())
            assertTrue(user in ramp.verifications.keys)
        }

    @Test
    fun `a request past its time can't be decided or applied, and makes room for the next`() =
        scenario { user ->
            request(user)
            val id = rows.keys.single()
            request(user, by = confirms).refusedWith("ops.approval_exists")
            rows[id] = rows.getValue(id).copy(expiresAt = Instant.now().minusSeconds(1))

            post("/approvals/$id/confirm", confirms).refusedWith("ops.approval_closed")
            post("/approvals/$id/withdraw", asks).refusedWith("ops.approval_closed")
            assertTrue("\"approvals\":[]" in list(asks).bodyAsText())
            assertTrue("\"state\":\"EXPIRED\"" in list(asks, "?state=ALL").bodyAsText())
            rows[id] = rows.getValue(id).copy(state = ApprovalState.CONFIRMED)
            post("/approvals/$id/apply", confirms).refusedWith("ops.approval_not_confirmed")
            assertEquals("OPEN", request(user, by = confirms).state())
            assertTrue(ramp.resets.isEmpty())
        }

    @Test
    fun `only the one who asked withdraws, with a reason, and a settled request stays settled`() =
        scenario { user ->
            request(user)
            val id = rows.keys.single()
            post("/approvals/$id/withdraw", confirms).refusedWith("ops.approval_not_yours")
            post("/approvals/$id/withdraw", asks, """{"reason":""}""")
                .refusedWith("ops.reason_required", HttpStatusCode.BadRequest)
            assertEquals("WITHDRAWN", post("/approvals/$id/withdraw", asks).state())
            post("/approvals/$id/confirm", confirms).refusedWith("ops.approval_closed")
            post("/approvals/$id/refuse", confirms).refusedWith("ops.approval_closed")
            post("/approvals/${Uuid7.generate()}/confirm", confirms)
                .refusedWith("ops.approval_not_found", HttpStatusCode.NotFound)
            assertTrue(ramp.resets.isEmpty())
        }

    @Test
    fun `an admin from the server's settings counts as one of the two`() {
        val founded = OpsHarness()
        testApplication {
            application { founded.install(this) }
            val user = founded.accounts.add()
            founded.ramp.verifications[user] = listOf(verified())
            founded.staff.rows[asks.id] = asks
            val founder = asks.copy(id = StaffRoster.idOf(OpsHarness.BOOTSTRAP), email = OpsHarness.BOOTSTRAP)
            assertEquals("OPEN", request(user).state())
            val id =
                founded.approvals.rows.keys
                    .single()
            assertEquals("APPLIED", post("/approvals/$id/confirm", founder).state())
        }
    }

    @Test
    fun `support and finance reach none of it`() =
        scenario { user ->
            request(user)
            val id = rows.keys.single()
            for (role in listOf(StaffRole.SUPPORT, StaffRole.FINANCE)) {
                val other = member("${role.name.lowercase()}@circaso.com", role)
                assertEquals(HttpStatusCode.Forbidden, list(other).status)
                assertEquals(HttpStatusCode.Forbidden, request(user, by = other).status)
                for (step in listOf("confirm", "apply", "refuse", "withdraw")) {
                    assertEquals(HttpStatusCode.Forbidden, post("/approvals/$id/$step", other).status, "$role $step")
                }
            }
            assertEquals(ApprovalState.OPEN, rows.getValue(id).state)
        }

    @Test
    fun `the list pages newest first`() =
        scenario {
            val users =
                List(3) {
                    harness.accounts.add().also { user ->
                        ramp.verifications[user] = listOf(verified())
                        request(user)
                    }
                }
            val first = list(confirms, "?limit=2").bodyAsText()
            assertTrue("${users[2]}" in first && "${users[1]}" in first && "${users[0]}" !in first, first)
            val cursor = Regex("\"nextCursor\":\"([^\"]+)\"").find(first)!!.groupValues[1]
            val second = list(confirms, "?limit=2&cursor=$cursor").bodyAsText()
            assertTrue("${users[0]}" in second && "\"nextCursor\":null" in second, second)
            assertEquals(HttpStatusCode.BadRequest, list(confirms, "?state=soon").status)
            assertEquals(HttpStatusCode.BadRequest, list(confirms, "?cursor=nonsense").status)
        }
}
