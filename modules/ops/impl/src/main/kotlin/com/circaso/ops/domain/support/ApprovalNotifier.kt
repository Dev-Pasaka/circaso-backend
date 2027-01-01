package com.circaso.ops.domain.support

import com.circaso.identity.api.AccountAdmin
import com.circaso.integrations.api.Email
import com.circaso.integrations.api.EmailGateway
import com.circaso.ops.domain.models.Approval
import com.circaso.ops.domain.models.ApprovalAction
import com.circaso.ops.domain.models.Staff
import com.circaso.ops.domain.ports.ApprovalAlerts
import com.circaso.ops.domain.repositories.ApprovalRepository
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.api.RampAdmin
import com.circaso.shared.Resource
import com.circaso.shared.StaffRole
import com.circaso.shared.UserId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Tells every ADMIN and the account's owner of a request, by email, after it is written (2027-01-01).
 *
 * The wait of a single ADMIN is worth something only when others hear of it, so its 48 hours count from when the email
 * service took every ADMIN's email. An email says the time before it is sent, though: it gives one a little later than
 * 48 hours from now ([OpsSettings.noticeSlack]), and that time holds when all of them were taken early enough.
 * Otherwise the next try says a later one, so whatever anybody was told before stays true as "not before".
 */
class ApprovalNotifier(
    private val approvals: ApprovalRepository,
    private val roster: StaffRoster,
    private val accounts: AccountAdmin,
    private val ramp: RampAdmin,
    private val email: EmailGateway,
    private val settings: OpsSettings,
    private val alerts: ApprovalAlerts,
    private val clock: Clock,
) {
    /**
     * [tell], for as long as the ADMIN who just asked can be kept waiting ([OpsSettings.noticeLimit]). The job sends
     * the rest: an email cut off here is sent again with the same key, so it arrives once.
     */
    suspend fun tellBriefly(approval: Approval): Approval =
        withTimeoutOrNull(settings.noticeLimit.toMillis()) { tell(approval) }
            ?: trying(approval, alerts::adminsNotTold) { approvals.find(approval.id) }
            ?: approval

    /** One try at whatever is missing, if it is due; the request as it stands after it. A failure never surfaces. */
    suspend fun tell(approval: Approval): Approval {
        val claimed = trying(approval, alerts::adminsNotTold) { claim(approval) } ?: return approval
        val told = trying(claimed, alerts::adminsNotTold) { tellAdmins(claimed) } ?: claimed
        return trying(told, alerts::ownerNotTold) { tellOwner(told) } ?: told
    }

    private suspend fun claim(approval: Approval): Approval? {
        val now = clock.instant()
        // Every minute at first, then as long again as it has been trying, an hour at most.
        val pause = Duration.between(approval.requested.at, now).coerceIn(RETRY_FIRST, RETRY_LAST)
        return approvals.claimNotices(approval.id, now, announcement(approval, now), now.plus(pause))
    }

    /**
     * The earliest confirmation the emails of this try give, which is never later than the real one: when 48 hours no
     * longer fit before the long wait is over, it is that wait's own end, and telling the ADMINs doesn't move it.
     */
    private fun announcement(approval: Approval, now: Instant): Instant {
        val waitsUntil = approval.waitsUntil ?: return approval.requested.at
        if (approval.notices.adminsToldAt != null || !waitsUntil.isAfter(now)) return waitsUntil
        val earliest = now.plus(settings.soleAdminWait)
        val next = earliest.plus(settings.noticeSlack).truncatedTo(ChronoUnit.MINUTES)
        return approval.notices.announcedFrom?.takeUnless { it.isBefore(earliest) } ?: minOf(next, waitsUntil)
    }

    /**
     * To every active ADMIN who hasn't had an email yet, those too new to confirm and the requester included. Nobody
     * gets a second one while somebody else can't be reached; see [correct] for the only one there can be.
     */
    private suspend fun tellAdmins(approval: Approval): Approval? {
        val from = approval.notices.announcedFrom
        if (approval.notices.adminsToldAt != null || from == null) return null
        val announced =
            if (approval.waitsUntil?.isAfter(clock.instant()) == true) {
                approval.copy(waitsUntil = from, expiresAt = from.plus(settings.soleAdminWindow))
            } else {
                approval
            }
        val told = approvals.adminsAnnounced(approval.id)
        val admins = roster.all(MAX_STAFF).filter { it.active && it.role == StaffRole.ADMIN }
        val missing = admins.filter { it.id !in told }
        val outdated = admins.filter { it.id in told && told[it.id] != from }
        // Late in the long wait the time no longer depends on who is reached.
        val isCertain = approval.waitsUntil == null || !from.isBefore(approval.waitsUntil)

        val failure = missing.mapNotNull { write(it, announced, from) }.firstOrNull()
        val at = clock.instant()
        val isTooLate = !isCertain && missing.isNotEmpty() && from.isBefore(at.plus(settings.soleAdminWait))
        if (failure != null || isTooLate) {
            alerts.adminsNotTold(approval, failure ?: TOO_LATE)
            if (isCertain) correct(outdated, announced, from)
            return null
        }
        return approvals.adminsTold(announced, at)?.also { correct(outdated, it, from) }
    }

    /**
     * The second and last email an ADMIN can get: theirs gave an earlier time than the one that now holds. That is no
     * reason to wait, as they heard of the request, so one that fails is only an alert.
     */
    private suspend fun correct(
        outdated: List<Staff>,
        approval: Approval,
        from: Instant,
    ) {
        val failure = outdated.mapNotNull { write(it, approval, from) }.firstOrNull() ?: return
        alerts.adminsNotTold(approval, failure)
    }

    /** The error code when the email service didn't take it. Each one it took is written down at once. */
    private suspend fun write(
        admin: Staff,
        approval: Approval,
        from: Instant,
    ): String? {
        val notice = Email.ResetRequestedAdmin(approval.requested.email, inWords(from), inWords(approval.expiresAt))
        val key = "approval-${approval.id}-${admin.id}-${from.epochSecond}"
        return when (val sent = email.send(admin.email, notice, key)) {
            is Resource.Success -> {
                approvals.adminAnnounced(approval.id, admin.id, from)
                null
            }

            is Resource.Error -> {
                sent.error.code
            }
        }
    }

    /** Never in anybody's way: whoever confirms sees that the owner wasn't told. */
    private suspend fun tellOwner(approval: Approval): Approval? {
        val from = approval.notices.announcedFrom
        if (approval.notices.ownerToldAt != null || from == null) return null
        val address = ownerAddress(approval)
        if (address == null) {
            alerts.ownerNotTold(approval, NO_ADDRESS)
            return null
        }
        val isWaiting = approval.waitsUntil != null && from.isAfter(clock.instant())
        val notice = if (isWaiting) Email.ResetRequestedOwner(inWords(from)) else Email.ResetRequestedOwnerNow
        return when (val sent = email.send(address, notice, "approval-${approval.id}-owner-${from.epochSecond}")) {
            is Resource.Success -> {
                approvals.ownerTold(approval.id, clock.instant())
            }

            is Resource.Error -> {
                alerts.ownerNotTold(approval, sent.error.code)
                null
            }
        }
    }

    private suspend fun ownerAddress(approval: Approval): String? {
        val target = approval.subject.targetId
        return when (approval.subject.action) {
            ApprovalAction.RESET_USER_VERIFICATION -> UserId.parse(target)?.let { accounts.signInEmail(it) }
            ApprovalAction.RESET_MERCHANT_VERIFICATION -> MerchantId.parse(target)?.let { ramp.merchantEmail(it) }
        }
    }

    /** The request is written: what goes wrong while telling people of it is an alert and another try, not an error. */
    private suspend fun trying(
        approval: Approval,
        alert: (Approval, String) -> Unit,
        step: suspend () -> Approval?,
    ): Approval? =
        try {
            step()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            alert(approval, e.javaClass.name)
            null
        }

    private fun inWords(at: Instant): String = WORDS.format(at.atZone(NAIROBI))

    private companion object {
        const val MAX_STAFF = 500
        const val NO_ADDRESS = "no address"
        const val TOO_LATE = "took too long"
        val RETRY_FIRST: Duration = Duration.ofMinutes(1)
        val RETRY_LAST: Duration = Duration.ofHours(1)
        val NAIROBI: ZoneId = ZoneId.of("Africa/Nairobi")
        val WORDS: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm 'EAT'", Locale.ENGLISH)
    }
}
