package com.circaso.identity.domain.support

import com.circaso.identity.api.SessionId
import com.circaso.identity.api.SessionReplaced
import com.circaso.identity.domain.errors.IdentityError
import com.circaso.identity.domain.models.Account
import com.circaso.identity.domain.models.Session
import com.circaso.identity.domain.models.SessionStatus
import com.circaso.identity.domain.models.SessionTokens
import com.circaso.identity.domain.ports.IdentityCache
import com.circaso.identity.domain.ports.IssuedToken
import com.circaso.identity.domain.ports.TokenIssuer
import com.circaso.identity.domain.repositories.SessionRepository
import com.circaso.shared.DeviceId
import com.circaso.shared.DomainException
import com.circaso.shared.EventEnvelope
import com.circaso.shared.Scope
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.Base64

internal fun sha256Hex(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

private val random = SecureRandom()
private val urlEncoder = Base64.getUrlEncoder().withoutPadding()

internal fun randomToken(bytes: Int = 32): String = urlEncoder.encodeToString(ByteArray(bytes).also(random::nextBytes))

/** An app session just opened (or rotated), with the refresh token to hand to the phone once. */
data class IssuedSession(
    val session: Session,
    val refreshToken: String,
    val app: IssuedToken,
    val agent: IssuedToken,
) {
    fun appTokens() = SessionTokens(app.token, refreshToken, app.expiresInSeconds, Scope.APP.wire)

    fun agentTokens() = SessionTokens(agent.token, null, agent.expiresInSeconds, Scope.AGENT.wire)
}

/** A new session and the older session of the same phone it replaces, which must end with it. */
data class OpenedSession(val issued: IssuedSession, val ended: List<Session>) {
    /**
     * To write with them, and to publish once the deny-list has them: their sockets are closed, so that whoever still
     * holds an old token hears nothing more.
     */
    val replaced: List<SessionReplaced> get() = ended.map { SessionReplaced(it.userId, it.sessionId) }
}

/**
 * The rule every way of getting an app session shares: the user token and the agent token are issued together
 * and share one session id; a phone has one live session, so opening another ends the previous one; a refresh
 * token is `rt_<sessionId>.<secret>` and only its hash is kept.
 *
 * A session's first secret is random; each later one is derived from the token it replaces
 * ([TokenIssuer.nextRefreshSecret]), which is what lets [missedAnswer] recognise the token just before the live one
 * and answer it again. For [retryWindow] after the rotation only.
 */
class SessionOpener(
    private val tokens: TokenIssuer,
    private val sessions: SessionRepository,
    private val cache: IdentityCache,
    private val clock: Clock,
    private val retryWindow: Duration,
) {
    /** The phone's live session as Redis remembers it; read before the transaction, which can't call Redis. */
    suspend fun previous(account: Account, deviceId: DeviceId): SessionId? =
        cache.deviceSession(account.userId, deviceId)

    /** Inside the transaction: the new session, and [previous] ended with it if it is still active. */
    suspend fun open(
        account: Account,
        deviceId: DeviceId,
        previous: SessionId?,
    ): OpenedSession {
        val ended =
            previous
                ?.let { sessions.find(it) }
                ?.takeIf { it.status == SessionStatus.ACTIVE }
                ?.copy(status = SessionStatus.REVOKED)
                ?.let { listOf(it) }
                .orEmpty()
        val id = SessionId.new()
        val secret = randomToken()
        val now = clock.instant()
        val session =
            Session(
                id,
                account.userId,
                deviceId,
                sha256Hex(refreshString(id, secret)),
                Scope.APP,
                SessionStatus.ACTIVE,
                now,
                now,
            )
        return OpenedSession(issue(account, session, refreshString(id, secret)), ended)
    }

    /** Same session, the refresh token that follows [presented] (the live one) and a new token pair. */
    fun rotate(
        account: Account,
        session: Session,
        presented: String,
    ): IssuedSession {
        val refresh = successor(session.sessionId, presented)
        return issue(account, session.copy(currentTokenHash = sha256Hex(refresh), rotatedAt = clock.instant()), refresh)
    }

    /**
     * The answer the phone may have missed, when [presented] is the token the live one replaced and that was no longer
     * than [retryWindow] ago: the live refresh token again, with a new pair of access tokens. Null for any other token.
     *
     * Because the live token must be the one that follows [presented], this can only be true while it has never been
     * used itself. The session doesn't change, so asking again doesn't start the window over.
     */
    fun missedAnswer(
        account: Account,
        session: Session,
        presented: String,
    ): IssuedSession? {
        if (sinceRotation(session) > retryWindow) return null
        val refresh = successor(session.sessionId, presented)
        return if (session.isLive(refresh)) issue(account, session, refresh) else null
    }

    fun sinceRotation(session: Session): Duration = Duration.between(session.rotatedAt, clock.instant())

    private fun successor(sessionId: SessionId, presented: String): String =
        refreshString(sessionId, tokens.nextRefreshSecret(presented))

    /** After the commit: remember the live session and deny the ended ones to the gateway. */
    suspend fun afterCommit(account: Account, opened: OpenedSession) {
        opened.ended.forEach { cache.revoke(it.sessionId) }
        cache.rememberDeviceSession(account.userId, opened.issued.session.deviceId, opened.issued.session.sessionId)
    }

    private fun issue(
        account: Account,
        session: Session,
        refresh: String,
    ): IssuedSession {
        // Every use case refuses a support account before it gets here; this is the last line, so a path added
        // later that forgets can't hand one an app token (decision 2026-10-31).
        if (account.isSupport) throw DomainException(IdentityError.SupportAccountNotOnMobile)
        return IssuedSession(
            session = session,
            refreshToken = refresh,
            app = tokens.issue(account.userId, session.deviceId, session.sessionId, Scope.APP, account.sessionVersion),
            agent =
                tokens.issue(
                    account.userId,
                    session.deviceId,
                    session.sessionId,
                    Scope.AGENT,
                    account.sessionVersion,
                ),
        )
    }

    companion object {
        fun refreshString(id: SessionId, secret: String) = "rt_$id.$secret"

        /** The session id inside `rt_<sessionId>.<secret>`, or null for anything else. */
        fun sessionIdOf(refreshToken: String): SessionId? =
            refreshToken
                .takeIf { it.startsWith("rt_") && it.contains('.') }
                ?.removePrefix("rt_")
                ?.substringBefore('.')
                ?.let(SessionId::parse)
    }
}

/** Whether [refreshToken] is the session's live one; compared in constant time. */
internal fun Session.isLive(refreshToken: String): Boolean =
    MessageDigest.isEqual(sha256Hex(refreshToken).toByteArray(), currentTokenHash.toByteArray())

/** What a refresh's transaction decided (I7): rotate, answer again, refuse, or end the session on a reused token. */
sealed interface RefreshOutcome {
    data class Rotated(val issued: IssuedSession) : RefreshOutcome

    /** The phone gets the answer it missed, of the rotation made [rotatedAgo]. */
    data class AnsweredAgain(val issued: IssuedSession, val rotatedAgo: Duration) : RefreshOutcome

    /** [events], written with it, close the session's socket. */
    data class Reused(val session: Session, val events: List<EventEnvelope>, val rotatedAgo: Duration) : RefreshOutcome

    data class Refused(val error: IdentityError) : RefreshOutcome
}
