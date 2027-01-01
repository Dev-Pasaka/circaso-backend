package com.circaso.ops.domain.support

import com.circaso.identity.api.AccountAdmin
import com.circaso.integrations.api.Email
import com.circaso.integrations.api.EmailGateway
import com.circaso.ops.domain.models.Approval
import com.circaso.ops.domain.models.ApprovalAction
import com.circaso.ops.domain.ports.ApprovalAlerts
import com.circaso.ops.domain.repositories.ApprovalRepository
import com.circaso.ramp.api.MerchantId
import com.circaso.ramp.api.RampAdmin
import com.circaso.shared.Resource
import com.circaso.shared.StaffRole
import com.circaso.shared.UserId
import kotlinx.coroutines.CancellationException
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

    /** The earliest confirmation the emails of this try give. */
    private fun announcement(approval: Approval, now: Instant): Instant {
        val waitsUntil = approval.waitsUntil ?: return approval.requested.at
        if (approval.notices.adminsToldAt != null || !waitsUntil.isAfter(now)) return waitsUntil
        val earliest = now.plus(settings.soleAdminWait)
        return approval.notices.announcedFrom?.takeUnless { it.isBefore(earliest) }
            ?: earliest.plus(settings.noticeSlack).truncatedTo(ChronoUnit.MINUTES)
    }

    /** To every active ADMIN, those too new to confirm and the requester included. */
    private suspend fun tellAdmins(approval: Approval): Approval? {
        val from = approval.notices.announcedFrom
        if (approval.notices.adminsToldAt != null || from == null) return null
        val isWaiting = approval.waitsUntil?.isAfter(clock.instant()) == true
        val announced =
            if (isWaiting) {
                approval.copy(waitsUntil = from, expiresAt = from.plus(settings.soleAdminWindow))
            } else {
                approval
            }
        val notice = Email.ResetRequestedAdmin(approval.requested.email, inWords(from), inWords(announced.expiresAt))
        val admins = roster.all(MAX_STAFF).filter { it.active && it.role == StaffRole.ADMIN }
        val failures =
            admins.mapNotNull { admin ->
                val key = "approval-${approval.id}-${admin.id}-${from.epochSecond}"
                (email.send(admin.email, notice, key) as? Resource.Error)?.error?.code
            }
        val at = clock.instant()
        val isTooLate = isWaiting && from.isBefore(at.plus(settings.soleAdminWait))
        if (failures.isEmpty() && !isTooLate) return approvals.adminsTold(announced, at)
        alerts.adminsNotTold(approval, failures.firstOrNull() ?: TOO_LATE)
        return null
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
