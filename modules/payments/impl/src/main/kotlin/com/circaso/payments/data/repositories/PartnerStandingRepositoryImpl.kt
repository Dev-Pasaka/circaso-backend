package com.circaso.payments.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.payments.api.PartnerKycState
import com.circaso.payments.data.tables.PartnerKycTable
import com.circaso.payments.domain.models.Consent
import com.circaso.payments.domain.models.PartnerStanding
import com.circaso.payments.domain.models.PartnerStandingKey
import com.circaso.payments.domain.repositories.PartnerStandingRepository
import com.circaso.shared.Network
import com.circaso.shared.UserId
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import org.jetbrains.exposed.v1.r2dbc.updateReturning
import java.time.Instant

/** `payments.partner_kyc`: `checked_at` is the claim to ask the partner, and the key to writing what it said. */
class PartnerStandingRepositoryImpl(private val database: Database) : PartnerStandingRepository {
    override suspend fun find(key: PartnerStandingKey): PartnerStanding? =
        database.tx("partner-kyc.find") {
            PartnerKycTable
                .selectAll()
                .where { isRow(key) }
                .map { it.toStanding() }
                .singleOrNull()
        }

    override suspend fun claim(
        key: PartnerStandingKey,
        consent: Consent,
        now: Instant,
        notSince: Instant,
    ): PartnerStanding? =
        database.tx("partner-kyc.claim") {
            val isNew =
                PartnerKycTable
                    .insertIgnore {
                        it[userId] = key.userId.value
                        it[partner] = key.partner
                        it[network] = key.network.name
                        it[consentVersion] = consent.version
                        it[consentedAt] = consent.agreedAt
                        it[checkedAt] = now
                        it[createdAt] = now
                        it[updatedAt] = now
                    }.insertedCount > 0
            if (isNew) return@tx PartnerStanding(key, null, consent.version, consent.agreedAt, now, null, now)
            PartnerKycTable
                .updateReturning(where = { isRow(key) and (PartnerKycTable.checkedAt lessEq notSince) }) {
                    it[checkedAt] = now
                    it[consentVersion] = consent.version
                    it[consentedAt] = consent.agreedAt
                }.map { it.toStanding() }
                .singleOrNull()
        }

    override suspend fun settle(
        claim: PartnerStanding,
        state: PartnerKycState,
        at: Instant,
    ): Boolean =
        database.tx("partner-kyc.settle") {
            val passed = claim.passedAt ?: at.takeIf { state == PartnerKycState.PASSED }
            PartnerKycTable.update({ isRow(claim.key) and (PartnerKycTable.checkedAt eq claim.checkedAt) }) {
                it[PartnerKycTable.state] = state.name
                it[passedAt] = passed
                it[updatedAt] = at
            } > 0
        }

    override suspend fun ofUser(userId: UserId, network: Network): List<PartnerStanding> =
        database.tx("partner-kyc.of-user") {
            PartnerKycTable
                .selectAll()
                .where { (PartnerKycTable.userId eq userId.value) and (PartnerKycTable.network eq network.name) }
                .orderBy(PartnerKycTable.partner, SortOrder.ASC)
                .map { it.toStanding() }
                .toList()
        }

    override suspend fun deleteAll(userId: UserId) {
        database.tx("partner-kyc.delete-all") {
            PartnerKycTable.deleteWhere { PartnerKycTable.userId eq userId.value }
        }
    }

    private fun isRow(key: PartnerStandingKey): Op<Boolean> =
        (PartnerKycTable.userId eq key.userId.value) and
            (PartnerKycTable.partner eq key.partner) and
            (PartnerKycTable.network eq key.network.name)

    private fun ResultRow.toStanding() =
        PartnerStanding(
            key =
                PartnerStandingKey(
                    UserId(this[PartnerKycTable.userId]),
                    this[PartnerKycTable.partner],
                    Network.valueOf(this[PartnerKycTable.network]),
                ),
            state = this[PartnerKycTable.state]?.let(PartnerKycState::valueOf),
            consentVersion = this[PartnerKycTable.consentVersion],
            consentedAt = this[PartnerKycTable.consentedAt],
            checkedAt = this[PartnerKycTable.checkedAt],
            passedAt = this[PartnerKycTable.passedAt],
            updatedAt = this[PartnerKycTable.updatedAt],
        )
}
