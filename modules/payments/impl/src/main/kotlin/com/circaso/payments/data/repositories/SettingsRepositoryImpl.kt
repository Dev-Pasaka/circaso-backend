package com.circaso.payments.data.repositories

import com.circaso.infrastructure.api.Database
import com.circaso.payments.data.tables.SettingsTable
import com.circaso.payments.domain.models.OffRampState
import com.circaso.payments.domain.models.OnRampChange
import com.circaso.payments.domain.models.OnRampState
import com.circaso.payments.domain.models.PaymentSettings
import com.circaso.payments.domain.repositories.SettingsRepository
import com.circaso.shared.Network
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.minus
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.r2dbc.insertIgnore
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update
import org.jetbrains.exposed.v1.r2dbc.updateReturning
import java.time.Instant

/**
 * `payments.settings`: one row per network. A change is `SET version = version + 1 WHERE version = ?`, so two staff
 * saving at once can't overwrite each other: the second finds no row and is told the settings changed.
 */
class SettingsRepositoryImpl(private val database: Database) : SettingsRepository {
    override suspend fun load(): Map<Network, PaymentSettings> =
        database.tx("settings.load") {
            SettingsTable
                .selectAll()
                .map { it.toSettings() }
                .toList()
                .associateBy { it.network }
        }

    override suspend fun seed(settings: PaymentSettings) {
        database.tx("settings.seed") {
            SettingsTable.insertIgnore {
                it[network] = settings.network.name
                it[offRampState] = settings.offRampState.name
                it[offRampPartners] = settings.offRampPartners.joinToString(SEPARATOR)
                it[ordersAllowed] = settings.ordersAllowed
                it[onRampState] = settings.onRampState.name
                it[onRampPartners] = settings.onRampPartners.joinToString(SEPARATOR)
                it[onRampOrdersAllowed] = settings.onRampOrdersAllowed
                it[updatedBy] = settings.updatedBy
                it[updatedAt] = settings.updatedAt
                it[version] = settings.version
            }
        }
    }

    override suspend fun update(
        settings: PaymentSettings,
        ordersAllowed: Int?,
        by: String,
        at: Instant,
        onRamp: OnRampChange,
    ): PaymentSettings? =
        database.tx("settings.update") {
            SettingsTable
                .updateReturning(where = {
                    (SettingsTable.network eq settings.network.name) and (SettingsTable.version eq settings.version)
                }) {
                    it[offRampState] = settings.offRampState.name
                    it[offRampPartners] = settings.offRampPartners.joinToString(SEPARATOR)
                    ordersAllowed?.let { allowed -> it[SettingsTable.ordersAllowed] = allowed }
                    onRamp.state?.let { state -> it[onRampState] = state.name }
                    onRamp.partners?.let { names -> it[onRampPartners] = names.joinToString(SEPARATOR) }
                    onRamp.ordersAllowed?.let { allowed -> it[onRampOrdersAllowed] = allowed }
                    it[updatedBy] = by
                    it[updatedAt] = at
                    it[version] = version + 1
                }.map { it.toSettings() }
                .singleOrNull()
        }

    override suspend fun takeAllowance(network: Network): Boolean =
        database.tx("settings.take-allowance") {
            SettingsTable.update({
                (SettingsTable.network eq network.name) and (SettingsTable.ordersAllowed greater 0)
            }) {
                it[ordersAllowed] = ordersAllowed - 1
            } > 0
        }

    override suspend fun takeOnRampAllowance(network: Network): Boolean =
        database.tx("settings.take-on-ramp-allowance") {
            SettingsTable.update({
                (SettingsTable.network eq network.name) and (SettingsTable.onRampOrdersAllowed greater 0)
            }) {
                it[onRampOrdersAllowed] = onRampOrdersAllowed - 1
            } > 0
        }

    private fun ResultRow.toSettings(): PaymentSettings =
        PaymentSettings(
            network = Network.valueOf(this[SettingsTable.network]),
            offRampState = OffRampState.valueOf(this[SettingsTable.offRampState]),
            offRampPartners = namesIn(this[SettingsTable.offRampPartners]),
            ordersAllowed = this[SettingsTable.ordersAllowed],
            onRampState = OnRampState.valueOf(this[SettingsTable.onRampState]),
            onRampPartners = namesIn(this[SettingsTable.onRampPartners]),
            onRampOrdersAllowed = this[SettingsTable.onRampOrdersAllowed],
            updatedBy = this[SettingsTable.updatedBy],
            updatedAt = this[SettingsTable.updatedAt],
            version = this[SettingsTable.version],
        )

    private fun namesIn(column: String): List<String> = column.split(SEPARATOR).filter { it.isNotBlank() }

    private companion object {
        const val SEPARATOR = ","
    }
}
