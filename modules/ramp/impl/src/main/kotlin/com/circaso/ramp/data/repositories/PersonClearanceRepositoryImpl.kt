package com.circaso.ramp.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.ramp.data.tables.PersonClearancesTable
import com.circaso.ramp.domain.models.PersonClearance
import com.circaso.ramp.domain.repositories.PersonClearanceRepository
import com.circaso.shared.UserId
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll

class PersonClearanceRepositoryImpl(private val database: Database) : PersonClearanceRepository {
    override suspend fun latest(userId: UserId, sessionId: String): PersonClearance? =
        database.tx("person-clearances.latest") {
            PersonClearancesTable
                .selectAll()
                .where {
                    (PersonClearancesTable.userId eq userId.value) and (PersonClearancesTable.sessionId eq sessionId)
                }.orderBy(
                    PersonClearancesTable.clearedAt to SortOrder.DESC,
                    PersonClearancesTable.clearanceId to SortOrder.DESC,
                ).limit(1)
                .map {
                    PersonClearance(
                        clearanceId = it[PersonClearancesTable.clearanceId],
                        userId = userId,
                        sessionId = sessionId,
                        causes = it[PersonClearancesTable.causes].split(',').toSet(),
                        clearedBy = it[PersonClearancesTable.clearedBy],
                        clearedAt = it[PersonClearancesTable.clearedAt],
                    )
                }.singleOrNull()
        }

    override suspend fun add(clearance: PersonClearance) {
        database.tx("person-clearances.add") {
            PersonClearancesTable.insert {
                it[clearanceId] = clearance.clearanceId
                it[userId] = clearance.userId.value
                it[sessionId] = clearance.sessionId
                it[causes] = clearance.causes.sorted().joinToString(",")
                it[clearedBy] = clearance.clearedBy
                it[clearedAt] = clearance.clearedAt
            }
        }
    }
}
