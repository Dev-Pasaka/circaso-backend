package com.circaso.ramp.domain.usecases

import com.circaso.integrations.api.KycEnvironment
import com.circaso.integrations.api.KycProviders
import com.circaso.integrations.api.KycStatus
import com.circaso.ramp.domain.models.Block
import com.circaso.ramp.domain.models.PersonClaim
import com.circaso.ramp.domain.models.RekeyCandidate
import com.circaso.ramp.domain.models.RekeyReport
import com.circaso.ramp.domain.models.Subject
import com.circaso.ramp.domain.models.SubjectKind
import com.circaso.ramp.domain.models.Verification
import com.circaso.ramp.domain.ports.IdentityKeys
import com.circaso.ramp.domain.ports.Transactor
import com.circaso.ramp.domain.repositories.BlockRepository
import com.circaso.ramp.domain.repositories.VerificationRepository
import com.circaso.shared.Resource
import com.circaso.shared.UserId
import java.time.Clock
import java.util.UUID

/**
 * Gives the live verifications made before the person key theirs, by reading each one's approved document from the
 * provider again. Nothing is taken away: the old keys and every block stay. Where any account or document of a person
 * is barred, every key read for them is barred under the same source, so a second account of theirs is barred too
 * ([RekeyReport.newlyBarred]). What can't be settled is reported and left as it is. Safe to run again.
 *
 * **Nothing runs this by itself.** It changes real data, so it is run by hand, with `apply` false first, and only
 * once no server runs the code from before the person key.
 */
class RekeyIdentities(
    private val rows: VerificationRepository,
    private val blocks: BlockRepository,
    private val providers: KycProviders,
    private val identities: IdentityKeys,
    private val transactor: Transactor,
    private val clock: Clock,
) {
    suspend operator fun invoke(apply: Boolean): RekeyReport {
        val read = mutableListOf<RekeyCandidate>()
        val withoutNumber = mutableListOf<Subject>()
        val unread = mutableListOf<Subject>()
        for (row in older()) {
            val document = documentOf(row)
            val personKey = document?.let { identities.ofPerson(it) }
            when {
                document == null -> {
                    unread += row.subject
                }

                personKey == null -> {
                    withoutNumber += row.subject
                }

                else -> {
                    read +=
                        RekeyCandidate(row, personKey, blockOf(row, personKey) != null, !isBarredNow(row.subject, row))
                }
            }
        }
        val barredPersons = read.filter { it.isBarred }.map { it.personKey }.toSet()
        val newlyBarred = newlyBarred(read, barredPersons)
        // The barred first, so that the person is barred before their other accounts are looked at.
        val ordered = read.sortedByDescending { it.isBarred }
        val claims = if (apply) ordered.map { settle(it) } else expected(ordered)
        val unsettled = (withoutNumber + unread).toSet()
        return RekeyReport(
            keyed = claims.count { it == PersonClaim.CLAIMED },
            newlyBarred = newlyBarred,
            sharing = ordered.zip(claims).filter { it.second == PersonClaim.TAKEN }.map { it.first.row.subject },
            withoutNumber = withoutNumber,
            unread = unread,
            barredUnsettled = unsettled.mapNotNull { it.userId }.filter { blocks.ofUser(it) != null },
            barredWithoutVerification = blocks.sourcesWithoutVerification(),
            changed = claims.count { it == PersonClaim.CHANGED },
        )
    }

    /** One account: its person key, and its keys barred when the person is, decided under the lock on its rows. */
    private suspend fun settle(read: RekeyCandidate): PersonClaim =
        transactor.run("kyc.rekey") {
            val now = clock.instant()
            val row = read.row
            val isSame =
                rows.lock(row.subject).any { it.environment == row.environment && it.identityKey == row.identityKey }
            if (!isSame) return@run PersonClaim.CHANGED
            // Claimed, then barred: the order an approval takes them in, so the two never wait for each other.
            val block = blockOf(row, read.personKey)
            val claim = rows.claimPerson(row, read.personKey)
            if (block != null) {
                listOfNotNull(row.identityKey, read.personKey).forEach { blocks.add(block.onKey(it, now)) }
            }
            claim
        }

    /** Users who trade now and won't: read here, or already verified under a [barredPersons] key since it exists. */
    private suspend fun newlyBarred(read: List<RekeyCandidate>, barredPersons: Set<String>): List<UserId> {
        val holders =
            barredPersons
                .mapNotNull { rows.byPersonKey(SubjectKind.USER, KycEnvironment.LIVE, it) }
                .filterNot { isBarredNow(it.subject, it) }
        val older = read.filter { it.canTrade && it.personKey in barredPersons }.map { it.row }
        return (older + holders).mapNotNull { it.subject.userId }.distinct()
    }

    /** What [settle] would answer for each, changing nothing. */
    private suspend fun expected(ordered: List<RekeyCandidate>): List<PersonClaim> {
        val claimed = mutableSetOf<Any>()
        return ordered.map {
            val holder = rows.byPersonKey(it.row.subject.kind, it.row.environment, it.personKey)
            if (holder == null && claimed.add(it.person)) PersonClaim.CLAIMED else PersonClaim.TAKEN
        }
    }

    private suspend fun blockOf(row: Verification, personKey: String): Block? =
        blocks.ofIdentity(listOfNotNull(row.identityKey, personKey)) ?: row.subject.userId?.let { blocks.ofUser(it) }

    private suspend fun isBarredNow(subject: Subject, row: Verification): Boolean =
        subject.userId?.let { blocks.isBlocked(it, row.identityKeys) } ?: false

    private suspend fun older(): List<Verification> {
        val all = mutableListOf<Verification>()
        var after: UUID? = null
        do {
            val page = rows.withoutPersonKey(KycEnvironment.LIVE, after, PAGE)
            all += page
            after = page.lastOrNull()?.subject?.id
        } while (after != null)
        return all
    }

    /** The approved document [row]'s key was made from, or null when the provider doesn't show that very one now. */
    private suspend fun documentOf(row: Verification) =
        row.sessionId
            ?.let { providers.named(row.provider)?.decision(row.environment, it) }
            ?.let { (it as? Resource.Success)?.data }
            ?.takeIf { it.status == KycStatus.APPROVED && it.subject in setOf(null, row.subject.reference) }
            ?.document
            ?.takeIf { identities.of(it) == row.identityKey }

    private companion object {
        const val PAGE = 100
    }
}
