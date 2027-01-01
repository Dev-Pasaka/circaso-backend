package com.circaso.identity.data.repositories

import com.circaso.identity.data.tables.ProviderLinksTable
import com.circaso.identity.domain.models.ProviderLink
import com.circaso.identity.domain.models.SignInEmailChange
import com.circaso.identity.domain.repositories.ProviderRepository
import com.circaso.infrastructure.api.Database
import com.circaso.infrastructure.api.DatabaseException
import com.circaso.integrations.api.SocialProvider
import com.circaso.shared.UserId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.select
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/** Google and Apple logins. The unique `(provider, subject)` index is the claim, settled inside the transaction. */
class ProviderRepositoryImpl(private val database: Database) : ProviderRepository {
    override suspend fun ownerOf(provider: SocialProvider, subject: String): UserId? =
        database.tx("providers.owner-of") {
            ProviderLinksTable
                .select(ProviderLinksTable.userId)
                .where { (ProviderLinksTable.provider eq provider.name) and (ProviderLinksTable.subject eq subject) }
                .map { UserId(it[ProviderLinksTable.userId]) }
                .singleOrNull()
        }

    override suspend fun claim(link: ProviderLink): Boolean =
        database.tx("providers.claim") {
            // ON CONFLICT DO NOTHING: a conflict on either key leaves the transaction usable, unlike a failed insert.
            val inserted =
                ProviderLinksTable
                    .insertIgnore {
                        it[userId] = link.userId.value
                        it[provider] = link.provider.name
                        it[subject] = link.subject
                        it[email] = link.email
                        it[linkedAt] = link.linkedAt
                        it[emailVerified] = link.emailVerified
                    }.insertedCount == 1
            when {
                inserted -> true
                else -> afterConflict(link)
            }
        }

    /**
     * Why the insert wrote nothing: the login is already this account's (only its email may have changed), another
     * account's (lost), or this account already has another login of the same provider, which the new one replaces. A
     * replacement is true only when it wrote the row; it is false when another account's claim for the login won the
     * unique index (which leaves the transaction unusable: the caller answers from `Transactor.attempt`) or when the
     * row it was to replace is gone.
     */
    internal suspend fun afterConflict(link: ProviderLink): Boolean {
        val owner = ownerOf(link.provider, link.subject)
        if (owner != null && owner != link.userId) return false
        if (owner != null) {
            link.email?.let { relinked(link, it) }
            return true
        }
        // TODO(decision: whether I12 may replace an account's other Google or Apple login, or must refuse it)
        val replaced =
            try {
                // Its own (joined) tx, so a refused statement arrives here as a DatabaseException.
                database.tx("providers.replace") {
                    ProviderLinksTable.update({
                        (ProviderLinksTable.userId eq link.userId.value) and
                            (ProviderLinksTable.provider eq link.provider.name)
                    }) {
                        it[subject] = link.subject
                        it[email] = link.email
                        it[linkedAt] = link.linkedAt
                        it[emailVerified] = link.emailVerified
                    }
                }
            } catch (e: DatabaseException) {
                if (e.isUniqueViolation) return false
                throw e
            }
        return replaced == 1
    }

    /** I12 linked a login the account already has. That needs an app session, so its email is stored at once. */
    private suspend fun relinked(link: ProviderLink, email: String) {
        database.tx("providers.relink") {
            updateFlag(link.provider, link.subject, email, link.emailVerified)
            if (link.emailVerified) updateEmail(link.userId, SignInEmailChange(link.provider, link.subject, email))
        }
    }

    override suspend fun refreshEmailVerified(
        provider: SocialProvider,
        subject: String,
        email: String,
        verified: Boolean,
    ): Boolean =
        bestEffort(otherwise = false) {
            database.tx("providers.refresh-email") {
                updateFlag(provider, subject, email, verified)
                verified && isAnotherEmail(provider, subject, email)
            }
        }

    override suspend fun replaceEmail(userId: UserId, change: SignInEmailChange) =
        bestEffort(otherwise = Unit) {
            database.tx("providers.replace-email") { updateEmail(userId, change) }
        }

    /** Any failure, a pool with no free connection included, is logged by its class, which can't carry an email. */
    private suspend fun <T> bestEffort(otherwise: T, write: suspend () -> T): T =
        try {
            write()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("a sign-in's email was not recorded: error={}", e::class.simpleName)
            otherwise
        }

    private fun isLogin(provider: SocialProvider, subject: String): Op<Boolean> =
        (ProviderLinksTable.provider eq provider.name) and (ProviderLinksTable.subject eq subject)

    private fun isAnother(email: String): Op<Boolean> =
        ProviderLinksTable.email.isNull() or (ProviderLinksTable.email.lowerCase() neq email.lowercase())

    private suspend fun isAnotherEmail(
        provider: SocialProvider,
        subject: String,
        email: String,
    ): Boolean =
        ProviderLinksTable
            .select(ProviderLinksTable.userId)
            .where { isLogin(provider, subject) and isAnother(email) }
            .toList()
            .isNotEmpty()

    /** Conditional on the email, so the flag never says something of an email the provider didn't speak of. */
    private suspend fun updateFlag(
        provider: SocialProvider,
        subject: String,
        email: String,
        verified: Boolean,
    ) {
        ProviderLinksTable.update({
            isLogin(provider, subject) and
                (ProviderLinksTable.email.lowerCase() eq email.lowercase()) and
                (ProviderLinksTable.emailVerified neq verified)
        }) {
            it[emailVerified] = verified
        }
    }

    private suspend fun updateEmail(userId: UserId, change: SignInEmailChange) {
        ProviderLinksTable.update({
            isLogin(change.provider, change.subject) and
                (ProviderLinksTable.userId eq userId.value) and
                isAnother(change.email)
        }) {
            it[email] = change.email
            it[emailVerified] = true
        }
    }

    override suspend fun links(userId: UserId): List<ProviderLink> =
        database.tx("providers.links") {
            ProviderLinksTable
                .selectAll()
                .where { ProviderLinksTable.userId eq userId.value }
                .orderBy(ProviderLinksTable.linkedAt to SortOrder.ASC, ProviderLinksTable.provider to SortOrder.ASC)
                .map { it.toProviderLink() }
                .toList()
        }

    /** For the store: removes a link inside the open transaction, which frees its login for another account. */
    internal suspend fun remove(link: ProviderLink) {
        database.tx("providers.remove") {
            ProviderLinksTable.deleteWhere {
                (ProviderLinksTable.userId eq link.userId.value) and (ProviderLinksTable.provider eq link.provider.name)
            }
        }
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(ProviderRepositoryImpl::class.java)
    }
}

internal fun ResultRow.toProviderLink() =
    ProviderLink(
        userId = UserId(this[ProviderLinksTable.userId]),
        provider = SocialProvider.valueOf(this[ProviderLinksTable.provider]),
        subject = this[ProviderLinksTable.subject],
        email = this[ProviderLinksTable.email],
        linkedAt = this[ProviderLinksTable.linkedAt],
        emailVerified = this[ProviderLinksTable.emailVerified],
    )
