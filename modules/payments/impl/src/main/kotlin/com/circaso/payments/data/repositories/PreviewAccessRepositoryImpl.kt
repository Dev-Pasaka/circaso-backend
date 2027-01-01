package com.circaso.payments.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.payments.data.tables.PreviewAccessTable
import com.circaso.payments.domain.models.PreviewAccess
import com.circaso.payments.domain.repositories.PreviewAccessRepository
import com.circaso.shared.Network
import com.circaso.shared.UserId
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.selectAll

/** `payments.preview_access`: one row per person and network. */
class PreviewAccessRepositoryImpl(private val database: Database) : PreviewAccessRepository {
    override suspend fun has(userId: UserId, network: Network): Boolean =
        database.tx("preview.has") {
            PreviewAccessTable
                .selectAll()
                .where { (PreviewAccessTable.userId eq userId.value) and (PreviewAccessTable.network eq network.name) }
                .map { true }
                .singleOrNull() ?: false
        }

    override suspend fun grant(access: PreviewAccess): Boolean =
        database.tx("preview.grant") {
            PreviewAccessTable
                .insertIgnore {
                    it[userId] = access.userId.value
                    it[network] = access.network.name
                    it[grantedBy] = access.grantedBy
                    it[createdAt] = access.at
                }.insertedCount > 0
        }

    override suspend fun revoke(userId: UserId, network: Network): Boolean =
        database.tx("preview.revoke") {
            PreviewAccessTable.deleteWhere {
                (PreviewAccessTable.userId eq userId.value) and (PreviewAccessTable.network eq network.name)
            } > 0
        }

    override suspend fun list(network: Network, limit: Int): List<PreviewAccess> =
        database.tx("preview.list") {
            PreviewAccessTable
                .selectAll()
                .where { PreviewAccessTable.network eq network.name }
                .orderBy(PreviewAccessTable.createdAt to SortOrder.DESC)
                .limit(limit)
                .map {
                    PreviewAccess(
                        UserId(it[PreviewAccessTable.userId]),
                        network,
                        it[PreviewAccessTable.grantedBy],
                        it[PreviewAccessTable.createdAt],
                    )
                }.toList()
        }
}
