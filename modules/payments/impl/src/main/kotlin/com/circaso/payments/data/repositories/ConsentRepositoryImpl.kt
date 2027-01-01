package com.circaso.payments.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.payments.data.tables.ConsentsTable
import com.circaso.payments.domain.models.Consent
import com.circaso.payments.domain.repositories.ConsentRepository
import com.circaso.shared.UserId
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.selectAll

/** `payments.consents`: one row per person, partner and version, never changed. */
class ConsentRepositoryImpl(private val database: Database) : ConsentRepository {
    override suspend fun find(
        userId: UserId,
        partner: String,
        version: String,
    ): Consent? =
        database.tx("consents.find") {
            ConsentsTable
                .selectAll()
                .where {
                    (ConsentsTable.userId eq userId.value) and
                        (ConsentsTable.partner eq partner) and
                        (ConsentsTable.version eq version)
                }.map { Consent(userId, partner, version, it[ConsentsTable.agreedAt]) }
                .singleOrNull()
        }

    override suspend fun record(consent: Consent) {
        database.tx("consents.record") {
            ConsentsTable.insertIgnore {
                it[userId] = consent.userId.value
                it[partner] = consent.partner
                it[version] = consent.version
                it[agreedAt] = consent.agreedAt
            }
        }
    }
}
