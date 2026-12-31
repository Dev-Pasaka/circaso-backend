package com.circaso.identity.domain.usecases

import com.circaso.identity.api.AccountStatus
import com.circaso.identity.api.SignedOut
import com.circaso.identity.domain.errors.IdentityError
import com.circaso.identity.domain.models.Device
import com.circaso.identity.domain.models.RefreshCommand
import com.circaso.identity.domain.models.RefreshedSession
import com.circaso.identity.domain.models.SecurityEvent
import com.circaso.identity.domain.models.SecurityEventType
import com.circaso.identity.domain.models.Session
import com.circaso.identity.domain.models.SessionStatus
import com.circaso.identity.domain.ports.IdentityCache
import com.circaso.identity.domain.ports.RefreshLog
import com.circaso.identity.domain.ports.Transactor
import com.circaso.identity.domain.repositories.AccountRepository
import com.circaso.identity.domain.repositories.Changes
import com.circaso.identity.domain.repositories.DeviceRepository
import com.circaso.identity.domain.repositories.IdentityStore
import com.circaso.identity.domain.repositories.SessionRepository
import com.circaso.identity.domain.support.DeviceProofs
import com.circaso.identity.domain.support.IssuedSession
import com.circaso.identity.domain.support.RefreshOutcome
import com.circaso.identity.domain.support.SessionOpener
import com.circaso.identity.domain.support.isLive
import com.circaso.shared.EventBus
import com.circaso.shared.Resource
import com.circaso.shared.envelope
import java.time.Duration
import java.time.Instant

/**
 * I7: a new token pair for a signed refresh request. The old refresh token dies; presenting an old one again
 * ends the whole session and closes its socket. Only the registered, active phone can refresh.
 *
 * One old token is no reuse: the one just before the live token, while the live one was never used and for a short
 * time only. On a weak network the answer to a refresh gets lost, and the phone can only ask again with the token it
 * still holds; it gets the same refresh token once more ([SessionOpener.missedAnswer], decision 2027-01-01).
 *
 * The check and the rotation run in one transaction under the account's lock, so two refreshes with the same token
 * can't both rotate: the second sees the new hash and gets the first one's token.
 */
class RefreshSession(
    private val transactor: Transactor,
    private val sessions: SessionRepository,
    private val accounts: AccountRepository,
    private val devices: DeviceRepository,
    private val store: IdentityStore,
    private val cache: IdentityCache,
    private val opener: SessionOpener,
    private val proofs: DeviceProofs,
    private val bus: EventBus,
    private val log: RefreshLog,
) {
    suspend operator fun invoke(command: RefreshCommand): Resource<RefreshedSession> {
        val sessionId =
            SessionOpener.sessionIdOf(command.refreshToken) ?: return Resource.error(IdentityError.SessionRevoked)
        // Read once to learn whose session it is, so the account can be locked before the session is read again.
        val owner = sessions.find(sessionId)?.userId ?: return Resource.error(IdentityError.SessionRevoked)

        val outcome =
            transactor.run("sessions.refresh") {
                accounts.lock(owner)
                val session = sessions.find(sessionId)
                if (session == null) RefreshOutcome.Refused(IdentityError.SessionRevoked) else decide(command, session)
            }
        return when (outcome) {
            is RefreshOutcome.Refused -> {
                Resource.error(outcome.error)
            }

            is RefreshOutcome.Reused -> {
                log.reuseEndedSession(outcome.rotatedAgo)
                cache.revoke(outcome.session.sessionId)
                store.publish(Changes(events = outcome.events))
                Resource.error(IdentityError.SessionRevoked)
            }

            is RefreshOutcome.AnsweredAgain -> {
                log.answeredAgain(outcome.rotatedAgo)
                Resource.success(outcome.issued.refreshed())
            }

            is RefreshOutcome.Rotated -> {
                Resource.success(outcome.issued.refreshed())
            }
        }
    }

    private fun IssuedSession.refreshed() = RefreshedSession(appTokens(), agentTokens())

    /** Inside the transaction: refuse, rotate, answer a missed answer again, or end the session on a reused token. */
    private suspend fun decide(command: RefreshCommand, session: Session): RefreshOutcome {
        if (session.status != SessionStatus.ACTIVE || session.deviceId != command.deviceId) {
            return RefreshOutcome.Refused(IdentityError.SessionRevoked)
        }
        val account = accounts.find(session.userId)
        val device = devices.find(session.userId, session.deviceId)
        if (account?.isSupport == true) return RefreshOutcome.Refused(IdentityError.SupportAccountNotOnMobile)
        if (account == null || account.status != AccountStatus.ACTIVE || account.activeDeviceId != session.deviceId) {
            return RefreshOutcome.Refused(IdentityError.SessionRevoked)
        }
        if (!proofs.valid(device, DeviceProofs.refreshPayload(command.refreshToken, command.proof), command.proof)) {
            return RefreshOutcome.Refused(IdentityError.DeviceProofInvalid)
        }

        if (!session.isLive(command.refreshToken)) {
            val rotatedAgo = opener.sinceRotation(session)
            opener.missedAnswer(account, session, command.refreshToken)?.let { missed ->
                return RefreshOutcome.AnsweredAgain(missed, rotatedAgo)
            }
            // An old refresh token: someone holds a copy. End the session.
            val events = listOf(bus.envelope(SignedOut(session.userId, session.sessionId)))
            store.write(
                Changes(
                    sessions = listOf(session.copy(status = SessionStatus.REVOKED)),
                    securityEvents =
                        listOf(
                            SecurityEvent(session.userId, null, SecurityEventType.SESSION_REUSE, device?.model, null),
                        ),
                    events = events,
                ),
            )
            return RefreshOutcome.Reused(session, events, rotatedAgo)
        }

        val issued = opener.rotate(account, session, command.refreshToken)
        store.write(Changes(sessions = listOf(issued.session)))
        markSeen(device, issued.session.rotatedAt)
        return RefreshOutcome.Rotated(issued)
    }

    /**
     * The phone is in use: its `last_seen_at` moves on, at most once an hour, which is what staff count as an active
     * person (decision 2026-11-08). Before, nothing moved it after I6, so every phone looked last seen when registered.
     */
    private suspend fun markSeen(device: Device?, at: Instant) {
        if (device == null || device.lastSeenAt.isAfter(at.minus(SEEN_EVERY))) return
        devices.touch(device.userId, device.deviceId, at)
    }

    private companion object {
        val SEEN_EVERY: Duration = Duration.ofHours(1)
    }
}
